package com.blackboxstream.mobile;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Experimental unverified streaming: received piece bytes become readable immediately; seeks reprioritize missing pieces. */
final class TorrentTransfer {
    interface Progress { void update(long received); }

    private static final int MAX_PARALLEL_PEERS = 3;

    static final class Pieces {
        private final File file;
        private final TorrentMeta meta;
        private final TorrentMeta.Item item;
        private final int first, last;
        private final BitSet available = new BitSet();
        private final BitSet inFlight = new BitSet();
        private int urgent = -1;
        private int activePeers;
        private long received;
        private boolean abandoned;

        Pieces(File file, TorrentMeta meta, TorrentMeta.Item item) {
            this.file = file; this.meta = meta; this.item = item;
            first = (int) (item.offset / meta.pieceLength);
            last = (int) ((item.offset + item.length - 1) / meta.pieceLength);
        }

        synchronized int wanted() {
            if (urgent >= first && urgent <= last && !available.get(urgent)) return urgent;
            int p = available.nextClearBit(first);
            return p > last ? -1 : p;
        }

        synchronized int claim() {
            while (!abandoned) {
                if (urgent >= first && urgent <= last && !available.get(urgent) && !inFlight.get(urgent)) {
                    int piece = urgent;
                    urgent = -1;
                    inFlight.set(piece);
                    return piece;
                }
                int piece = available.nextClearBit(first);
                while (piece <= last && inFlight.get(piece)) piece = available.nextClearBit(piece + 1);
                if (piece <= last) {
                    inFlight.set(piece);
                    return piece;
                }
                if (available.nextClearBit(first) > last || inFlight.isEmpty()) return -1;
                try { wait(500); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
            return -1;
        }

        synchronized void release(int piece) {
            inFlight.clear(piece);
            notifyAll();
        }

        synchronized boolean complete() { return available.nextClearBit(first) > last; }
        synchronized void peerConnected() { activePeers++; }
        synchronized void peerDisconnected() { if (activePeers > 0) activePeers--; }
        synchronized int activePeers() { return activePeers; }

        void accept(RandomAccessFile output, int piece, byte[] bytes) throws IOException {
            long pieceStart = (long) piece * meta.pieceLength;
            long start = Math.max(pieceStart, item.offset), end = Math.min(pieceStart + bytes.length, item.offset + item.length);
            int n = (int) (end - start);
            if (n <= 0) throw new IOException("Unexpected piece outside the selected media file");
            synchronized (output) {
                output.seek(start - item.offset);
                output.write(bytes, (int) (start - pieceStart), n);
            }
            synchronized (this) {
                // No SHA-1 comparison here: the experimental player intentionally accepts received bytes as-is.
                if (!available.get(piece)) { available.set(piece); received += n; }
                inFlight.clear(piece);
                notifyAll();
            }
        }

        synchronized void abandon() { abandoned = true; notifyAll(); }
        synchronized long received() { return received; }

        MediaBytes reader() throws IOException {
            RandomAccessFile input = new RandomAccessFile(file, "r");
            return new MediaBytes() {
                private volatile boolean closed;
                @Override public long size() { return item.length; }
                @Override public int read(long offset, byte[] data, int start, int count) throws IOException {
                    if (offset < 0) throw new IOException("Invalid read");
                    if (count == 0) return 0;
                    if (offset >= item.length) return -1;
                    int full = (int) Math.min(count, item.length - offset);
                    long deadline = System.nanoTime() + 40_000_000_000L;
                    // Media decoders may request headers across piece boundaries. Wait only for bytes
                    // to arrive (not for SHA-1 verification), never return sparse padding.
                    for (int copied = 0; copied < full; ) {
                        long point = item.offset + offset + copied;
                        int piece = (int) (point / meta.pieceLength);
                        int n = (int) Math.min(full - copied, meta.pieceLength - point % meta.pieceLength);
                        synchronized (Pieces.this) {
                            if (!available.get(piece)) urgent = piece;
                            while (!closed && !abandoned && !available.get(piece)) {
                                try { Pieces.this.wait(1000); }
                                catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException("Torrent read interrupted", e); }
                                if (System.nanoTime() - deadline >= 0) throw new IOException("Waiting for a torrent seeder timed out.");
                            }
                            if (closed || !available.get(piece)) throw new IOException("This torrent is no longer downloading.");
                        }
                        synchronized (input) { input.seek(offset + copied); input.readFully(data, start + copied, n); }
                        copied += n;
                    }
                    return full;
                }
                @Override public void close() throws IOException {
                    closed = true;
                    synchronized (Pieces.this) { Pieces.this.notifyAll(); }
                    synchronized (input) { input.close(); }
                }
            };
        }
    }

