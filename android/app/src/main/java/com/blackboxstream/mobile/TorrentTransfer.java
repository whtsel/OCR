package com.blackboxstream.mobile;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/** Experimental unverified streaming: received piece bytes become readable immediately; seeks reprioritize missing pieces. */
final class TorrentTransfer {
    interface Progress { void update(long received); }

    static final class Pieces {
        private final File file;
        private final TorrentMeta meta;
        private final TorrentMeta.Item item;
        private final int first, last;
        private final BitSet available = new BitSet();
        private int urgent = -1;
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

        void accept(RandomAccessFile output, int piece, byte[] bytes) throws IOException {
            long pieceStart = (long) piece * meta.pieceLength;
            long start = Math.max(pieceStart, item.offset), end = Math.min(pieceStart + bytes.length, item.offset + item.length);
            int n = (int) (end - start);
            if (n <= 0) throw new IOException("Unexpected piece outside the selected media file");
            output.seek(start - item.offset);
            output.write(bytes, (int) (start - pieceStart), n);
            synchronized (this) {
                // No SHA-1 comparison here: the experimental player intentionally accepts received bytes as-is.
                if (!available.get(piece)) { available.set(piece); received += n; }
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
        for (InetSocketAddress address : peers) {
            if (stop.stopped()) throw new IOException("Torrent cancelled.");
            TorrentNetwork.Peer peer;
            try { peer = network.open(address, meta); }
            catch (IOException unavailable) { continue; }
            try (TorrentNetwork.Peer open = peer) {
                for (int wanted; (wanted = pieces.wanted()) != -1; ) {
                    if (stop.stopped()) throw new IOException("Torrent cancelled.");
                    byte[] received;
                    try { received = open.piece(wanted, meta); }
                    catch (IOException badPeer) { break; }
                    // A write/sync failure is local, not something retrying a different peer can fix.
                    pieces.accept(out, wanted, received);
                    progress.update(pieces.received());
                }
                if (pieces.wanted() == -1) { out.getFD().sync(); return true; }
            }
        }
        return pieces.wanted() == -1;
    }
}
