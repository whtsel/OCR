package com.blackboxstream.mobile;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.io.RandomAccessFile;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Host-side checks for the exact parsers and transport shipped in the APK. */
public final class HostChecks {
    private static int checks;
    private interface Action { void run() throws Exception; }

    private static void check(String name, boolean pass) {
        if (!pass) throw new AssertionError(name);
        checks++;
        System.out.println("PASS " + name);
    }

    private static void expect(String name, Class<? extends Exception> type, Action action) throws Exception {
        try { action.run(); }
        catch (Exception thrown) {
            if (!type.isInstance(thrown)) throw new AssertionError(name, thrown);
            check(name, true);
            return;
        }
        throw new AssertionError(name + " did not reject invalid input");
    }

    private static void parsers() throws Exception {
        check("strip fragments without changing a signed query", "https://test.example/a%20b.mp4?token=x%3D%2B"
                .equals(MediaSources.https(" HTTPS://test.example/a%20b.mp4?token=x%3D%2B#t=4 ")));
        check("title from URL path", "a b".equals(MediaSources.titleFor("https://test.example/a%20b.mp4?token=2")));
        check("HLS recognized with case and query", MediaSources.hls("https://test.example/media.M3U8?sig=1"));
        check("audio inferred by URL path", MediaSources.infer(null, "https://test.example/a.AAC#live") == MediaEntry.Kind.MUSIC);
        check("torrent media selection accepts extensionless and unfamiliar names",
                new TorrentMeta.Item(0, "feature", 0, 100, false, null).streamable()
                        && new TorrentMeta.Item(0, "feature.custom", 0, 100, false, null).streamable());
        check("torrent media selection still rejects padding, empty files, and files over 4 GiB",
                !new TorrentMeta.Item(0, "feature", 0, 100, true, null).streamable()
                        && !new TorrentMeta.Item(0, "feature", 0, 0, false, null).streamable()
                        && !new TorrentMeta.Item(0, "feature", 0, OfflineTransfer.LIMIT_BYTES + 1, false, null).streamable());
        byte[] mp4Header = new byte[12]; System.arraycopy("ftyp".getBytes(StandardCharsets.US_ASCII), 0, mp4Header, 4, 4);
        check("torrent stream MIME is identified from MP4 bytes without a filename extension",
                "video/mp4".equals(MediaSources.sniffMimeType(mp4Header, mp4Header.length)));
        System.arraycopy("M4A ".getBytes(StandardCharsets.US_ASCII), 0, mp4Header, 8, 4);
        check("torrent stream MIME recognizes an audio MP4 brand", "audio/mp4".equals(MediaSources.sniffMimeType(mp4Header, mp4Header.length)));
        byte[] webmHeader = new byte[32];
        webmHeader[0] = 0x1a; webmHeader[1] = 0x45; webmHeader[2] = (byte) 0xdf; webmHeader[3] = (byte) 0xa3;
        System.arraycopy("webm".getBytes(StandardCharsets.US_ASCII), 0, webmHeader, 12, 4);
        check("torrent stream MIME recognizes WebM bytes", "video/webm".equals(MediaSources.sniffMimeType(webmHeader, webmHeader.length)));
        check("unknown bytes retain safe generic MIME", "application/octet-stream".equals(MediaSources.sniffMimeType(new byte[] {1, 2, 3, 4}, 4)));
        expect("reject HTTP", IllegalArgumentException.class, () -> MediaSources.https("http://test.example/a.mp4"));
        expect("reject embedded login", IllegalArgumentException.class, () -> MediaSources.https("https://u:p@test.example/a.mp4"));
        expect("reject magnet as media link", IllegalArgumentException.class, () -> MediaSources.https("magnet:?xt=sample"));
        expect("reject local file URLs", IllegalArgumentException.class, () -> MediaSources.https("file:///data/a.mp4"));
        expect("reject impossible port", IllegalArgumentException.class, () -> MediaSources.https("https://test.example:70000/a.mp4"));
        MediaSources.ImportResult result = MediaSources.parsePlaylist("\uFEFF#EXTM3U\r\n"
                + "#EXTINF:-1 tvg-name=\"A, B\" group-title=\"TV Series\", A, B\r\nseries/e01.mp4\r\n"
                + "#EXTINF:-1, Orbit\r\n#EXTGRP:Music\r\n/low-orbit.m4a?token=3\r\n"
                + "https://test.example/catalog/series/e01.mp4\r\nhttp://test.example/a.mp4\r\nfile:///secret.mp4\r\n",
                URI.create("https://test.example/catalog/list.m3u"));
        check("BOM, quoted metadata, category + relative resolution", result.entries.size() == 2
                && result.entries.get(0).source.equals("https://test.example/catalog/series/e01.mp4")
                && result.entries.get(0).title.equals("A, B") && result.entries.get(0).kind == MediaEntry.Kind.SERIES
                && result.entries.get(1).kind == MediaEntry.Kind.MUSIC);
        check("skips repeated and disallowed links", result.skipped == 3);
        MediaSources.ImportResult torrentList = MediaSources.parsePlaylist("#EXTM3U\n#EXTINF:-1 group-title=\"Series\", Episode 1\n"
                + "magnet:?xt=urn:btih:08ada5a7a6183aae1e09d831df6748d566095a10\n#EXTINF:-1, Feature\nrelease.torrent?ticket=1\n"
                + "magnet:?xt=bad\nhttp://example.test/insecure.torrent\n", URI.create("https://example.test/cinema/catalog.m3u"));
        check("M3U catalogues keep valid magnet and exact .torrent sources searchable by title", torrentList.entries.size() == 2
                && torrentList.entries.get(0).unresolvedTorrent() && torrentList.entries.get(0).kind == MediaEntry.Kind.SERIES
                && torrentList.entries.get(1).source.equals("https://example.test/cinema/release.torrent?ticket=1")
                && torrentList.entries.get(1).unresolvedTorrent() && !torrentList.entries.get(1).remote() && torrentList.skipped == 2);
        StringBuilder large = new StringBuilder("#EXTM3U\n");
        for (int i = 0; i < MediaSources.MAX_ENTRIES + 1; i++) large.append("https://test.example/").append(i).append(".mp4\n");
        result = MediaSources.parsePlaylist(large.toString(), null);
        check("bounded catalog size", result.entries.size() == MediaSources.MAX_ENTRIES && result.skipped == 1);
        expect("HLS segments aren't imported as library items", IOException.class,
                () -> MediaSources.parsePlaylist("#EXTM3U\n#EXT-X-TARGETDURATION:1\nhttps://test.example/s1.ts\n", null));
        expect("oversize playlist rejected while reading", IOException.class, () -> MediaSources.readPlaylist(
                new ByteArrayInputStream(new byte[MediaSources.MAX_PLAYLIST_BYTES + 1]), null));
    }

