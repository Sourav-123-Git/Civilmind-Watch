package com.civilmind.watch;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Tiny HTTP server on 127.0.0.1: serves the page and streams videos with Range (seek) support. */
public class LocalServer extends Thread {
    public interface Assets { InputStream open(String name) throws IOException; }

    private final ServerSocket ss;
    private final String token;
    private final Assets assets;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean stopped;

    public LocalServer(int port, String token, Assets assets) throws IOException {
        this.token = token;
        this.assets = assets;
        ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 50);
        setDaemon(true);
    }

    public void shutdown() {
        stopped = true;
        try { ss.close(); } catch (IOException ignored) { }
        pool.shutdownNow();
    }

    @Override
    public void run() {
        while (!stopped) {
            try {
                final Socket s = ss.accept();
                pool.execute(() -> handle(s));
            } catch (IOException e) {
                if (stopped) return;
            } catch (RuntimeException e) {
                return;
            }
        }
    }

    private void handle(Socket sock) {
        try {
            sock.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 65536);
            String line = readLine(in);
            if (line == null) return;
            Map<String, String> h = new HashMap<>();
            String l;
            while ((l = readLine(in)) != null && !l.isEmpty()) {
                int c = l.indexOf(':');
                if (c > 0) h.put(l.substring(0, c).trim().toLowerCase(Locale.ROOT), l.substring(c + 1).trim());
            }
            String[] parts = line.split(" ");
            if (parts.length < 2 || !(parts[0].equals("GET") || parts[0].equals("HEAD"))) {
                simple(out, 405, "Method Not Allowed", "no");
                return;
            }
            boolean head = parts[0].equals("HEAD");
            String target = parts[1];
            String path = target, query = "";
            int q = target.indexOf('?');
            if (q >= 0) { path = target.substring(0, q); query = target.substring(q + 1); }

            if (path.equals("/") || path.equals("/index.html")) {
                byte[] body = readAll(assets.open("index.html"));
                Map<String, String> hd = new HashMap<>();
                hd.put("Content-Type", "text/html; charset=utf-8");
                hd.put("Content-Length", String.valueOf(body.length));
                hd.put("Cache-Control", "no-store");
                head(out, 200, "OK", hd);
                if (!head) out.write(body);
                out.flush();
                return;
            }
            if (path.equals("/media")) {
                Map<String, String> qp = parseQuery(query);
                if (!token.equals(qp.get("t"))) { simple(out, 403, "Forbidden", "no"); return; }
                String p = qp.get("p");
                File f = p == null ? null : new File(p);
                if (f == null || !f.isFile()) { simple(out, 404, "Not Found", "no"); return; }
                media(out, f, h.get("range"), head);
                return;
            }
            simple(out, 404, "Not Found", "no");
        } catch (IOException ignored) {
            // client closed the connection (normal while seeking)
        } finally {
            try { sock.close(); } catch (IOException ignored) { }
        }
    }

    private void media(OutputStream out, File f, String range, boolean head) throws IOException {
        long len = f.length(), start = 0, end = len - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            String[] a = range.substring(6).split(",")[0].split("-", 2);
            try {
                String s0 = a[0].trim(), s1 = a.length > 1 ? a[1].trim() : "";
                if (s0.isEmpty()) { start = Math.max(0, len - Long.parseLong(s1)); }
                else { start = Long.parseLong(s0); if (!s1.isEmpty()) end = Long.parseLong(s1); }
                partial = true;
            } catch (NumberFormatException ignored) { partial = false; start = 0; end = len - 1; }
        }
        if (len > 0 && start >= len) {
            Map<String, String> hd = new HashMap<>();
            hd.put("Content-Range", "bytes */" + len);
            hd.put("Content-Length", "0");
            head(out, 416, "Range Not Satisfiable", hd);
            out.flush();
            return;
        }
        if (end >= len) end = len - 1;
        long count = Math.max(0, end - start + 1);
        Map<String, String> hd = new HashMap<>();
        hd.put("Content-Type", mime(f.getName()));
        hd.put("Accept-Ranges", "bytes");
        hd.put("Content-Length", String.valueOf(count));
        hd.put("Cache-Control", "no-store");
        if (partial) hd.put("Content-Range", "bytes " + start + "-" + end + "/" + len);
        head(out, partial ? 206 : 200, partial ? "Partial Content" : "OK", hd);
        if (!head && count > 0) {
            try (FileInputStream fis = new FileInputStream(f)) {
                fis.getChannel().position(start);
                byte[] buf = new byte[65536];
                long left = count;
                while (left > 0) {
                    int n = fis.read(buf, 0, (int) Math.min(buf.length, left));
                    if (n < 0) break;
                    out.write(buf, 0, n);
                    left -= n;
                }
            }
        }
        out.flush();
    }

    private static void head(OutputStream out, int code, String msg, Map<String, String> h) throws IOException {
        StringBuilder sb = new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(msg).append("\r\n");
        for (Map.Entry<String, String> e : h.entrySet()) sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void simple(OutputStream out, int code, String msg, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        Map<String, String> hd = new HashMap<>();
        hd.put("Content-Type", "text/plain");
        hd.put("Content-Length", String.valueOf(b.length));
        head(out, code, msg, hd);
        out.write(b);
        out.flush();
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i <= 0) continue;
            try { m.put(kv.substring(0, i), URLDecoder.decode(kv.substring(i + 1), "UTF-8")); }
            catch (Exception ignored) { }
        }
        return m;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') bo.write(c);
            if (bo.size() > 16384) throw new IOException("line too long");
        }
        if (c < 0 && bo.size() == 0) return null;
        return new String(bo.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = i.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    static String mime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".3gp")) return "video/3gpp";
        if (n.endsWith(".ts")) return "video/mp2t";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        return "application/octet-stream";
    }
}