    static void download(TorrentMeta meta, TorrentMeta.Item item, Pieces pieces, File target,
                         TorrentNetwork network, TorrentNetwork.Stop stop, Progress progress) throws IOException {
        try (RandomAccessFile out = new RandomAccessFile(target, "rw")) {
            out.setLength(item.length);
            // Seeded catalogues do not have to wait for discovery on dead trackers.
            if (consumeWeb(meta, pieces, out, stop, progress)) return;
            List<InetSocketAddress> warm = network.warmed(meta);
            if (!warm.isEmpty() && consume(meta, pieces, out, network, stop, progress, warm)) return;
            List<InetSocketAddress> peers = warm.isEmpty() ? network.discover(meta) : network.discoverFresh(meta);
            if (!warm.isEmpty()) peers.removeAll(warm);
            if (consume(meta, pieces, out, network, stop, progress, peers)) return;
            List<InetSocketAddress> others = new ArrayList<>(network.fallback(meta));
            // One reconnect is useful if the tracker initially returned temporarily choked peers.
            for (InetSocketAddress peer : peers) if (!others.contains(peer)) others.add(peer);
            if (consume(meta, pieces, out, network, stop, progress, others)) return;
            throw new IOException("No available seeder could complete the selected file.");
        } catch (IOException err) {
            pieces.abandon();
            throw err;
        }
    }

    private static boolean consumeWeb(TorrentMeta meta, Pieces pieces, RandomAccessFile out,
                                      TorrentNetwork.Stop stop, Progress progress) throws IOException {
        for (String seed : meta.webSeeds) {
            for (int wanted; (wanted = pieces.wanted()) != -1; ) {
                if (stop.stopped()) throw new IOException("Torrent cancelled.");
                byte[] bytes;
                try { bytes = TorrentWebSeed.piece(meta, seed, wanted, stop); }
                catch (IOException unavailable) { break; }
                pieces.accept(out, wanted, bytes);
                progress.update(pieces.received());
            }
            if (pieces.wanted() == -1) { out.getFD().sync(); return true; }
        }
        return false;
    }

    private static boolean consume(TorrentMeta meta, Pieces pieces, RandomAccessFile out, TorrentNetwork network,
                                   TorrentNetwork.Stop stop, Progress progress, List<InetSocketAddress> peers) throws IOException {
        for (int first = 0; first < peers.size(); first += MAX_PARALLEL_PEERS) {
            if (stop.stopped()) throw new IOException("Torrent cancelled.");
            int count = Math.min(MAX_PARALLEL_PEERS, peers.size() - first);
            ExecutorService workers = Executors.newFixedThreadPool(count);
            List<Future<?>> futures = new ArrayList<>();
            try {
                for (int i = first; i < first + count; i++) {
                    InetSocketAddress address = peers.get(i);
                    futures.add(workers.submit(() -> {
                        consumePeer(meta, pieces, out, network, stop, progress, address);
                        return null;
                    }));
                }
                for (Future<?> future : futures) {
                    try { future.get(); }
                    catch (ExecutionException failed) {
                        Throwable cause = failed.getCause();
                        if (cause instanceof IOException) throw (IOException) cause;
                        throw new IOException("Torrent peer transfer failed.", cause);
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Torrent peer transfer was interrupted.", interrupted);
            } finally {
                for (Future<?> future : futures) future.cancel(true);
                workers.shutdownNow();
                try { workers.awaitTermination(4, TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            }
            if (pieces.complete()) { out.getFD().sync(); return true; }
        }
        if (pieces.complete()) { out.getFD().sync(); return true; }
        return false;
    }

    private static void consumePeer(TorrentMeta meta, Pieces pieces, RandomAccessFile out, TorrentNetwork network,
                                    TorrentNetwork.Stop stop, Progress progress, InetSocketAddress address) throws IOException {
        if (stop.stopped()) throw new IOException("Torrent cancelled.");
        TorrentNetwork.Peer peer;
        try { peer = network.open(address, meta); }
        catch (IOException unavailable) { return; }
        pieces.peerConnected();
        try (TorrentNetwork.Peer open = peer) {
            for (;;) {
                if (stop.stopped()) throw new IOException("Torrent cancelled.");
                int wanted = pieces.claim();
                if (wanted < 0) return;
                byte[] received;
                try { received = open.piece(wanted, meta); }
                catch (IOException badPeer) { pieces.release(wanted); return; }
                try { pieces.accept(out, wanted, received); }
                catch (IOException localFailure) { pieces.release(wanted); throw localFailure; }
                progress.update(pieces.received());
            }
        } finally { pieces.peerDisconnected(); }
    }
}