    private static void mediaRanges() throws Exception {
        byte[] bytes = "0123456789".getBytes(StandardCharsets.US_ASCII);
        class Memory implements MediaBytes {
            boolean closed;
            @Override public long size() { return bytes.length; }
            @Override public int read(long offset, byte[] out, int start, int count) {
                if (offset >= bytes.length) return -1;
                int n = (int) Math.min(count, bytes.length - offset);
                System.arraycopy(bytes, (int) offset, out, start, n);
                return n;
            }
            @Override public void close() { closed = true; }
        }
        Memory media = new Memory();
        MediaRange range = MediaRange.parse("bytes=2-5", bytes.length);
        check("media byte-range range parses an exact inclusive interval", range != null && range.partial
                && range.start == 2 && range.length == 4 && range.contentRange().equals("bytes 2-5/10"));
        try (java.io.InputStream in = range.open(media)) {
            check("media byte-range range reads only the requested bytes",
                    Arrays.equals(new byte[] {'2','3','4','5'}, TorrentMeta.slurp(in, 100)));
        }
        check("closing a media byte-range response releases its media reader", media.closed);
        MediaRange suffix = MediaRange.parse("bytes=-3", bytes.length);
        try (java.io.InputStream in = suffix.open(new Memory())) {
            check("media byte-range supports suffix ranges used for trailing MP4 metadata",
                    "789".equals(new String(TorrentMeta.slurp(in, 100), StandardCharsets.US_ASCII)));
        }
        MediaRange full = MediaRange.parse(null, bytes.length);
        check("media byte-range supports a full stream when the client omits Range",
                full != null && !full.partial && full.length == bytes.length);
        check("media byte-range clips an open-ended range to the file size",
                MediaRange.parse("bytes=8-", bytes.length).contentRange().equals("bytes 8-9/10"));
        check("media byte-range rejects unsatisfiable and multipart ranges",
                MediaRange.parse("bytes=10-", bytes.length) == null && MediaRange.parse("bytes=0-1,4-5", bytes.length) == null);
        check("media byte-range rejects malformed ranges and empty media",
                MediaRange.parse("bytes=x-y", bytes.length) == null && MediaRange.parse("bytes=0-1", 0) == null);

        File local = File.createTempFile("bbx-media-range-", ".mp4");
        try {
            Files.write(local.toPath(), bytes);
            byte[] chunk = new byte[4];
            try (MediaBytes offline = new FileMediaBytes(local)) {
                check("offline media reader opens the exact completed-copy size", offline.size() == bytes.length);
                check("offline media reader supports random byte seeks", offline.read(6, chunk, 0, chunk.length) == 4
                        && Arrays.equals(new byte[] {'6','7','8','9'}, chunk));
                check("offline media reader clips reads at end of file", offline.read(8, chunk, 0, chunk.length) == 2
                        && chunk[0] == '8' && chunk[1] == '9');
                check("offline media reader reports EOF past the completed copy", offline.read(bytes.length, chunk, 0, 1) == -1);
            }
            try (java.io.InputStream in = MediaRange.parse("bytes=7-9", bytes.length).open(new FileMediaBytes(local))) {
                check("offline copies use the same bounded range response as live torrents",
                        "789".equals(new String(TorrentMeta.slurp(in, 100), StandardCharsets.US_ASCII)));
            }
        } finally { local.delete(); }
    }

