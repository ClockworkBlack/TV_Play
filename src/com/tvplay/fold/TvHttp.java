package com.tvplay.fold;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * A tiny HTTP client for smart TVs on your own network only. TVs' control services (UPnP/DLNA, DIAL) speak plain HTTP,
 * which the app's network rules refuse everywhere; rather than loosen those rules, this talks to literal
 * local-network addresses over its own socket. Answers are limited in size and time; redirects aren't followed.
 */
final class TvHttp {
    private TvHttp() {}

    static final int MAX_ANSWER = 512 * 1024, CONNECT_MS = 3000;

    static final class Answer {
        int code;
        final Map<String, String> headers = new HashMap<>(); // names in lower case
        String body = "";
        String header(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }
        boolean ok() { return code / 100 == 2; }
    }

    /** The host of an http address on the local network, or null for anything else. */
    static String localHost(String url) {
        try {
            URI u = new URI(url);
            if (!"http".equalsIgnoreCase(u.getScheme()) || u.getHost() == null || u.getUserInfo() != null) return null;
            String h = u.getHost();
            if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
            return Chromecast.isLocal(h) ? h : null;
        } catch (URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    static Answer get(String url) throws IOException { return request("GET", url, null, null, 5000); }

    static Answer request(String method, String url, Map<String, String> headers, byte[] body, int timeoutMs) throws IOException {
        String host = localHost(url);
        if (host == null) throw new IOException("not a local-network address");
        URI u = URI.create(url);
        int port = u.getPort() > 0 ? u.getPort() : 80;
        String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        if (u.getRawQuery() != null) path += "?" + u.getRawQuery();
        long until = System.nanoTime() + timeoutMs * 1_000_000L;
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), Math.min(CONNECT_MS, timeoutMs));
            StringBuilder h = new StringBuilder();
            h.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
            h.append("Host: ").append(host.contains(":") ? "[" + host + "]" : host).append(':').append(port).append("\r\n");
            h.append("User-Agent: TV Play\r\nConnection: close\r\n");
            if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) h.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            if (body != null) h.append("Content-Length: ").append(body.length).append("\r\n");
            h.append("\r\n");
            OutputStream o = s.getOutputStream();
            o.write(h.toString().getBytes(StandardCharsets.UTF_8));
            if (body != null) o.write(body);
            o.flush();
            return read(s, new BufferedInputStream(s.getInputStream()), "HEAD".equals(method), until);
        }
    }

    private static Answer read(Socket s, InputStream in, boolean noBody, long until) throws IOException {
        Answer a = new Answer();
        String first = line(s, in, until);
        String[] p = first == null ? new String[0] : first.split(" ", 3);
        if (p.length < 2 || !p[0].startsWith("HTTP/")) throw new IOException("not an HTTP answer");
        try { a.code = Integer.parseInt(p[1]); } catch (NumberFormatException e) { throw new IOException("not an HTTP answer"); }
        String l;
        int lines = 0;
        while ((l = line(s, in, until)) != null && !l.isEmpty()) {
            if (++lines > 100) throw new IOException("too many headers");
            int c = l.indexOf(':');
            if (c > 0) a.headers.put(l.substring(0, c).trim().toLowerCase(Locale.ROOT), l.substring(c + 1).trim());
        }
        if (noBody || a.code == 204 || a.code == 304) return a;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        String te = a.header("Transfer-Encoding"), cl = a.header("Content-Length");
        try {
            if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
                while (true) {
                    String n = line(s, in, until);
                    if (n == null) break;
                    int semi = n.indexOf(';');
                    int size = Integer.parseInt((semi < 0 ? n : n.substring(0, semi)).trim(), 16);
                    if (size <= 0) break;
                    copy(s, in, b, size, until);
                    line(s, in, until);
                }
            } else {
                copy(s, in, b, cl == null ? Long.MAX_VALUE : Long.parseLong(cl.trim()), until);
            }
        } catch (NumberFormatException e) {
            throw new IOException("bad HTTP answer");
        }
        a.body = new String(b.toByteArray(), StandardCharsets.UTF_8);
        return a;
    }

    /** The read timeout is per read, so a TV that trickles bytes is stopped by the overall deadline. */
    private static void patience(Socket s, long until) throws IOException {
        long left = (until - System.nanoTime()) / 1_000_000L;
        if (left <= 0) throw new SocketTimeoutException("the TV took too long");
        s.setSoTimeout((int) Math.max(1, left));
    }

    private static void copy(Socket s, InputStream in, ByteArrayOutputStream b, long n, long until) throws IOException {
        byte[] buf = new byte[8192];
        while (n > 0) {
            patience(s, until);
            int k = in.read(buf, 0, (int) Math.min(buf.length, n));
            if (k < 0) return;
            b.write(buf, 0, k);
            n -= k;
            if (b.size() > MAX_ANSWER) throw new IOException("answer too large");
        }
    }

    private static String line(Socket s, InputStream in, long until) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        while (true) {
            patience(s, until);
            int c = in.read();
            if (c < 0) return b.size() == 0 ? null : new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 8192) throw new IOException("header too long");
        }
        return new String(b.toByteArray(), StandardCharsets.ISO_8859_1);
    }
}
