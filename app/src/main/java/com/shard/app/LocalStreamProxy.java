package com.shard.app;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Локальный loopback-прокси на 127.0.0.1 для системного MediaPlayer.
 * Читает удалённый аудиопоток YouTube чанками по 512 КБ с автоповторами,
 * обновлением протухшей ссылки и полной поддержкой HTTP Range.
 */
public final class LocalStreamProxy {
    private static final int CHUNK_SIZE = 512 * 1024;
    private static final Pattern PAT_RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");
    private static final Pattern PAT_CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+)");

    private static final LocalStreamProxy INSTANCE = new LocalStreamProxy();

    public static LocalStreamProxy getInstance() {
        return INSTANCE;
    }

    private static final class Entry {
        volatile String url;
        final String mime;
        final String remoteId;
        final boolean isOpus;
        volatile long totalLen = -1L;
        volatile boolean refreshed = false;

        Entry(String url, String mime, String remoteId, boolean isOpus) {
            this.url = url;
            this.mime = mime;
            this.remoteId = remoteId != null ? remoteId : "";
            this.isOpus = isOpus;
        }
    }

    private ServerSocket serverSocket;
    private int port = -1;
    private volatile boolean started = false;
    private final ExecutorService acceptExec = Executors.newSingleThreadExecutor();
    private final ExecutorService clientExec = Executors.newCachedThreadPool();
    private final Map<String, Entry> entries = Collections.synchronizedMap(
            new LinkedHashMap<String, Entry>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, LocalStreamProxy.Entry> eldest) {
                    return size() > 24;
                }
            }
    );

    private LocalStreamProxy() {
    }

    public synchronized String registerStream(String remoteUrl, boolean isOpus, String remoteId) throws IOException {
        ensureStarted();
        String token = UUID.randomUUID().toString().replace("-", "");
        String mime = isOpus ? "audio/webm" : "audio/mp4";
        entries.put(token, new Entry(remoteUrl, mime, remoteId, isOpus));
        return "http://127.0.0.1:" + port + "/s/" + token;
    }

    private void ensureStarted() throws IOException {
        if (started && serverSocket != null && !serverSocket.isClosed()) return;
        serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        started = true;
        acceptExec.execute(() -> {
            while (started && serverSocket != null && !serverSocket.isClosed()) {
                try {
                    Socket sock = serverSocket.accept();
                    sock.setTcpNoDelay(true);
                    clientExec.execute(() -> handleClient(sock));
                } catch (IOException e) {
                    if (!started) break;
                }
            }
        });
    }

    private boolean tryRefreshEntryUrl(Entry entry) {
        if (entry == null || entry.remoteId.isEmpty() || entry.refreshed) return false;
        synchronized (entry) {
            if (entry.refreshed) return true;
            try {
                ShardYtEngine.getInstance().resetConnections();
                ShardYtEngine.getInstance().evictStreamCache(entry.remoteId);
                ShardYtEngine.ResolvedStreamInfo fresh =
                        ShardYtEngine.getInstance().resolveAudioInfo(entry.remoteId, true);
                if (fresh != null && fresh.candidates != null) {
                    for (ShardYtEngine.StreamCandidate c : fresh.candidates) {
                        if (c.isOpus == entry.isOpus) {
                            entry.url = c.url;
                            entry.refreshed = true;
                            return true;
                        }
                    }
                    if (!fresh.candidates.isEmpty()) {
                        entry.url = fresh.candidates.get(0).url;
                        entry.refreshed = true;
                        return true;
                    }
                }
            } catch (Throwable ignored) {
            }
            return false;
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(45000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String reqLine = reader.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;

            String[] parts = reqLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String path = parts[1];

            String rangeHeader = null;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase(Locale.ROOT).startsWith("range:")) {
                    rangeHeader = line.substring(6).trim();
                }
            }

            OutputStream out = s.getOutputStream();
            if (!path.startsWith("/s/")) {
                writeSimpleStatus(out, "404 Not Found");
                return;
            }
            String token = path.substring(3);
            int qIdx = token.indexOf('?');
            if (qIdx >= 0) token = token.substring(0, qIdx);

            Entry entry = entries.get(token);
            if (entry == null) {
                writeSimpleStatus(out, "404 Not Found");
                return;
            }

            OkHttpClient client = ShardYtEngine.getInstance().getHttpClient();

            if (entry.totalLen <= 0) {
                long probed = probeLength(client, entry);
                if (probed > 0) entry.totalLen = probed;
            }

            long total = entry.totalLen;
            long reqStart = 0;
            long reqEnd = total > 0 ? (total - 1) : -1;
            boolean isRange = false;

            if (rangeHeader != null) {
                Matcher m = PAT_RANGE.matcher(rangeHeader);
                if (m.find()) {
                    isRange = true;
                    reqStart = Long.parseLong(m.group(1));
                    String endStr = m.group(2);
                    if (endStr != null && !endStr.isEmpty()) {
                        reqEnd = Long.parseLong(endStr);
                    }
                    if (total > 0 && (reqEnd < 0 || reqEnd >= total)) {
                        reqEnd = total - 1;
                    }
                }
            }

            if (total > 0 && reqStart >= total) {
                writeSimpleStatus(out, "416 Range Not Satisfiable");
                return;
            }

            long contentLen = (total > 0 && reqEnd >= reqStart) ? (reqEnd - reqStart + 1) : -1;

            StringBuilder hdr = new StringBuilder();
            if (isRange && total > 0) {
                hdr.append("HTTP/1.1 206 Partial Content\r\n");
                hdr.append("Content-Range: bytes ").append(reqStart).append("-").append(reqEnd).append("/").append(total).append("\r\n");
            } else {
                hdr.append("HTTP/1.1 200 OK\r\n");
            }
            hdr.append("Content-Type: ").append(entry.mime).append("\r\n");
            hdr.append("Accept-Ranges: bytes\r\n");
            if (contentLen > 0) {
                hdr.append("Content-Length: ").append(contentLen).append("\r\n");
            }
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            if ("HEAD".equals(method)) return;

            long pos = reqStart;
            long endTarget = (total > 0 && reqEnd >= reqStart) ? reqEnd : Long.MAX_VALUE;
            byte[] buf = new byte[16384];

            while (pos <= endTarget) {
                long chunkEnd = Math.min(pos + CHUNK_SIZE - 1, endTarget);
                boolean ok = false;
                for (int attempt = 0; attempt < 4 && !ok; attempt++) {
                    if (attempt > 0) {
                        try {
                            Thread.sleep(attempt * 300L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                    }
                    Request req = new Request.Builder()
                            .url(entry.url)
                            .header("User-Agent", ShardYtEngine.USER_AGENT)
                            .header("Accept", "*/*")
                            .header("Accept-Encoding", "identity")
                            .header("Range", "bytes=" + pos + "-" + chunkEnd)
                            .build();
                    try (Response resp = client.newCall(req).execute()) {
                        int code = resp.code();
                        if (code == 416) {
                            return;
                        }
                        if (code == 403 || code == 410) {
                            if (tryRefreshEntryUrl(entry)) {
                                continue;
                            }
                            return;
                        }
                        if ((code != 200 && code != 206) || resp.body() == null) {
                            continue;
                        }
                        if (entry.totalLen <= 0) {
                            long discovered = parseTotalFromResponse(resp);
                            if (discovered > 0) {
                                entry.totalLen = discovered;
                                if (endTarget == Long.MAX_VALUE) endTarget = discovered - 1;
                            }
                        }
                        try (InputStream is = resp.body().byteStream()) {
                            int n;
                            long readInChunk = 0;
                            while ((n = is.read(buf)) != -1) {
                                out.write(buf, 0, n);
                                pos += n;
                                readInChunk += n;
                            }
                            out.flush();
                            if (readInChunk > 0) ok = true;
                            if (code == 200 && (entry.totalLen <= 0 || pos > endTarget)) return;
                        }
                    } catch (IOException ioe) {
                        if (s.isClosed() || s.isOutputShutdown()) return;
                        if (attempt >= 2) {
                            ShardYtEngine.getInstance().resetConnections();
                        }
                        if (attempt == 3) return;
                    }
                }
                if (!ok) return;
            }
        } catch (Throwable ignored) {
        }
    }

    private long probeLength(OkHttpClient client, Entry entry) {
        for (int attempt = 0; attempt < 2; attempt++) {
            Request req = new Request.Builder()
                    .url(entry.url)
                    .header("User-Agent", ShardYtEngine.USER_AGENT)
                    .header("Accept", "*/*")
                    .header("Accept-Encoding", "identity")
                    .header("Range", "bytes=0-1")
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                int code = resp.code();
                if ((code == 403 || code == 410) && tryRefreshEntryUrl(entry)) {
                    continue;
                }
                long len = parseTotalFromResponse(resp);
                if (len > 0) return len;
            } catch (Throwable ignored) {
            }
        }
        return -1L;
    }

    private long parseTotalFromResponse(Response resp) {
        String cr = resp.header("Content-Range");
        if (cr != null) {
            Matcher m = PAT_CONTENT_RANGE.matcher(cr);
            if (m.find()) {
                try { return Long.parseLong(m.group(3)); } catch (Exception ignored) {}
            }
        }
        if (resp.code() == 200 && resp.body() != null) {
            long cl = resp.body().contentLength();
            if (cl > 0) return cl;
        }
        return -1L;
    }

    private void writeSimpleStatus(OutputStream out, String status) throws IOException {
        String resp = "HTTP/1.1 " + status + "\r\nConnection: close\r\n\r\n";
        out.write(resp.getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }
}

