package com.blackboxstream.mobile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.security.MessageDigest;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;

/** Download-only BitTorrent v1 transport: TCP peers, BEP 9 metadata, HTTP(S)/UDP trackers and BEP 5 lookup. */
final class TorrentNetwork {
    interface Stop { boolean stopped(); }
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] PROTOCOL = "BitTorrent protocol".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PREFIX = "-BB0200-".getBytes(StandardCharsets.US_ASCII);
    private static final int BLOCK = 16 * 1024;
    private static final int MAX_IN_FLIGHT_BLOCKS = 32;
    private static final int TRACKER_LIMIT = 256 * 1024;
    private static final int MAX_PEERS = 60;
    private static final int MAX_CACHED_TORRENTS = 256;
    private static final long PEER_CACHE_NANOS = 180_000_000_000L;
    private static final int LOCAL_METADATA_ID = 1;
    private static final int IO_MS = 3500;
    private static final int MAX_PARALLEL_TRACKERS = 6;
    private static final int MAX_PEER_CHECKS = 8;
    private static final int MAX_WARM_PEERS = 3;
    private static final int MAX_METADATA_PEER_ATTEMPTS = 16;
    private static final int MAX_PARALLEL_METADATA_PEERS = 4;
    private static final int PREFETCH_IO_MS = 1500;
    private static final Map<String, PeerSnapshot> WARM_PEERS = new LinkedHashMap<String, PeerSnapshot>(32, .75f, true);

    private static final class PeerSnapshot {
        final List<InetSocketAddress> peers;
        final long expires;
        PeerSnapshot(List<InetSocketAddress> peers) {
            this.peers = peers;
            expires = System.nanoTime() + PEER_CACHE_NANOS;
        }
    }
    private static final int TRACKER_IO_MS = IO_MS;
    private static final int PORT = 49317; // Download-only: no inbound peer port is opened.
    private final byte[] peerId = random(20), nodeId = random(20);
    private final Stop stop;
    private final List<String> bootstrap;
    private final Consumer<String> progress;

    TorrentNetwork(Stop stop) {
        this(stop, Arrays.asList("router.bittorrent.com:6881", "dht.transmissionbt.com:6881", "router.utorrent.com:6881"), message -> { });
    }

    TorrentNetwork(Stop stop, Consumer<String> progress) {
        this(stop, Arrays.asList("router.bittorrent.com:6881", "dht.transmissionbt.com:6881", "router.utorrent.com:6881"), progress);
    }

    TorrentNetwork(Stop stop, List<String> bootstrap) { this(stop, bootstrap, message -> { }); }

    TorrentNetwork(Stop stop, List<String> bootstrap, Consumer<String> progress) {
        this.stop = stop; this.bootstrap = bootstrap; this.progress = progress == null ? message -> { } : progress;
        System.arraycopy(PREFIX, 0, peerId, 0, PREFIX.length);
    }

    TorrentMeta resolve(TorrentMeta.Magnet request) throws IOException {
        long until = deadline(55);
        Set<InetSocketAddress> tried = new HashSet<>();
        List<InetSocketAddress> warm = firstPeers(cachedPeers(request.hash), MAX_WARM_PEERS);
        if (!warm.isEmpty()) {
            progress.accept("Trying warmed peers before a fresh lookup…");
            TorrentMeta meta = tryMetadataPeers(request, warm, tried, until);
            if (meta != null) return meta;
        }
        for (String exact : request.exact) {
            check(until);
            progress.accept("Checking the magnet's HTTPS torrent descriptor…");
            try { return TorrentMeta.read(TorrentWebSeed.descriptor(exact)).withMagnet(request); }
            catch (IOException ignored) { /* Try the advertised peers and trackers. */ }
        }
        List<InetSocketAddress> candidates = peerHints(request.peers);
        if (!request.peers.isEmpty()) progress.accept("Trying the peer hints supplied by this magnet…");
        TorrentMeta meta = tryMetadataPeers(request, candidates, tried, until);
        if (meta != null) return meta;
        if (!request.trackers.isEmpty()) {
            progress.accept("Contacting the release's web trackers…");
            List<InetSocketAddress> peers = announce(request.hash, request.trackers, Collections.emptyList(), 1, until);
            meta = tryMetadataPeers(request, peers, tried, until);
            if (meta != null) return meta;
        }
        progress.accept("No tracker peer has answered yet; searching the public DHT…");
        List<InetSocketAddress> peers = dht(request.hash, Math.min(until, deadline(15)));
        meta = tryMetadataPeers(request, peers, tried, until);
        if (meta != null) return meta;
        throw new IOException("No peer supplied valid magnet metadata. Try a link with active seeders or import its .torrent file.");
    }

    private List<InetSocketAddress> peerHints(List<String> hints) {
        Set<InetSocketAddress> peers = new LinkedHashSet<>();
        for (String hint : hints) {
            if (peers.size() >= MAX_PEERS) break;
            try { peers.add(address(hint)); } catch (IOException | IllegalArgumentException ignored) { }
        }
        return new ArrayList<>(peers);
    }

    private static void addUnique(List<InetSocketAddress> target, List<InetSocketAddress> values) {
        for (InetSocketAddress peer : values) {
            if (target.size() >= MAX_PEERS) break;
            if (!target.contains(peer)) target.add(peer);
        }
    }

    private static List<InetSocketAddress> firstPeers(List<InetSocketAddress> peers, int limit) {
        return new ArrayList<>(peers.subList(0, Math.min(peers.size(), limit)));
    }

    private static synchronized void rememberPeers(byte[] hash, List<InetSocketAddress> peers) {
        if (peers == null || peers.isEmpty()) return;
        String key = TorrentMeta.hex(hash);
        PeerSnapshot old = WARM_PEERS.remove(key);
        LinkedHashSet<InetSocketAddress> combined = new LinkedHashSet<>(peers);
        if (old != null && old.expires - System.nanoTime() > 0) combined.addAll(old.peers);
        ArrayList<InetSocketAddress> bounded = new ArrayList<>();
        for (InetSocketAddress peer : combined) {
            if (bounded.size() >= MAX_PEERS) break;
            if (peer != null) bounded.add(peer);
        }
        WARM_PEERS.put(key, new PeerSnapshot(bounded));
        while (WARM_PEERS.size() > MAX_CACHED_TORRENTS) {
            String eldest = WARM_PEERS.keySet().iterator().next();
            WARM_PEERS.remove(eldest);
        }
    }

    private static synchronized List<InetSocketAddress> cachedPeers(byte[] hash) {
        String key = TorrentMeta.hex(hash);
        PeerSnapshot snapshot = WARM_PEERS.get(key);
        if (snapshot == null) return new ArrayList<>();
        if (snapshot.expires - System.nanoTime() <= 0) {
            WARM_PEERS.remove(key);
            return new ArrayList<>();
        }
        return new ArrayList<>(snapshot.peers);
    }

    private static synchronized void replacePeers(byte[] hash, List<InetSocketAddress> peers) {
        String key = TorrentMeta.hex(hash);
        WARM_PEERS.remove(key);
        if (peers == null || peers.isEmpty()) return;
        ArrayList<InetSocketAddress> bounded = new ArrayList<>();
        for (InetSocketAddress peer : peers) {
            if (bounded.size() >= MAX_PEERS) break;
            if (peer != null && !bounded.contains(peer)) bounded.add(peer);
        }
        if (bounded.isEmpty()) return;
        WARM_PEERS.put(key, new PeerSnapshot(bounded));
        while (WARM_PEERS.size() > MAX_CACHED_TORRENTS) {
            String eldest = WARM_PEERS.keySet().iterator().next();
            WARM_PEERS.remove(eldest);
        }
    }

    private TorrentMeta tryMetadataPeers(TorrentMeta.Magnet request, List<InetSocketAddress> peers,
                                         Set<InetSocketAddress> tried, long until) throws IOException {
        List<InetSocketAddress> candidates = new ArrayList<>();
        for (InetSocketAddress address : peers) {
            if (tried.contains(address)) continue;
            if (tried.size() >= MAX_METADATA_PEER_ATTEMPTS) break;
            tried.add(address);
            candidates.add(address);
        }
        if (candidates.isEmpty()) return null;
        check(until);
        progress.accept("Requesting the verified manifest from " + candidates.size()
                + (candidates.size() == 1 ? " discovered peer" : " discovered peers") + " in parallel…");

        int workers = Math.min(MAX_PARALLEL_METADATA_PEERS, candidates.size());
        ExecutorService metadataPeers = Executors.newFixedThreadPool(workers);
        CompletionService<MetadataFromPeer> completed = new ExecutorCompletionService<>(metadataPeers);
        List<Future<MetadataFromPeer>> futures = new ArrayList<>();
        try {
            for (InetSocketAddress address : candidates) {
                futures.add(completed.submit(() -> {
                    try (Peer peer = new Peer(address, request.hash)) {
                        return new MetadataFromPeer(address, TorrentMeta.fromMagnet(request, peer.metadata(until)));
                    }
                }));
            }
            int pending = futures.size();
            while (pending > 0) {
                check(until);
                long remaining = until - System.nanoTime();
                if (remaining <= 0) break;
                Future<MetadataFromPeer> result = completed.poll(remaining, TimeUnit.NANOSECONDS);
                if (result == null) break;
                pending--;
                try {
                    MetadataFromPeer supplied = result.get();
                    rememberPeers(request.hash, Collections.singletonList(supplied.address));
                    return supplied.meta;
                } catch (ExecutionException unavailable) {
                    // A peer without valid matching BEP 9 metadata cannot block its siblings.
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Torrent metadata lookup was interrupted.", interrupted);
        } finally {
            for (Future<MetadataFromPeer> future : futures) future.cancel(true);
            metadataPeers.shutdownNow();
        }
        return null;
    }

    List<InetSocketAddress> discover(TorrentMeta meta) throws IOException {
        List<InetSocketAddress> warm = cachedPeers(meta.hash);
        return warm.isEmpty() ? discoverFresh(meta) : warm;
    }

    List<InetSocketAddress> warmed(TorrentMeta meta) { return cachedPeers(meta.hash); }

    List<InetSocketAddress> discoverFresh(TorrentMeta meta) throws IOException {
        List<InetSocketAddress> peers = announce(meta.hash, meta.trackers, meta.peers, meta.length, deadline(22));
        if (!meta.privateSwarm && peers.isEmpty()) peers = dht(meta.hash, deadline(15));
        rememberPeers(meta.hash, peers);
        return peers;
    }

    /** Hash-only background discovery lets magnet sources warm peers before BEP 9 metadata is fetched. */
    List<InetSocketAddress> checkPeers(TorrentMeta.Magnet magnet) throws IOException {
        List<InetSocketAddress> discovered = announce(magnet.hash, magnet.trackers, magnet.peers, 1,
                deadline(6), PREFETCH_IO_MS);
        return checkResponsivePeers(magnet.hash, discovered);
    }

    /** A fetched descriptor supplies the info hash, tracker list, and private-swarm policy. */
    List<InetSocketAddress> checkPeers(TorrentMeta meta) throws IOException {
        List<InetSocketAddress> discovered = announce(meta.hash, meta.trackers, meta.peers, meta.length,
                deadline(6), PREFETCH_IO_MS);
        if (!meta.privateSwarm && discovered.isEmpty()) discovered = dht(meta.hash, deadline(4));
        return checkResponsivePeers(meta.hash, discovered);
    }

    private List<InetSocketAddress> checkResponsivePeers(byte[] hash, List<InetSocketAddress> discovered) throws IOException {
        List<InetSocketAddress> candidates = firstPeers(cachedPeers(hash), MAX_WARM_PEERS);
        addUnique(candidates, discovered);
        int attempts = Math.min(MAX_PEER_CHECKS, candidates.size());
        if (attempts == 0) {
            replacePeers(hash, Collections.emptyList());
            return Collections.emptyList();
        }
        ExecutorService checks = Executors.newFixedThreadPool(attempts);
        CompletionService<InetSocketAddress> completed = new ExecutorCompletionService<>(checks);
        List<Future<InetSocketAddress>> futures = new ArrayList<>();
        List<InetSocketAddress> responsive = new ArrayList<>();
        long until = deadline(4);
        try {
            for (InetSocketAddress address : candidates.subList(0, attempts)) {
                futures.add(completed.submit(() -> {
                    checkStop();
                    try (Peer connected = new Peer(address, hash, PREFETCH_IO_MS)) { return address; }
                }));
            }
            int pending = futures.size();
            while (pending > 0 && responsive.size() < MAX_WARM_PEERS && !expired(until)) {
                checkStop();
                long remaining = until - System.nanoTime();
                if (remaining <= 0) break;
                Future<InetSocketAddress> result = completed.poll(remaining, TimeUnit.NANOSECONDS);
                if (result == null) break;
                pending--;
                try {
                    InetSocketAddress address = result.get();
                    if (address != null && !responsive.contains(address)) responsive.add(address);
                } catch (ExecutionException unavailable) { /* Try the other candidates. */ }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Torrent peer check was interrupted.", interrupted);
        } finally {
            for (Future<InetSocketAddress> future : futures) future.cancel(true);
            checks.shutdownNow();
        }
        replacePeers(hash, responsive);
        return responsive;
    }

    List<InetSocketAddress> fallback(TorrentMeta meta) throws IOException {
        return meta.privateSwarm ? Collections.emptyList() : dht(meta.hash, deadline(15));
    }

    Peer open(InetSocketAddress address, TorrentMeta meta) throws IOException {
        return new Peer(address, meta.hash);
    }

    private List<InetSocketAddress> announce(byte[] hash, List<String> trackers, List<String> manual, long left, long until) throws IOException {
        return announce(hash, trackers, manual, left, until, TRACKER_IO_MS);
    }

    private List<InetSocketAddress> announce(byte[] hash, List<String> trackers, List<String> manual, long left,
                                              long until, int timeoutMs) throws IOException {
        Set<InetSocketAddress> peers = new LinkedHashSet<>();
        for (String hint : manual) {
            if (expired(until) || peers.size() >= MAX_PEERS) break;
            try { peers.add(address(hint)); } catch (IOException | IllegalArgumentException ignored) { }
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>(trackers);
        List<String> links = new ArrayList<>();
        for (String link : unique) {
            if (links.size() >= TorrentMeta.MAX_TRACKERS) break;
            links.add(link);
        }
        if (links.isEmpty() || peers.size() >= MAX_PEERS || expired(until)) return new ArrayList<>(peers);
        checkStop();
        progress.accept("Contacting " + links.size() + " tracker(s) in parallel…");
        int workers = Math.min(MAX_PARALLEL_TRACKERS, links.size());
        ExecutorService trackersInFlight = Executors.newFixedThreadPool(workers);
        CompletionService<List<InetSocketAddress>> completed = new ExecutorCompletionService<>(trackersInFlight);
        List<Future<List<InetSocketAddress>>> futures = new ArrayList<>();
        try {
            for (String link : links) {
                futures.add(completed.submit(() -> announceTracker(hash, link, left, until, timeoutMs)));
            }
            int pending = futures.size();
            while (pending > 0 && peers.size() < MAX_PEERS && !expired(until)) {
                checkStop();
                long remaining = until - System.nanoTime();
                if (remaining <= 0) break;
                Future<List<InetSocketAddress>> result = completed.poll(remaining, TimeUnit.NANOSECONDS);
                if (result == null) break;
                pending--;
                try {
                    for (InetSocketAddress address : result.get()) {
                        if (peers.size() >= MAX_PEERS) break;
                        peers.add(address);
                    }
                } catch (ExecutionException unavailable) { /* A failed tracker does not block its siblings. */ }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IOException("Tracker lookup was interrupted.", interrupted);
        } finally {
            for (Future<List<InetSocketAddress>> future : futures) future.cancel(true);
            trackersInFlight.shutdownNow();
        }
        return new ArrayList<>(peers);
    }

    private List<InetSocketAddress> announceTracker(byte[] hash, String link, long left, long until,
                                                     int timeoutMs) throws IOException {
        Set<InetSocketAddress> peers = new LinkedHashSet<>();
        check(until);
        URI u = URI.create(link);
        if ("udp".equals(u.getScheme())) udpTracker(u, hash, left, peers, until, timeoutMs);
        else {
            Bencode.Node response = Bencode.parse(trackerBody(u, hash, left, until, timeoutMs));
            compact(TorrentMeta.bytes(response, "peers"), 4, peers);
            compact(TorrentMeta.bytes(response, "peers6"), 16, peers);
            Bencode.Node plain = response.get("peers");
            if (plain != null && plain.list != null) for (Bencode.Node p : plain.list) {
                if (peers.size() >= MAX_PEERS) break;
                long port = TorrentMeta.num(p, "port", 0);
                String ip = TorrentMeta.text(p, "ip");
                if (port > 0 && port <= 65535 && ip.matches("[0-9a-fA-F.:]{3,48}")) {
                    try { offer(peers, InetAddress.getByName(ip), (int) port); } catch (IOException ignored) { }
                }
            }
        }
        return new ArrayList<>(peers);
    }

    private byte[] trackerBody(URI u, byte[] hash, long left, long until, int timeoutMs) throws IOException {
        String suffix = "info_hash=" + escaped(hash) + "&peer_id=" + escaped(peerId) + "&port=" + PORT
                + "&uploaded=0&downloaded=0&left=" + Math.max(1, left) + "&compact=1&numwant=" + MAX_PEERS + "&event=started";
        URI endpoint = URI.create(u.toASCIIString() + (u.getRawQuery() == null ? "?" : "&") + suffix);
        if (u.getScheme().equals("https")) {
            HttpsURLConnection response = (HttpsURLConnection) endpoint.toURL().openConnection();
            response.setInstanceFollowRedirects(false);
            int timeout = boundedTimeout(until, timeoutMs);
            response.setConnectTimeout(timeout); response.setReadTimeout(timeout);
            response.setRequestProperty("Accept-Encoding", "identity");
            try {
                if (response.getResponseCode() != 200) throw new IOException("Tracker HTTP failure");
                return TorrentMeta.slurp(response.getInputStream(), TRACKER_LIMIT);
            } finally { response.disconnect(); }
        }
        // Cleartext is confined to explicitly selected BitTorrent trackers. Media URLs remain HTTPS-only.
        String path = endpoint.getRawPath().isEmpty() ? "/" : endpoint.getRawPath();
        int port = endpoint.getPort() < 0 ? 80 : endpoint.getPort();
        try (Socket socket = new Socket()) {
            int timeout = boundedTimeout(until, timeoutMs);
            socket.connect(checked(endpoint.getHost(), port), timeout); socket.setSoTimeout(timeout);
            String query = "GET " + path + "?" + endpoint.getRawQuery() + " HTTP/1.1\r\nHost: " + endpoint.getRawAuthority()
                    + "\r\nUser-Agent: BlackBox-Android/1.1\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(query.getBytes(StandardCharsets.US_ASCII));
            InputStream in = new BufferedInputStream(socket.getInputStream());
            String status = line(in, 256);
            if (!status.matches("HTTP/1\\.[01] 200(?: .*)?")) throw new IOException("Tracker HTTP failure");
            int headers = 0, length = -1;
            boolean chunked = false;
            for (String field; !(field = line(in, 4096)).isEmpty();) {
                if ((headers += field.length()) > 16384) throw new IOException("Tracker headers too large");
                String lower = field.toLowerCase(Locale.ROOT);
                if (lower.startsWith("content-length:")) length = Integer.parseInt(field.substring(15).trim());
                if (lower.startsWith("transfer-encoding:")) chunked = lower.substring(18).trim().equals("chunked");
            }
            if (length > TRACKER_LIMIT) throw new IOException("Tracker reply too large");
            DataInputStream data = new DataInputStream(in);
            if (chunked) {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                for (;;) {
                    int size = Integer.parseInt(line(in, 128).split(";", 2)[0].trim(), 16);
                    if (size == 0) return output.toByteArray();
                    if (size < 0 || size > TRACKER_LIMIT - output.size()) throw new IOException("Tracker reply too large");
                    byte[] chunk = new byte[size]; data.readFully(chunk); output.write(chunk);
                    if (!line(in, 4).isEmpty()) throw new IOException("Unexpected tracker chunk");
                }
            }
            if (length >= 0) { byte[] body = new byte[length]; data.readFully(body); return body; }
            return TorrentMeta.slurp(in, TRACKER_LIMIT);
        }
    }

    private static String line(InputStream in, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (out.size() < limit) {
            int ch = in.read();
            if (ch == -1) throw new EOFException();
            if (ch == '\r') {
                if (in.read() != '\n') throw new IOException("Invalid tracker response");
                return new String(out.toByteArray(), StandardCharsets.US_ASCII);
            }
            out.write(ch);
        }
        throw new IOException("Tracker header too long");
    }

    private void udpTracker(URI uri, byte[] hash, long left, Set<InetSocketAddress> peers, long until, int timeoutMs) throws IOException {
        try (DatagramSocket socket = new DatagramSocket()) {
            InetSocketAddress server = checked(uri.getHost(), uri.getPort());
            socket.connect(server); socket.setSoTimeout(boundedTimeout(until, timeoutMs));
            int tx = RANDOM.nextInt();
            byte[] hello = ByteBuffer.allocate(16).putLong(0x41727101980L).putInt(0).putInt(tx).array();
            socket.send(new DatagramPacket(hello, hello.length));
            byte[] bytes = new byte[2048];
            DatagramPacket reply = new DatagramPacket(bytes, bytes.length);
            socket.receive(reply);
            ByteBuffer body = ByteBuffer.wrap(bytes, 0, reply.getLength());
            if (body.remaining() < 16 || body.getInt() != 0 || body.getInt() != tx) return;
            long id = body.getLong(); tx = RANDOM.nextInt();
            byte[] announce = ByteBuffer.allocate(98).putLong(id).putInt(1).putInt(tx).put(hash).put(peerId)
                    .putLong(0).putLong(Math.max(1, left)).putLong(0).putInt(2).putInt(0).putInt(RANDOM.nextInt())
                    .putInt(MAX_PEERS).putShort((short) PORT).array();
            socket.send(new DatagramPacket(announce, announce.length));
            socket.setSoTimeout(boundedTimeout(until, timeoutMs));
            reply.setLength(bytes.length); socket.receive(reply);
            body = ByteBuffer.wrap(bytes, 0, reply.getLength());
            if (body.remaining() >= 20 && body.getInt() == 1 && body.getInt() == tx) {
                compact(Arrays.copyOfRange(bytes, 20, reply.getLength()), server.getAddress().getAddress().length, peers);
            }
        }
    }

    private static void compact(byte[] bytes, int width, Set<InetSocketAddress> peers) {
        if (bytes == null) return;
        for (int i = 0; i + width + 2 <= bytes.length && peers.size() < MAX_PEERS; i += width + 2) {
            int port = ((bytes[i + width] & 255) << 8) | (bytes[i + width + 1] & 255);
            try { offer(peers, InetAddress.getByAddress(Arrays.copyOfRange(bytes, i, i + width)), port); }
            catch (IOException ignored) { }
        }
    }

    private static void offer(Set<InetSocketAddress> peers, InetAddress ip, int port) {
        if (allowed(ip) && port > 0 && port <= 65535) peers.add(new InetSocketAddress(ip, port));
    }

    List<InetSocketAddress> dht(byte[] hash, long until) throws IOException {
        if (bootstrap.isEmpty()) return Collections.emptyList();
        Set<InetSocketAddress> peers = new LinkedHashSet<>(), visited = new HashSet<>();
        List<DhtNode> candidates = new ArrayList<>();
        boolean publicOnly = bootstrap.size() == 3 && bootstrap.get(0).startsWith("router.bittorrent.com:");
        for (String endpoint : bootstrap) {
            try { candidates.add(new DhtNode(address(endpoint), null)); }
            catch (IOException | IllegalArgumentException ignored) { }
        }
        try (DatagramSocket udp = new DatagramSocket()) {
            int passes = 0;
            while (!candidates.isEmpty() && !expired(until) && passes < 36 && peers.size() < 12) {
                checkStop();
                DhtNode node = candidates.remove(0);
                if (!visited.add(node.address)) continue;
                passes++;
                byte[] tx = random(4);
                Map<String,Object> args = new HashMap<>(), request = new HashMap<>();
                args.put("id", nodeId); args.put("info_hash", hash);
                request.put("a", args); request.put("q", "get_peers"); request.put("t", tx); request.put("y", "q");
                byte[] query = Bencode.encode(request);
                udp.connect(node.address);
                udp.setSoTimeout(900);
                try {
                    udp.send(new DatagramPacket(query, query.length));
                    byte[] response = new byte[4096];
                    DatagramPacket packet = new DatagramPacket(response, response.length);
                    udp.receive(packet);
                    Bencode.Node message = Bencode.parse(Arrays.copyOf(response, packet.getLength())), body = message.get("r");
                    if (body == null || !Arrays.equals(tx, TorrentMeta.bytes(message, "t"))) continue;
                    Bencode.Node values = body.get("values");
                    if (values != null && values.list != null) for (Bencode.Node value : values.list) {
                        if (value.bytes != null && (value.bytes.length == 6 || value.bytes.length == 18)) compact(value.bytes, value.bytes.length - 2, peers);
                    }
                    byte[] raw = TorrentMeta.bytes(body, "nodes");
                    if (raw == null) continue;
                    for (int off = 0; off + 26 <= raw.length && candidates.size() < 100; off += 26) {
                        InetAddress ip = InetAddress.getByAddress(Arrays.copyOfRange(raw, off + 20, off + 24));
                        int port = (raw[off + 24] & 255) * 256 + (raw[off + 25] & 255);
                        if (!allowed(ip) || (publicOnly && !publicAddress(ip)) || port == 0) continue;
                        InetSocketAddress address = new InetSocketAddress(ip, port);
                        if (!visited.contains(address)) candidates.add(new DhtNode(address, Arrays.copyOfRange(raw, off, off + 20)));
                    }
                    candidates.sort((a, b) -> xorCompare(a.id, b.id, hash));
                } catch (IOException invalidOrTimeout) { /* try another node */ }
                finally { udp.disconnect(); }
            }
        }
        if (publicOnly) peers.removeIf(p -> !publicAddress(p.getAddress()));
        return new ArrayList<>(peers);
    }

    private static int xorCompare(byte[] a, byte[] b, byte[] hash) {
        if (a == null || b == null) return a == b ? 0 : a == null ? -1 : 1;
        for (int i = 0; i < 20; i++) {
            int compare = ((a[i] ^ hash[i]) & 255) - ((b[i] ^ hash[i]) & 255);
            if (compare != 0) return compare;
        }
        return 0;
    }

    private static final class MetadataFromPeer {
        final InetSocketAddress address;
        final TorrentMeta meta;
        MetadataFromPeer(InetSocketAddress address, TorrentMeta meta) { this.address = address; this.meta = meta; }
    }

    private static final class DhtNode {
        final InetSocketAddress address;
        final byte[] id;
        DhtNode(InetSocketAddress address, byte[] id) { this.address = address; this.id = id; }
    }

    final class Peer implements Closeable {
        private final Socket socket = new Socket();
        private final DataInputStream in;
        private final DataOutputStream out;
        private final boolean extended;
        private boolean choked = true, interested, advertised;
        private final BitSet pieces = new BitSet();

        Peer(InetSocketAddress address, byte[] hash) throws IOException { this(address, hash, IO_MS); }

        Peer(InetSocketAddress address, byte[] hash, int timeoutMs) throws IOException {
            checkStop();
            try {
                int timeout = Math.max(1, Math.min(IO_MS, timeoutMs));
                socket.connect(address, timeout); socket.setSoTimeout(timeout); socket.setTcpNoDelay(true);
                in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
                out = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
                byte[] flags = new byte[8]; flags[5] = 0x10;
                out.writeByte(PROTOCOL.length); out.write(PROTOCOL); out.write(flags); out.write(hash); out.write(peerId); out.flush();
                if (in.readUnsignedByte() != PROTOCOL.length) throw new IOException("Invalid peer handshake");
                byte[] protocol = new byte[PROTOCOL.length]; in.readFully(protocol);
                if (!Arrays.equals(protocol, PROTOCOL)) throw new IOException("Invalid peer protocol");
                in.readFully(flags); extended = (flags[5] & 0x10) != 0;
                byte[] check = new byte[20]; in.readFully(check);
                if (!MessageDigest.isEqual(hash, check)) throw new IOException("The peer has a different torrent");
                in.readFully(check);
            } catch (IOException failed) { close(); throw failed; }
        }

        byte[] metadata(long until) throws IOException {
            if (!extended) throw new IOException("Peer does not support magnet metadata");
            Map<String,Object> hello = Collections.singletonMap("m", Collections.singletonMap("ut_metadata", LOCAL_METADATA_ID));
            extension(0, Bencode.encode(hello)); out.flush();
            int remoteId = 0, length = 0;
            while (remoteId == 0) {
                byte[] msg = next(until);
                if (msg.length < 3 || msg[0] != 20 || msg[1] != 0) continue;
                Bencode.Node body = Bencode.prefix(msg, 2);
                Bencode.Node extensions = body.get("m");
                long id = extensions == null ? 0 : TorrentMeta.num(extensions, "ut_metadata", 0);
                long n = TorrentMeta.num(body, "metadata_size", 0);
                if (id <= 0 || id > 255 || n <= 0 || n > TorrentMeta.MAX_META) throw new IOException("Peer does not have supported metadata");
                remoteId = (int) id; length = (int) n;
            }
            byte[] info = new byte[length];
            for (int offset = 0; offset < length; offset += BLOCK) {
                int piece = offset / BLOCK, expected = Math.min(BLOCK, length - offset);
                Map<String,Object> request = new HashMap<>(); request.put("msg_type", 0); request.put("piece", piece);
                extension(remoteId, Bencode.encode(request)); out.flush();
                for (;;) {
                    byte[] reply = next(until);
                    // Requests use the peer's advertised ID; responses use our advertised ID.
                    if (reply.length < 3 || reply[0] != 20 || (reply[1] & 255) != LOCAL_METADATA_ID) continue;
                    Bencode.Node payload = Bencode.prefix(reply, 2);
                    if (TorrentMeta.num(payload, "piece", -1) != piece) continue;
                    if (TorrentMeta.num(payload, "msg_type", 0) != 1 || reply.length - payload.end != expected) {
                        throw new IOException("Peer rejected or truncated metadata");
                    }
                    System.arraycopy(reply, payload.end, info, offset, expected);
                    break;
                }
            }
            return info;
        }

        byte[] piece(int index, TorrentMeta meta) throws IOException {
            long until = deadline(35);
            if (!interested) { out.writeInt(1); out.writeByte(2); out.flush(); interested = true; }
            while (choked) update(next(until));
            if (advertised && !pieces.get(index)) throw new IOException("Seeder does not have the selected piece");
            int size = (int) Math.min(meta.pieceLength, meta.length - (long) index * meta.pieceLength);
            byte[] data = new byte[size];
            int blocks = (size + BLOCK - 1) / BLOCK, sent = 0, received = 0;
            BitSet got = new BitSet(blocks);
            while (received < blocks) {
                if (choked) throw new IOException("Peer stopped sending pieces");
                while (sent < blocks && sent - received < MAX_IN_FLIGHT_BLOCKS) {
                    int start = sent++ * BLOCK;
                    out.writeInt(13); out.writeByte(6); out.writeInt(index); out.writeInt(start); out.writeInt(Math.min(BLOCK, size - start));
                }
                out.flush();
                byte[] msg = next(until);
                if (msg[0] != 7) { update(msg); continue; }
                if (msg.length < 9) throw new IOException("Invalid block");
                ByteBuffer buf = ByteBuffer.wrap(msg, 1, msg.length - 1);
                int number = buf.getInt(), start = buf.getInt(), block = start / BLOCK;
                if (number != index || start < 0 || start >= size || start % BLOCK != 0 || block >= sent
                        || msg.length - 9 != Math.min(BLOCK, size - start)) throw new IOException("Unexpected torrent block");
                if (!got.get(block)) { got.set(block); received++; System.arraycopy(msg, 9, data, start, msg.length - 9); }
            }
            // Experimental no-verification playback: return blocks without comparing the piece SHA-1.
            return data;
        }

        private void update(byte[] message) {
            int kind = message[0] & 255;
            if (kind == 0) choked = true;
            if (kind == 1) choked = false;
            if (kind == 4 && message.length == 5) {
                int p = ByteBuffer.wrap(message, 1, 4).getInt();
                if (p >= 0 && p < TorrentMeta.MAX_META / 20) pieces.set(p);
            }
            if (kind == 5) {
                advertised = true;
                for (int i = 1; i < message.length && i <= 16384; i++) {
                    for (int b = 0; b < 8; b++) if ((message[i] & (128 >>> b)) != 0) pieces.set((i - 1) * 8 + b);
                }
            }
        }

        private byte[] next(long until) throws IOException {
            for (;;) {
                check(until);
                int size = in.readInt();
                if (size == 0) continue;
                if (size < 0 || size > 128 * 1024) throw new IOException("Invalid peer frame");
                byte[] msg = new byte[size]; in.readFully(msg); return msg;
            }
        }

        private void extension(int id, byte[] payload) throws IOException {
            out.writeInt(payload.length + 2); out.writeByte(20); out.writeByte(id); out.write(payload);
        }
        @Override public void close() { try { socket.close(); } catch (IOException ignored) { } }
    }

    private static byte[] random(int count) { byte[] data = new byte[count]; RANDOM.nextBytes(data); return data; }
    private static String escaped(byte[] value) {
        String hex = TorrentMeta.hex(value); StringBuilder result = new StringBuilder(value.length * 3);
        for (int i = 0; i < hex.length(); i += 2) result.append('%').append(hex, i, i + 2);
        return result.toString();
    }
    private static InetSocketAddress address(String hostPort) throws IOException {
        URI u = URI.create("tcp://" + hostPort);
        return checked(u.getHost(), u.getPort());
    }
    private static InetSocketAddress checked(String host, int port) throws IOException {
        if (host == null || port <= 0 || port > 65535) throw new IOException("Invalid address");
        for (InetAddress a : InetAddress.getAllByName(host)) if (allowed(a)) return new InetSocketAddress(a, port);
        throw new IOException("Invalid peer address");
    }
    private static boolean allowed(InetAddress ip) { return !ip.isAnyLocalAddress() && !ip.isMulticastAddress(); }
    private static boolean publicAddress(InetAddress a) {
        return allowed(a) && !a.isLinkLocalAddress() && !a.isSiteLocalAddress() && !a.isLoopbackAddress();
    }
    private void checkStop() throws IOException {
        if (stop.stopped() || Thread.currentThread().isInterrupted()) throw new IOException("Torrent operation was cancelled.");
    }
    private void check(long until) throws IOException { checkStop(); if (expired(until)) throw new SocketTimeoutException("The torrent peers didn't respond in time."); }
    private int boundedTimeout(long until, int cap) throws IOException {
        check(until);
        long remaining = (until - System.nanoTime()) / 1000000L;
        return (int) Math.max(1, Math.min(cap, remaining));
    }
    private static long deadline(int seconds) { return System.nanoTime() + seconds * 1000000000L; }
    private static boolean expired(long until) { return System.nanoTime() - until >= 0; }
}