    private static void streamServer() throws Exception {
        byte[] data = "matroska-byte-range-fixture".getBytes(StandardCharsets.US_ASCII);
        class Memory implements MediaBytes {
            private final byte[] bytes;
            Memory(byte[] bytes) { this.bytes = bytes; }
            @Override public long size() { return bytes.length; }
            @Override public int read(long offset, byte[] out, int start, int count) {
                if (offset >= bytes.length) return -1;
                int n = (int) Math.min(count, bytes.length - offset);
                System.arraycopy(bytes, (int) offset, out, start, n);
                return n;
            }
            @Override public void close() { }
        }
        try (TorrentStreamServer server = TorrentStreamServer.start(() -> new Memory(data), data.length, "feature.mkv")) {
            URL stream = new URL(server.url());
            HttpURLConnection range = (HttpURLConnection) stream.openConnection();
            range.setRequestProperty("Range", "bytes=2-8");
            range.setConnectTimeout(2000); range.setReadTimeout(2000);
            try {
                check("LibVLC loopback bridge serves an exact HTTP byte range", range.getResponseCode() == 206
                        && range.getContentLengthLong() == 7);
                check("LibVLC loopback bridge preserves Matroska MIME and Content-Range",
                        "video/x-matroska".equals(range.getContentType())
                                && ("bytes 2-8/" + data.length).equals(range.getHeaderField("Content-Range")));
                check("LibVLC receives only the selected range bytes",
                        Arrays.equals(Arrays.copyOfRange(data, 2, 9), TorrentMeta.slurp(range.getInputStream(), 100)));
            } finally { range.disconnect(); }
            String rangeTrace = server.diagnostics();
            check("LibVLC loopback diagnostics count the HTTP range and served bytes",
                    rangeTrace.contains("requests=1") && rangeTrace.contains("sourceOpens=1")
                            && rangeTrace.contains("sent=7") && rangeTrace.contains("last=GET/complete"));

            HttpURLConnection head = (HttpURLConnection) stream.openConnection();
            head.setRequestMethod("HEAD");
            try {
                check("LibVLC loopback bridge answers HEAD without opening media bytes",
                        head.getResponseCode() == 200 && head.getContentLengthLong() == data.length);
            } finally { head.disconnect(); }

            HttpURLConnection unknown = (HttpURLConnection) new URL("http://127.0.0.1:" + stream.getPort() + "/not-the-secret-route").openConnection();
            try { check("LibVLC loopback bridge rejects requests without its random route", unknown.getResponseCode() == 404); }
            finally { unknown.disconnect(); }
        }
    }

