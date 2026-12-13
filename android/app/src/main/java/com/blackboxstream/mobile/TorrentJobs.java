package com.blackboxstream.mobile;

import android.content.Context;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

final class TorrentJobs {
    private static final ConcurrentHashMap<Integer, TorrentTransfer.Pieces> STREAMS = new ConcurrentHashMap<>();
    private static final String PREFIX = "torrent:";
    private TorrentJobs() { }

    static File descriptor(Context context, String hash) throws IOException {
        if (!hash.matches("[0-9a-f]{40}")) throw new IOException("Invalid torrent identifier.");
        File dir = new File(context.getFilesDir(), "torrent-info");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new IOException("Could not open torrent storage.");
        return new File(dir, hash + ".torrent");
    }

    static MediaEntry save(Context context, TorrentMeta meta, TorrentMeta.Item file) throws IOException {
        return save(context, meta, file, file.name);
    }

    static synchronized void cacheDescriptor(Context context, TorrentMeta meta) throws IOException {
        String hex = TorrentMeta.hex(meta.hash);
        File path = descriptor(context, hex);
        File temp = new File(path.getParentFile(), hex + ".part");
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) { out.write(meta.packed()); out.getFD().sync(); }
            if (!temp.renameTo(path)) throw new IOException("Could not keep the validated torrent metadata.");
        } finally { temp.delete(); }
    }

    static synchronized MediaEntry save(Context context, TorrentMeta meta, TorrentMeta.Item file, String title) throws IOException {
        cacheDescriptor(context, meta);
        String hex = TorrentMeta.hex(meta.hash);
        return new MediaEntry(title, file.kind(), PREFIX + hex + ":" + file.index);
    }

    static void run(Context context, MediaEntry e, File part, OfflineTransfer.Monitor monitor) throws IOException {
        String[] fields = e.source.split(":");
        if (fields.length != 3 || !fields[2].matches("[0-9]{1,4}")) throw new OfflineTransfer.Rejected("Invalid torrent selection.");
        TorrentMeta meta;
        try { meta = TorrentMeta.read(TorrentMeta.slurp(new FileInputStream(descriptor(context, fields[1])), 4 * 1024 * 1024)); }
        catch (IOException missing) { throw new OfflineTransfer.Rejected("Open the magnet or .torrent again to restore its verified metadata."); }
        int index = Integer.parseInt(fields[2]);
        if (index >= meta.items.size() || !TorrentMeta.hex(meta.hash).equals(fields[1])) throw new OfflineTransfer.Rejected("Invalid torrent selection.");
        TorrentMeta.Item item = meta.items.get(index);
        if (!item.streamable()) throw new OfflineTransfer.Rejected("This torrent file is not available for media playback.");
        TorrentTransfer.Pieces pieces = new TorrentTransfer.Pieces(part, meta, item);
        // Create the sparse target before exposing the reader; playback waits only for bytes to arrive.
        try (FileOutputStream file = new FileOutputStream(part, false)) { }
        monitor.total(item.length);
        STREAMS.put(e.transfer, pieces);
        try { TorrentTransfer.download(meta, item, pieces, part, new TorrentNetwork(monitor::stopped), monitor::stopped, received -> { }); }
        catch (IOException failure) {
            pieces.abandon();
            if (monitor.stopped()) throw failure;
            throw new OfflineTransfer.Rejected(failure.getMessage() == null ? "The torrent transfer failed. Check available seeders and space." : failure.getMessage());
        } finally { STREAMS.remove(e.transfer, pieces); }
    }

    static boolean streaming(MediaEntry e) { return received(e) > 0; }
    static boolean active(MediaEntry e) { return e != null && e.transfer >= 0 && STREAMS.containsKey(e.transfer); }
    static long received(MediaEntry e) { TorrentTransfer.Pieces p = e == null ? null : STREAMS.get(e.transfer); return p == null ? 0 : p.received(); }
    static int activePeers(MediaEntry e) { TorrentTransfer.Pieces p = e == null ? null : STREAMS.get(e.transfer); return p == null ? 0 : p.activePeers(); }
    static TorrentMeta.Item selectedFile(Context context, MediaEntry e) throws IOException {
        String[] fields = e == null ? new String[0] : e.source.split(":");
        if (fields.length != 3 || !fields[1].matches("[0-9a-f]{40}") || !fields[2].matches("[0-9]{1,4}"))
            throw new IOException("Invalid torrent selection.");
        TorrentMeta meta;
        try { meta = TorrentMeta.read(TorrentMeta.slurp(new FileInputStream(descriptor(context, fields[1])), 4 * 1024 * 1024)); }
        catch (IOException missing) { throw new IOException("Open the magnet or .torrent again to restore its verified metadata."); }
        int index = Integer.parseInt(fields[2]);
        if (index >= meta.items.size() || !TorrentMeta.hex(meta.hash).equals(fields[1])) throw new IOException("Invalid torrent selection.");
        TorrentMeta.Item item = meta.items.get(index);
        if (!item.streamable()) throw new IOException("This torrent file is not available for media playback.");
        return item;
    }
    static MediaBytes open(LibraryStore store, MediaEntry entry) throws IOException {
        long deadline = System.nanoTime() + 45_000_000_000L;
        for (;;) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("Torrent stream opening was interrupted.");
            MediaEntry current = store.get(entry.id);
            if (current == null || !current.torrent()) throw new IOException("This torrent was removed.");
            if (store.isOffline(current)) return new FileMediaBytes(store.offline(current));
            if (current.transferError != null) throw new IOException(current.transferError);
            if (current.transfer < 0) throw new IOException("The torrent transfer is no longer queued.");
            TorrentTransfer.Pieces pieces = STREAMS.get(current.transfer);
            if (pieces != null) return pieces.reader();
            if (System.nanoTime() - deadline >= 0) throw new IOException("Waiting for the torrent worker to start timed out.");
            try { Thread.sleep(100); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException("Torrent stream opening was interrupted.", interrupted);
            }
        }
    }
    static void cancel(MediaEntry e) { TorrentTransfer.Pieces p = STREAMS.get(e.transfer); if (p != null) p.abandon(); }

}
