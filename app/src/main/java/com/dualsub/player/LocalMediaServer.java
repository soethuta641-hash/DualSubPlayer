package com.dualsub.player;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Size;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight loopback-only HTTP server (127.0.0.1:<ephemeral>) secured with a
 * per-session random token. Provides HTTP Range (206 Partial Content) streaming
 * directly from MediaStore content:// URIs so HTML5 <video> handles large videos
 * and instant seeking cleanly, plus cached JPEG thumbnails and SAF subtitle text.
 */
public class LocalMediaServer {

    private static final String CORS_ORIGIN = "https://appassets.androidplatform.net";
    private final Context context;
    private final String token;
    private ServerSocket serverSocket;
    private ExecutorService executor;
    private volatile boolean running = false;
    private int port = -1;
    private final File thumbCacheDir;

    public LocalMediaServer(Context context) {
        this.context = context.getApplicationContext();
        this.token = UUID.randomUUID().toString().replace("-", "");
        this.thumbCacheDir = new File(this.context.getCacheDir(), "video_thumbs");
        if (!this.thumbCacheDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            this.thumbCacheDir.mkdirs();
        }
    }

    public synchronized void start() throws IOException {
        if (running) return;
        serverSocket = new ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"));
        port = serverSocket.getLocalPort();
        running = true;
        executor = Executors.newCachedThreadPool();
        Thread acceptThread = new Thread(this::acceptLoop, "DualSubMediaServer");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public String getBaseUrl() {
        return "http://127.0.0.1:" + port + "/" + token;
    }

    public synchronized void stop() {
        running = false;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                client.setSoTimeout(30000);
                ExecutorService pool = executor;
                if (pool != null && !pool.isShutdown()) {
                    pool.execute(() -> handleClient(client));
                } else {
                    client.close();
                }
            } catch (IOException e) {
                if (!running) break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket;
             InputStream rawIn = s.getInputStream();
             OutputStream out = s.getOutputStream()) {

            BufferedReader reader = new BufferedReader(new InputStreamReader(rawIn, StandardCharsets.US_ASCII));
            String requestLine = reader.readLine();
            if (requestLine == null || requestLine.isEmpty()) return;

            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0].toUpperCase(Locale.ROOT);
            String target = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.ROOT),
                            line.substring(idx + 1).trim());
                }
            }

            if ("OPTIONS".equals(method)) {
                sendSimple(out, 204, "No Content", "text/plain", new byte[0], true);
                return;
            }

            String prefix = "/" + token + "/";
            if (!target.startsWith(prefix)) {
                sendSimple(out, 403, "Forbidden", "text/plain", "Forbidden".getBytes(StandardCharsets.UTF_8), false);
                return;
            }

            String pathAndQuery = target.substring(prefix.length());
            String path = pathAndQuery;
            String query = "";
            int qIdx = pathAndQuery.indexOf('?');
            if (qIdx >= 0) {
                path = pathAndQuery.substring(0, qIdx);
                query = pathAndQuery.substring(qIdx + 1);
            }

            if (path.startsWith("video/")) {
                long id = Long.parseLong(path.substring("video/".length()));
                int audioTrack = 0;
                String atStr = getQueryParam(query, "audioTrack");
                if (atStr != null) {
                    try {
                        audioTrack = Integer.parseInt(atStr);
                    } catch (NumberFormatException ignored) {
                    }
                }
                serveVideo(out, method, id, audioTrack, headers.get("range"));
            } else if (path.startsWith("thumb/")) {
                long id = Long.parseLong(path.substring("thumb/".length()));
                serveThumbnail(out, id);
            } else if (path.equals("sub")) {
                String uriStr = getQueryParam(query, "uri");
                if (uriStr == null || uriStr.isEmpty()) {
                    sendSimple(out, 400, "Bad Request", "text/plain", "Missing uri".getBytes(StandardCharsets.UTF_8), false);
                    return;
                }
                serveSubtitle(out, Uri.parse(uriStr));
            } else {
                sendSimple(out, 404, "Not Found", "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8), false);
            }
        } catch (Exception ignored) {
            // Client aborted range request during seek or thumbnail scroll
        }
    }

    private final Map<String, MkvTrackHelper.TracksPatch> patchCache =
            Collections.synchronizedMap(new HashMap<>());

    private void serveVideo(OutputStream out, String method, long mediaId, int audioTrack, String rangeHeader) throws IOException {
        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        ContentResolver resolver = context.getContentResolver();

        MkvTrackHelper.TracksPatch patch = null;
        if (audioTrack > 0) {
            String key = mediaId + ":" + audioTrack;
            synchronized (patchCache) {
                if (patchCache.containsKey(key)) {
                    patch = patchCache.get(key);
                } else {
                    patch = MkvTrackHelper.buildAudioTrackPatch(context, mediaId, audioTrack);
                    patchCache.put(key, patch);
                }
            }
        }

        String mime = "video/mp4";
        long reportedSize = -1;
        try (Cursor c = resolver.query(uri,
                new String[]{MediaStore.Video.Media.MIME_TYPE, MediaStore.Video.Media.SIZE},
                null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String m = c.getString(0);
                if (m != null && !m.isEmpty()) mime = m;
                reportedSize = c.getLong(1);
            }
        } catch (Exception ignored) {
        }

        AssetFileDescriptor afd = null;
        try {
            afd = resolver.openAssetFileDescriptor(uri, "r");
            if (afd == null) {
                sendSimple(out, 404, "Not Found", "text/plain", new byte[0], false);
                return;
            }
            long totalLength = afd.getLength();
            if (totalLength < 0) totalLength = reportedSize;

            long start = 0;
            long end = totalLength > 0 ? totalLength - 1 : -1;
            boolean partial = false;

            if (rangeHeader != null && rangeHeader.startsWith("bytes=") && totalLength > 0) {
                String spec = rangeHeader.substring("bytes=".length()).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma).trim();
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String sPart = spec.substring(0, dash).trim();
                    String ePart = spec.substring(dash + 1).trim();
                    if (!sPart.isEmpty()) {
                        start = Long.parseLong(sPart);
                        end = !ePart.isEmpty() ? Long.parseLong(ePart) : totalLength - 1;
                    } else if (!ePart.isEmpty()) {
                        long suffix = Long.parseLong(ePart);
                        start = Math.max(0, totalLength - suffix);
                        end = totalLength - 1;
                    }
                    if (end >= totalLength) end = totalLength - 1;
                    if (start > end || start < 0) {
                        String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\n"
                                + "Content-Range: bytes */" + totalLength + "\r\n"
                                + corsHeaders()
                                + "Connection: close\r\n\r\n";
                        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
                        out.flush();
                        return;
                    }
                    partial = true;
                }
            }

            long contentLen = (end >= start && totalLength > 0) ? (end - start + 1) : totalLength;
            StringBuilder sb = new StringBuilder();
            sb.append(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
            sb.append("Content-Type: ").append(mime).append("\r\n");
            sb.append("Accept-Ranges: bytes\r\n");
            if (contentLen >= 0) sb.append("Content-Length: ").append(contentLen).append("\r\n");
            if (partial) {
                sb.append("Content-Range: bytes ").append(start).append("-").append(end).append("/").append(totalLength).append("\r\n");
            }
            sb.append(corsHeaders());
            sb.append("Connection: close\r\n\r\n");
            out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
            out.flush();

            if ("HEAD".equals(method)) return;

            long baseOffset = afd.getStartOffset();
            try (FileInputStream fis = new FileInputStream(afd.getFileDescriptor())) {
                FileChannel ch = fis.getChannel();
                if (ch != null) {
                    ch.position(baseOffset + start);
                } else {
                    skipFully(fis, baseOffset + start);
                }
                byte[] buf = new byte[64 * 1024];
                long pos = start;
                long remaining = contentLen >= 0 ? contentLen : Long.MAX_VALUE;
                while (remaining > 0) {
                    int toRead = (int) Math.min(buf.length, remaining);
                    int read = fis.read(buf, 0, toRead);
                    if (read == -1) break;
                    if (patch != null) {
                        long pStart = patch.contentOffset;
                        long pEnd = pStart + patch.patchedContent.length;
                        long oStart = Math.max(pos, pStart);
                        long oEnd = Math.min(pos + read, pEnd);
                        if (oStart < oEnd) {
                            System.arraycopy(
                                    patch.patchedContent,
                                    (int) (oStart - pStart),
                                    buf,
                                    (int) (oStart - pos),
                                    (int) (oEnd - oStart)
                            );
                        }
                    }
                    out.write(buf, 0, read);
                    pos += read;
                    if (contentLen >= 0) remaining -= read;
                }
                out.flush();
            }
        } finally {
            if (afd != null) {
                try {
                    afd.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private void serveThumbnail(OutputStream out, long mediaId) throws IOException {
        File cacheFile = new File(thumbCacheDir, mediaId + ".jpg");
        if (cacheFile.exists() && cacheFile.length() > 0) {
            byte[] data = readFileBytes(cacheFile);
            sendSimple(out, 200, "OK", "image/jpeg", data, false);
            return;
        }

        Uri uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId);
        Bitmap bmp = null;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                bmp = context.getContentResolver().loadThumbnail(uri, new Size(320, 180), null);
            } else {
                //noinspection deprecation
                bmp = MediaStore.Video.Thumbnails.getThumbnail(
                        context.getContentResolver(),
                        mediaId,
                        MediaStore.Video.Thumbnails.MINI_KIND,
                        null
                );
            }
        } catch (Exception ignored) {
        }

        if (bmp == null) {
            sendSimple(out, 404, "Not Found", "text/plain", new byte[0], false);
            return;
        }

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 76, baos);
        bmp.recycle();
        byte[] bytes = baos.toByteArray();
        try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
            fos.write(bytes);
        } catch (IOException ignored) {
        }
        sendSimple(out, 200, "OK", "image/jpeg", bytes, false);
    }

    private void serveSubtitle(OutputStream out, Uri subUri) throws IOException {
        try (InputStream is = context.getContentResolver().openInputStream(subUri)) {
            if (is == null) {
                sendSimple(out, 404, "Not Found", "text/plain", new byte[0], false);
                return;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int r;
            int total = 0;
            // Cap subtitle file size at 5 MB
            while ((r = is.read(buf)) != -1 && total < 5 * 1024 * 1024) {
                baos.write(buf, 0, r);
                total += r;
            }
            sendSimple(out, 200, "OK", "text/plain; charset=utf-8", baos.toByteArray(), false);
        } catch (Exception e) {
            sendSimple(out, 404, "Not Found", "text/plain", new byte[0], false);
        }
    }

    private static void skipFully(InputStream in, long n) throws IOException {
        long rem = n;
        while (rem > 0) {
            long skipped = in.skip(rem);
            if (skipped <= 0) {
                if (in.read() == -1) break;
                rem--;
            } else {
                rem -= skipped;
            }
        }
    }

    private static byte[] readFileBytes(File f) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream((int) f.length());
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = fis.read(buf)) != -1) baos.write(buf, 0, r);
        }
        return baos.toByteArray();
    }

    private static String getQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static String corsHeaders() {
        return "Access-Control-Allow-Origin: " + CORS_ORIGIN + "\r\n"
                + "Access-Control-Allow-Methods: GET, HEAD, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Range\r\n"
                + "Access-Control-Expose-Headers: Content-Range, Content-Length, Accept-Ranges\r\n"
                + "Cache-Control: no-store\r\n";
    }

    private static void sendSimple(OutputStream out, int code, String reason, String contentType, byte[] body, boolean isOptions) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        if (!isOptions) sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append(corsHeaders());
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (!isOptions && body.length > 0) out.write(body);
        out.flush();
    }
}