    private static void unverifiedTorrentPieces(File directory) throws Exception {
        byte[] original = new byte[] {11, 12, 13, 14, 21, 22, 23, 24};
        byte[] hashes = new byte[40];
        System.arraycopy(TorrentMeta.sha1(Arrays.copyOfRange(original, 0, 4)), 0, hashes, 0, 20);
        System.arraycopy(TorrentMeta.sha1(Arrays.copyOfRange(original, 4, 8)), 0, hashes, 20, 20);
        Map<String,Object> info = new HashMap<>();
        info.put("length", original.length); info.put("name", "unverified.mkv");
        info.put("piece length", 4); info.put("pieces", hashes);
        Map<String,Object> root = new HashMap<>(); root.put("info", info);
        TorrentMeta meta = TorrentMeta.read(Bencode.encode(root));
        TorrentMeta.Item item = meta.items.get(0);
        File target = File.createTempFile("bbx-unverified-", ".part", directory);
        try {
            TorrentTransfer.Pieces pieces = new TorrentTransfer.Pieces(target, meta, item);
            try (MediaBytes reader = pieces.reader(); RandomAccessFile output = new RandomAccessFile(target, "rw")) {
                output.setLength(item.length);
                byte[] actual = new byte[4];
                CountDownLatch entered = new CountDownLatch(1);
                FutureTask<Integer> blocked = new FutureTask<>(() -> {
                    entered.countDown();
                    return reader.read(0, actual, 0, actual.length);
                });
                Thread readThread = new Thread(blocked, "host-unverified-piece-read");
                readThread.start();
                check("torrent reader waits for bytes to arrive instead of returning sparse zeros",
                        entered.await(2, TimeUnit.SECONDS));
                Thread.sleep(120);
                check("torrent reader does not wait for a piece hash after arrival", !blocked.isDone());
                byte[] corrupted = Arrays.copyOfRange(original, 0, 4);
                corrupted[0] ^= 0x7f;
                pieces.accept(output, 0, corrupted);
                int count = blocked.get(2, TimeUnit.SECONDS);
                check("torrent reader exposes received bytes even when their SHA-1 is wrong",
                        count == corrupted.length && Arrays.equals(corrupted, actual)
                                && pieces.received() == corrupted.length);
            }
        } finally { target.delete(); }
    }

    private static Thread startPiecePeer(ServerSocket listener, byte[] hash, byte[] media, CountDownLatch requests,
                                         AtomicInteger activeRequests, AtomicInteger maxRequests,
                                         AtomicReference<Throwable> failure) {
        Thread peer = new Thread(() -> {
            byte[] bittorrent = "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);
            try (ServerSocket server = listener; Socket socket = server.accept()) {
                socket.setSoTimeout(5000);
                DataInputStream in = new DataInputStream(socket.getInputStream());
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                int protocolSize = in.readUnsignedByte();
                byte[] protocol = new byte[protocolSize]; in.readFully(protocol);
                byte[] reserved = new byte[8]; in.readFully(reserved);
                byte[] requestedHash = new byte[20]; in.readFully(requestedHash);
                byte[] clientId = new byte[20]; in.readFully(clientId);
                if (protocolSize != bittorrent.length || !Arrays.equals(protocol, bittorrent) || !Arrays.equals(requestedHash, hash))
                    throw new IOException("Piece peer asked for the wrong torrent.");
                out.writeByte(bittorrent.length); out.write(bittorrent); out.write(new byte[8]); out.write(hash); out.write(new byte[20]);
                int pieces = (media.length + 16383) / 16384;
                byte[] bitfield = new byte[(pieces + 7) / 8];
                for (int i = 0; i < pieces; i++) bitfield[i / 8] |= (byte) (128 >>> (i % 8));
                out.writeInt(bitfield.length + 1); out.writeByte(5); out.write(bitfield);
                out.writeInt(1); out.writeByte(1); out.flush();
                int piece = -1, begin = -1, length = -1;
                while (piece < 0) {
                    int size = in.readInt();
                    if (size == 0) continue;
                    if (size < 1 || size > 128 * 1024) throw new IOException("Invalid peer message.");
                    byte[] message = new byte[size]; in.readFully(message);
                    if (message[0] == 6) {
                        if (message.length != 13) throw new IOException("Invalid piece request.");
                        DataInputStream fields = new DataInputStream(new ByteArrayInputStream(message, 1, 12));
                        piece = fields.readInt(); begin = fields.readInt(); length = fields.readInt();
                    }
                }
                int current = activeRequests.incrementAndGet();
                maxRequests.updateAndGet(previous -> Math.max(previous, current));
                requests.countDown();
                requests.await(1800, TimeUnit.MILLISECONDS);
                if (piece < 0 || begin < 0 || length <= 0 || piece * 16384L + begin + length > media.length)
                    throw new IOException("Piece request was out of bounds.");
                byte[] block = Arrays.copyOfRange(media, piece * 16384 + begin, piece * 16384 + begin + length);
                out.writeInt(9 + block.length); out.writeByte(7); out.writeInt(piece); out.writeInt(begin); out.write(block); out.flush();
                activeRequests.decrementAndGet();
            } catch (Throwable failed) { failure.compareAndSet(null, failed); }
        }, "blackbox-parallel-piece-peer");
        peer.start();
        return peer;
    }

