package com.blackboxstream.mobile;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** Short-lived, loopback-only HTTP byte-range bridge from LibVLC to a live torrent reader. */
final class TorrentStreamServer implements Closeable {
    interface Source { MediaBytes open() throws IOException; }

    private static final int MAX_HEADERS = 16 * 1024;
    private final Source source;
    private final long size;
    private final String route, mime;
    private final ServerSocket listener;
    private final ExecutorService handlers = Executors.newFixedThreadPool(4);
    private final Set<Socket> clients = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());
    private final AtomicInteger acceptedCount = new AtomicInteger();
    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicInteger getCount = new AtomicInteger();
    private final AtomicInteger headCount = new AtomicInteger();
    private final AtomicInteger sourceOpenCount = new AtomicInteger();
    private final AtomicLong bytesServed = new AtomicLong();
    private volatile String lastMethod = "none", lastRange = "", lastStage = "idle", lastError = "";
    private volatile boolean closed;
    private final Thread acceptor;

    static TorrentStreamServer start(Source source, long size, String filename) throws IOException {
        if (source == null || size <= 0) throw new IOException("The selected media stream is empty.");
        return new TorrentStreamServer(source, size, filename);
    }

    private TorrentStreamServer(Source source, long size, String filename) throws IOException {
        this.source = source;
        this.size = size;
        String token = token();
        String suffix = suffix(filename);
        route = "/" + token + "/stream" + suffix;
        mime = mime(suffix);
        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8);
        acceptor = new Thread(this::accept, "bbx-vlc-loopback");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    String url() {
        return "http://127.0.0.1:" + listener.getLocalPort() + route;
    }

    String diagnostics() {
        return "closed=" + closed + ",accepts=" + acceptedCount.get() + ",requests=" + requestCount.get()
                + ",get=" + getCount.get() + ",head=" + headCount.get() + ",sourceOpens=" + sourceOpenCount.get()
                + ",sent=" + bytesServed.get() + ",last=" + lastMethod + "/" + lastStage
                + (lastRange.isEmpty() ? "" : ",range=" + lastRange)
                + (lastError.isEmpty() ? "" : ",error=" + lastError);
    }

    private static String brief(Throwable error) {
        String text = error.getMessage();
        if (text == null || text.trim().isEmpty()) text = error.getClass().getSimpleName();
        text = text.replace('\n', ' ').replace('\r', ' ');
        return text.length() > 120 ? text.substring(0, 120) : text;
    }

    private void accept() {
        while (!closed) {
            Socket client = null;
            try {
                client = listener.accept();
                client.setSoTimeout(15000);
                clients.add(client);
                acceptedCount.incrementAndGet();
                lastStage = "accepted";
                final Socket accepted = client;
                handlers.execute(() -> handle(accepted));
            } catch (IOException | RuntimeException failed) {
                if (client != null) closeClient(client);
                if (!closed) close();
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket connection = socket;
             BufferedInputStream input = new BufferedInputStream(connection.getInputStream());
             BufferedOutputStream output = new BufferedOutputStream(connection.getOutputStream())) {
            String first = line(input);
            if (first == null) return;
            requestCount.incrementAndGet();
            String[] request = first.split(" ", 3);
            lastMethod = request.length == 0 ? "?" : request[0];
            if ("GET".equals(lastMethod)) getCount.incrementAndGet();
            else if ("HEAD".equals(lastMethod)) headCount.incrementAndGet();
            lastStage = "request";
            if (request.length != 3 || !(request[2].equals("HTTP/1.0") || request[2].equals("HTTP/1.1"))) {
                lastStage = "bad-request";
                reply(output, 400, "Bad Request", "text/plain", 0, null, null);
                return;
            }
            Map<String, String> headers = new java.util.HashMap<>();
            int headerBytes = first.length();
            for (String next; (next = line(input)) != null && !next.isEmpty(); ) {
                headerBytes += next.length() + 2;
                if (headerBytes > MAX_HEADERS) {
                    reply(output, 431, "Request Header Fields Too Large", "text/plain", 0, null, null);
                    return;
                }
                int colon = next.indexOf(':');
                if (colon <= 0) {
                    reply(output, 400, "Bad Request", "text/plain", 0, null, null);
                    return;
                }
                String key = next.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                String value = next.substring(colon + 1).trim();
                if (headers.containsKey(key)) headers.put(key, "!");
                else headers.put(key, value);
            }
            String method = request[0];
            if (!method.equals("GET") && !method.equals("HEAD")) {
                lastStage = "reject-method";
                reply(output, 405, "Method Not Allowed", "text/plain", 0, null, null);
                return;
            }
            if (!request[1].equals(route)) {
                lastStage = "reject-route";
                reply(output, 404, "Not Found", "text/plain", 0, null, null);
                return;
            }
            String rangeHeader = headers.get("range");
            lastRange = rangeHeader == null ? "" : rangeHeader;
            if ("!".equals(rangeHeader)) rangeHeader = "bytes=invalid";
            MediaRange range = MediaRange.parse(rangeHeader, size);
            if (range == null) {
                lastStage = "reject-range";
                reply(output, 416, "Range Not Satisfiable", mime, 0, "bytes */" + size, null);
                return;
            }
            if (method.equals("HEAD")) {
                lastStage = "head-response";
                reply(output, range.partial ? 206 : 200, range.partial ? "Partial Content" : "OK",
                        mime, range.length, range.partial ? range.contentRange() : null, null);
                return;
            }

            MediaBytes bytes = null;
            boolean responseStarted = false;
            try {
                sourceOpenCount.incrementAndGet();
                lastStage = "source-open";
                bytes = source.open();
                if (bytes == null || bytes.size() != size) throw new IOException("The selected torrent stream is no longer available.");
                lastStage = "source-ready";
                reply(output, range.partial ? 206 : 200, range.partial ? "Partial Content" : "OK",
                        mime, range.length, range.partial ? range.contentRange() : null, null);
                responseStarted = true;
                lastStage = "streaming";
                InputStream body = range.open(bytes);
                bytes = null; // The bounded stream now owns this reader.
                try (InputStream stream = body) {
                    byte[] buffer = new byte[32 * 1024];
                    for (int count; (count = stream.read(buffer)) != -1; ) {
                        if (count > 0) {
                            output.write(buffer, 0, count);
                            bytesServed.addAndGet(count);
                        }
                    }
                    output.flush();
                    lastStage = "complete";
                }
            } catch (IOException | RuntimeException unavailable) {
                lastError = brief(unavailable);
                lastStage = responseStarted ? "stream-error" : "source-error";
                if (!responseStarted) {
                    try { reply(output, 503, "Service Unavailable", "text/plain", 0, null, "Retry-After: 1"); }
                    catch (IOException ignored) { }
                }
                // Once media headers are sent the only safe response is to close the truncated body.
            } finally {
                if (bytes != null) try { bytes.close(); } catch (IOException ignored) { }
            }
        } catch (IOException failed) {
            // VLC may close a range while seeking; retain the detail only for the smoke diagnostic.
            lastError = brief(failed);
            lastStage = "socket-error";
        } finally {
            clients.remove(socket);
        }
    }

    private void reply(OutputStream out, int status, String reason, String contentType, long length,
                       String contentRange, String extra) throws IOException {
        StringBuilder response = new StringBuilder(256)
                .append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
                .append("Content-Type: ").append(contentType).append("\r\n")
                .append("Content-Length: ").append(length).append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Cache-Control: no-store\r\n")
                .append("Connection: close\r\n");
        if (contentRange != null) response.append("Content-Range: ").append(contentRange).append("\r\n");
        if (extra != null) response.append(extra).append("\r\n");
        response.append("\r\n");
        out.write(response.toString().getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String line(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int value; (value = input.read()) != -1; ) {
            if (value == '\n') return bytes.toString("US-ASCII").replaceFirst("\\r$", "");
            if (value != '\r') bytes.write(value);
            if (bytes.size() > 8192) throw new IOException("HTTP header line is too large.");
        }
        return bytes.size() == 0 ? null : bytes.toString("US-ASCII");
    }

    private static String token() {
        byte[] random = new byte[16];
        new SecureRandom().nextBytes(random);
        StringBuilder text = new StringBuilder(32);
        for (byte b : random) text.append(String.format(Locale.ROOT, "%02x", b & 255));
        return text.toString();
    }

    private static String suffix(String filename) {
        if (filename == null) return ".media";
        int slash = Math.max(filename.lastIndexOf('/'), filename.lastIndexOf('\\'));
        int dot = filename.lastIndexOf('.');
        if (dot <= slash || filename.length() - dot < 2 || filename.length() - dot > 10) return ".media";
        String extension = filename.substring(dot + 1).toLowerCase(Locale.ROOT);
        return extension.matches("[a-z0-9]{1,9}") ? "." + extension : ".media";
    }

    private static String mime(String suffix) {
        switch (suffix) {
            case ".mkv": case ".mka": return "video/x-matroska";
            case ".webm": return "video/webm";
            case ".avi": return "video/x-msvideo";
            case ".mov": case ".mp4": case ".m4v": return "video/mp4";
            case ".mpg": case ".mpeg": case ".m2v": return "video/mpeg";
            case ".ts": case ".m2ts": return "video/mp2t";
            case ".3gp": return "video/3gpp";
            case ".wmv": return "video/x-ms-wmv";
            case ".ogv": return "video/ogg";
            case ".flv": return "video/x-flv";
            default: return "application/octet-stream";
        }
    }

    private void closeClient(Socket client) {
        clients.remove(client);
        try { client.close(); } catch (IOException ignored) { }
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        try { listener.close(); } catch (IOException ignored) { }
        for (Socket client : clients) closeClient(client);
        handlers.shutdownNow();
    }
}