    private static void parallelPeerDownload(File directory) throws Exception {
        byte[] media = new byte[32768];
        for (int i = 0; i < media.length; i++) media[i] = (byte) (i * 31 + 7);
        byte[] hashes = new byte[40];
        for (int i = 0; i < 2; i++) System.arraycopy(TorrentMeta.sha1(Arrays.copyOfRange(media, i * 16384, (i + 1) * 16384)),
                0, hashes, i * 20, 20);
        Map<String,Object> info = new HashMap<>();
        info.put("length", media.length); info.put("name", "parallel.mkv"); info.put("private", 1L);
        info.put("piece length", 16384); info.put("pieces", hashes);
        Map<String,Object> root = new HashMap<>(); root.put("info", info);
        TorrentMeta base = TorrentMeta.read(Bencode.encode(root));
        File output = new File(directory, "parallel-peer.part");
        try (ServerSocket first = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"));
             ServerSocket second = new ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch requests = new CountDownLatch(2);
            AtomicInteger active = new AtomicInteger(), maximum = new AtomicInteger();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread left = startPiecePeer(first, base.hash, media, requests, active, maximum, failure);
            Thread right = startPiecePeer(second, base.hash, media, requests, active, maximum, failure);
            String magnet = "magnet:?xt=urn:btih:" + TorrentMeta.hex(base.hash)
                    + "&x.pe=127.0.0.1%3A" + first.getLocalPort() + "&x.pe=127.0.0.1%3A" + second.getLocalPort();
            TorrentMeta meta = base.withMagnet(TorrentMeta.magnet(magnet));
            TorrentTransfer.Pieces pieces = new TorrentTransfer.Pieces(output, meta, meta.items.get(0));
            TorrentTransfer.download(meta, meta.items.get(0), pieces, output,
                    new TorrentNetwork(() -> false, Collections.emptyList()), () -> false, n -> { });
            left.join(4000); right.join(4000);
            if (left.isAlive() || right.isAlive()) throw new AssertionError("Parallel piece peers did not finish.");
            if (failure.get() != null) throw new AssertionError("Parallel piece fixture failed.", failure.get());
            check("torrent downloader requests pieces from multiple peers concurrently",
                    maximum.get() >= 2 && pieces.activePeers() == 0 && Arrays.equals(media, Files.readAllBytes(output.toPath())));
        } finally { output.delete(); }
    }

    private static Thread startPeerWithoutMetadata(ServerSocket listener, byte[] hash, AtomicReference<Throwable> failure, int index) {
        return new Thread(() -> {
            byte[] bittorrent = "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);
            try (ServerSocket server = listener; Socket socket = server.accept()) {
                socket.setSoTimeout(5000);
                DataInputStream in = new DataInputStream(socket.getInputStream());
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                int protocolSize = in.readUnsignedByte();
                byte[] protocol = new byte[protocolSize]; in.readFully(protocol);
                byte[] reserved = new byte[8]; in.readFully(reserved);
                byte[] requestedHash = new byte[20]; in.readFully(requestedHash);
                byte[] clientId = new byte[20]; in.readFully(clientId);
                if (protocolSize != bittorrent.length || !Arrays.equals(protocol, bittorrent) || !Arrays.equals(requestedHash, hash))
                    throw new IOException("Peer asked for the wrong torrent.");
                // A valid BitTorrent handshake, but no BEP 10 extension support.
                out.writeByte(bittorrent.length); out.write(bittorrent); out.write(new byte[8]); out.write(hash); out.write(new byte[20]); out.flush();
            } catch (Throwable failed) { failure.compareAndSet(null, failed); }
        }, "blackbox-no-metadata-peer-" + index);
    }

    private static void metadataPeer() throws Exception {
        byte[] media = "test".getBytes(StandardCharsets.US_ASCII);
        Map<String,Object> info = new HashMap<>();
        info.put("length", media.length);
        info.put("name", "fixture.mp4");
        info.put("piece length", 16384);
        info.put("pieces", TorrentMeta.sha1(media));
        byte[] exactInfo = Bencode.encode(info);
        byte[] hash = TorrentMeta.sha1(exactInfo);
        ArrayList<String> phases = new ArrayList<>();
        AtomicReference<Throwable> peerFailure = new AtomicReference<>();
        ArrayList<ServerSocket> noMetadataListeners = new ArrayList<>();
        ArrayList<Thread> noMetadataPeers = new ArrayList<>();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(5000);
            Thread peer = new Thread(() -> {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(5000);
                    DataInputStream in = new DataInputStream(socket.getInputStream());
                    DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                    int protocolSize = in.readUnsignedByte();
                    byte[] protocol = new byte[protocolSize]; in.readFully(protocol);
                    byte[] reserved = new byte[8]; in.readFully(reserved);
                    byte[] requestedHash = new byte[20]; in.readFully(requestedHash);
                    byte[] clientId = new byte[20]; in.readFully(clientId);
                    if (!Arrays.equals(requestedHash, hash)) throw new IOException("Peer asked for the wrong torrent.");
                    byte[] bittorrent = "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);
                    byte[] flags = new byte[8]; flags[5] = 0x10;
                    out.writeByte(bittorrent.length); out.write(bittorrent); out.write(flags); out.write(hash);
                    out.write(new byte[20]); out.flush();

                    int helloLength = in.readInt();
                    byte[] clientHello = new byte[helloLength]; in.readFully(clientHello);
                    if (clientHello.length < 3 || clientHello[0] != 20 || clientHello[1] != 0)
                        throw new IOException("Missing extension handshake.");
                    Bencode.Node clientExtensions = Bencode.prefix(clientHello, 2).get("m");
                    int localMetadataId = (int) TorrentMeta.num(clientExtensions, "ut_metadata", -1);
                    if (localMetadataId != 1) throw new IOException("Unexpected local metadata extension ID.");
                    Map<String,Object> mapping = new HashMap<>(); mapping.put("ut_metadata", 3);
                    Map<String,Object> hello = new HashMap<>(); hello.put("m", mapping); hello.put("metadata_size", exactInfo.length);
                    byte[] encodedHello = Bencode.encode(hello);
                    out.writeInt(encodedHello.length + 2); out.writeByte(20); out.writeByte(0); out.write(encodedHello); out.flush();

                    int requestLength = in.readInt();
                    byte[] request = new byte[requestLength]; in.readFully(request);
                    if (request.length < 3 || request[0] != 20 || request[1] != 3)
                        throw new IOException("Missing BEP 9 metadata request.");
                    Bencode.Node requestBody = Bencode.prefix(request, 2);
                    int piece = (int) TorrentMeta.num(requestBody, "piece", -1);
                    if (TorrentMeta.num(requestBody, "msg_type", -1) != 0 || piece != 0)
                        throw new IOException("Unexpected BEP 9 request.");
                    Map<String,Object> header = new HashMap<>(); header.put("msg_type", 1); header.put("piece", piece);
                    byte[] encodedHeader = Bencode.encode(header);
                    out.writeInt(encodedHeader.length + 2 + exactInfo.length);
                    out.writeByte(20); out.writeByte(localMetadataId); out.write(encodedHeader); out.write(exactInfo); out.flush();
                } catch (Throwable failed) { peerFailure.set(failed); }
            }, "blackbox-bep9-fixture");

            StringBuilder magnet = new StringBuilder("magnet:?xt=urn:btih:").append(TorrentMeta.hex(hash));
            for (int i = 0; i < 8; i++) {
                ServerSocket unavailable = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                unavailable.setSoTimeout(5000);
                noMetadataListeners.add(unavailable);
                Thread noMetadataPeer = startPeerWithoutMetadata(unavailable, hash, peerFailure, i);
                noMetadataPeers.add(noMetadataPeer);
                noMetadataPeer.start();
                magnet.append("&x.pe=127.0.0.1%3A").append(unavailable.getLocalPort());
            }
            magnet.append("&x.pe=127.0.0.1%3A").append(listener.getLocalPort());
            peer.start();
            TorrentMeta resolved = new TorrentNetwork(() -> false, Collections.emptyList(), phases::add)
                    .resolve(TorrentMeta.magnet(magnet.toString()));
            peer.join(5000);
            if (peer.isAlive()) throw new AssertionError("BEP 9 peer fixture did not finish.");
            for (Thread noMetadataPeer : noMetadataPeers) {
                noMetadataPeer.join(5000);
                if (noMetadataPeer.isAlive()) throw new AssertionError("A non-metadata peer fixture did not finish.");
            }
            if (peerFailure.get() != null) throw new AssertionError("BEP 9 peer fixture failed.", peerFailure.get());
            check("magnet lookup retrieves and verifies BEP 9 metadata after eight peers lack extensions",
                    Arrays.equals(exactInfo, resolved.info) && resolved.items.size() == 1 && resolved.items.get(0).streamable());
            check("magnet lookup reports its bounded parallel metadata attempt", phases.stream().anyMatch(s -> s.contains("peer hints"))
                    && phases.stream().anyMatch(s -> s.contains("9 discovered peers in parallel")));
        } finally {
            for (ServerSocket unavailable : noMetadataListeners) try { unavailable.close(); } catch (IOException ignored) { }
        }
    }

    private static void webSeeds(String base, String hash, File path, byte[] video) throws Exception {
        String magnet = "magnet:?xt=urn:btih:";
        TorrentNetwork network = new TorrentNetwork(() -> false, Collections.emptyList());
        TorrentMeta good = network.resolve(TorrentMeta.magnet(magnet + hash + "&xs=" + base + "/exact.torrent"));
        check("exact HTTPS descriptor resolves without trackers or DHT", TorrentMeta.hex(good.hash).equals(hash)
                && good.webSeeds.equals(Collections.singletonList(base + "/seed/good/")));
        expect("mismatched xs descriptor is not accepted as the selected magnet", IOException.class,
               () -> network.resolve(TorrentMeta.magnet(magnet + hash + "&xs=" + base + "/other.torrent")));
        String corrupt = base + "/seed/corrupt/";
        TorrentMeta meta = good.withMagnet(TorrentMeta.magnet(magnet + hash + "&ws=" + corrupt));
        TorrentMeta.Item media = meta.items.get(2);
        check("cached exact metadata preserves web seed hints, encoding and pad files", meta.webSeeds.size() == 2
                && meta.webSeeds.get(0).equals(corrupt) && media.length == video.length && meta.items.get(1).padded
                && TorrentWebSeed.itemUrl(meta, media, meta.webSeeds.get(1)).endsWith("/Open%20cinema/dawn.mp4"));
        byte[] badPiece = TorrentWebSeed.piece(meta, corrupt, 0, () -> false);
        int mediaByte = (int) (media.offset % meta.pieceLength);
        check("web seed returns correctly framed bytes without comparing their piece SHA-1",
                badPiece.length == meta.pieceLength && badPiece[mediaByte] == (byte) (video[0] ^ 1));
        for (String mode : Arrays.asList("bad-range", "ignore-range", "encoded", "downgrade")) {
            expect("web seed rejects " + mode, IOException.class,
                   () -> TorrentWebSeed.piece(meta, base + "/seed/" + mode + "/", 1, () -> false));
        }
        TorrentTransfer.Pieces pieces = new TorrentTransfer.Pieces(path, meta, media);
        TorrentTransfer.download(meta, media, pieces, path, network, () -> false, n -> { });
        check("torrent transfer accepts corrupt web-seed pieces instead of verifying content hashes",
                pieces.received() == video.length && !Arrays.equals(video, Files.readAllBytes(path.toPath())));

        File goodPath = new File(path.getParentFile(), "web-seed-good.part");
        TorrentTransfer.Pieces goodPieces = new TorrentTransfer.Pieces(goodPath, good, good.items.get(2));
        TorrentTransfer.download(good, good.items.get(2), goodPieces, goodPath, network, () -> false, n -> { });
        check("correct web-seed pieces still assemble the exact selected media",
                goodPieces.received() == video.length && Arrays.equals(video, Files.readAllBytes(goodPath.toPath())));
    }

    public static void main(String[] args) throws Exception {
        parsers();
        mediaRanges();
        streamServer();
        File sourceDir = new File(args[1]);
        File part = new File(args[2], "file.part");
        File tag = new File(args[2], "file.tag");
        String base = args[0];
        byte[] video = Files.readAllBytes(new File(sourceDir, "dawn.mp4").toPath());
        byte[] audio = Files.readAllBytes(new File(sourceDir, "orbit.m4a").toPath());
        metadataPeer();
        webSeeds(base, args[3], new File(args[2], "web-seed.part"), video);
        unverifiedTorrentPieces(new File(args[2]));
        parallelPeerDownload(new File(args[2]));
        AtomicLong total = new AtomicLong();
        OfflineTransfer.Monitor monitor = new OfflineTransfer.Monitor() {
            @Override public boolean stopped() { return false; }
            @Override public void total(long size) { total.set(size); }
        };
        MediaSources.ImportResult playlist = MediaSources.fetchPlaylist(base + "/playlist-redirect");
        check("HTTPS M3U redirects and resolves against the final URL", playlist.entries.size() == 2
                && playlist.entries.get(0).source.equals(base + "/catalog/dawn.mp4") && playlist.skipped == 1);
        OfflineTransfer.download(base + "/redirect", part, tag, monitor);
        check("HTTPS file after redirect matches original bytes and length", total.get() == video.length
                && Arrays.equals(video, Files.readAllBytes(part.toPath())));
        expect("interrupted download does not finish", IOException.class, () -> OfflineTransfer.download(base + "/drop", part, tag, monitor));
        check("interruption left a resumable prefix", part.length() >= 32768 && part.length() < video.length && tag.length() > 0);
        OfflineTransfer.download(base + "/drop", part, tag, monitor);
        check("strong ETag + range resume reconstructs the full video", Arrays.equals(video, Files.readAllBytes(part.toPath())));
        expect("first connection for changed resource is interrupted", IOException.class,
                () -> OfflineTransfer.download(base + "/changed", part, tag, monitor));
        OfflineTransfer.download(base + "/changed", part, tag, monitor);
        check("changed ETag replaces partial data instead of appending", total.get() == audio.length
                && Arrays.equals(audio, Files.readAllBytes(part.toPath())));
        expect("first connection for stale range is interrupted", IOException.class,
                () -> OfflineTransfer.download(base + "/stale", part, tag, monitor));
        OfflineTransfer.download(base + "/stale", part, tag, monitor);
        check("416 falls back to a clean download", Arrays.equals(video, Files.readAllBytes(part.toPath())));
        expect("reject HTML response", OfflineTransfer.Rejected.class, () -> OfflineTransfer.download(base + "/html", part, tag, monitor));
        expect("reject playlist response on an extensionless link", OfflineTransfer.Rejected.class,
                () -> OfflineTransfer.download(base + "/manifest", part, tag, monitor));
        expect("reject HTTPS downgrade redirects", OfflineTransfer.Rejected.class,
                () -> OfflineTransfer.download(base + "/downgrade", part, tag, monitor));
        expect("reject missing files with a permanent error", OfflineTransfer.Rejected.class,
                () -> OfflineTransfer.download(base + "/404", part, tag, monitor));
        expect("reject oversized file before copying", OfflineTransfer.Rejected.class,
                () -> OfflineTransfer.download(base + "/huge", part, tag, monitor));
        expect("reject unexpected partial response", OfflineTransfer.Rejected.class,
                () -> OfflineTransfer.download(base + "/unsolicited", part, tag, monitor));
        File local = new File(args[2], "local.part");
        OfflineTransfer.copy(new ByteArrayInputStream(audio), local, monitor);
        check("copy phone-style InputStream byte for byte", Arrays.equals(audio, Files.readAllBytes(local.toPath())));
        expect("reject non-media bytes despite input source", OfflineTransfer.Rejected.class,
                () -> OfflineTransfer.copy(new ByteArrayInputStream("<html>wrong file</html>".getBytes(StandardCharsets.UTF_8)), local, monitor));
        expect("cancelled copy does not report success", IOException.class, () -> OfflineTransfer.copy(new ByteArrayInputStream(video), local,
                new OfflineTransfer.Monitor() {
                    @Override public boolean stopped() { return true; }
                    @Override public void total(long n) { }
                }));
        System.out.println(checks + " BlackBox host checks passed");
    }
}
