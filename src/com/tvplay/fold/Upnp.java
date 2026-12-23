package com.tvplay.fold;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Finds and controls smart TVs without Chromecast: the DLNA / UPnP "media renderer" nearly every smart TV since about
 * 2010 has (a 2015 Samsung, LG, Sony, Panasonic, Philips…), and DIAL, which starts the TV's own YouTube app.
 * Everything a TV says about itself is untrusted: only addresses on the device that answered are ever contacted.
 */
final class Upnp {
    private Upnp() {}

    static final String RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1", DIAL = "urn:dial-multiscreen-org:service:dial:1";
    /** Where searches go; replaced in tests by a fake TV. */
    static volatile InetSocketAddress testSearch;

    interface Found { void found(Chromecast.Device d); }

    // ------------------------------------------------------------------ search

    /** Asks the Wi-Fi for smart TVs every few seconds until stop(). */
    static final class Search {
        private final Found cb;
        private final Set<String> seen = Collections.synchronizedSet(new HashSet<String>());
        private final ExecutorService readers = Executors.newFixedThreadPool(4);
        private final List<DatagramSocket> sockets = new ArrayList<>();
        private volatile boolean stopped;

        Search(Found cb) { this.cb = cb; }

        void start() {
            Thread t = new Thread(new Runnable() { @Override public void run() { open(); } }, "tvplay-ssdp");
            t.setDaemon(true);
            t.start();
        }

        private void open() {
            final InetSocketAddress test = testSearch;
            final InetSocketAddress to = test != null ? test : new InetSocketAddress("239.255.255.250", 1900);
            List<NetworkInterface> on = new ArrayList<>();
            if (test == null) on = wifi(); else on.add(null);
            for (NetworkInterface n : on) {
                try {
                    // Through each local network on purpose: with a Wi-Fi without internet, Android's default route is
                    // mobile data and the TV would never hear the question.
                    final MulticastSocket s = new MulticastSocket(null);
                    s.bind(new InetSocketAddress(0));
                    if (n != null) { s.setNetworkInterface(n); s.setTimeToLive(4); }
                    synchronized (sockets) {
                        if (stopped) { s.close(); return; }
                        sockets.add(s);
                    }
                    Thread t = new Thread(new Runnable() { @Override public void run() { loop(s, to); } }, "tvplay-ssdp");
                    t.setDaemon(true);
                    t.start();
                } catch (IOException | RuntimeException e) {
                    TvLog.w("tvsearch", "couldn't search a network: " + e.getMessage());
                }
            }
        }

        private void loop(DatagramSocket s, InetSocketAddress to) {
            long next = 0;
            int round = 0;
            while (!stopped) {
                try {
                    long now = System.currentTimeMillis();
                    if (now >= next) {
                        ask(s, to, RENDERER);
                        ask(s, to, DIAL);
                        next = now + (round++ < 3 ? 1500 : 5000); // UDP gets lost: ask again
                    }
                    s.setSoTimeout((int) Math.max(50, next - System.currentTimeMillis()));
                    DatagramPacket p = new DatagramPacket(new byte[4096], 4096);
                    s.receive(p);
                    heard(p);
                } catch (SocketTimeoutException ignored) {
                } catch (IOException e) {
                    if (stopped) return;
                    try { Thread.sleep(1000); } catch (InterruptedException x) { return; } // Wi-Fi gone for a moment
                }
            }
        }

        private void heard(DatagramPacket p) {
            final String loc = location(p);
            if (loc == null || seen.size() >= Chromecast.MAX_DEVICES || !seen.add(loc)) return;
            try {
                readers.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            Chromecast.Device d = describe(loc).device();
                            if (d != null && !stopped) cb.found(d);
                        } catch (IOException | RuntimeException e) {
                            seen.remove(loc); // asked again when it answers the next search
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        }

        void stop() {
            stopped = true;
            synchronized (sockets) { for (DatagramSocket s : sockets) s.close(); sockets.clear(); }
            readers.shutdownNow();
        }
    }

    /** The phone's own local networks (Wi-Fi, hotspot, wired), never mobile data. */
    private static List<NetworkInterface> wifi() {
        List<NetworkInterface> l = new ArrayList<>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!n.isUp() || n.isLoopback() || n.isPointToPoint() || !n.supportsMulticast()) continue;
                if (n.getName().startsWith("rmnet") || n.getName().startsWith("ccmni")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses())) {
                    if (a instanceof Inet4Address && Chromecast.isLocal(a.getHostAddress())) { l.add(n); break; }
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
        return l;
    }

    private static void ask(DatagramSocket s, InetSocketAddress to, String what) throws IOException {
        byte[] b = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: " + what + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
        s.send(new DatagramPacket(b, b.length, to));
    }

    /** The description address in a search answer, or null. It must be on the very device that answered. */
    static String location(DatagramPacket p) {
        String t = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
        if (!t.startsWith("HTTP/1.")) return null;
        for (String l : t.split("\r?\n")) {
            if (!l.regionMatches(true, 0, "LOCATION:", 0, 9)) continue;
            String u = l.substring(9).trim();
            String h = TvHttp.localHost(u);
            return h != null && h.equals(p.getAddress().getHostAddress()) ? u : null;
        }
        return null;
    }

    // ------------------------------------------------------------------ one TV

    static final class Service {
        final String type, control;
        Service(String type, String control) { this.type = type; this.control = control; }
    }

    /** What a TV's description says: its name and the addresses of its controls. */
    static final class Tv {
        String host, location, name = "", model = "", dial = "";
        Service av, rc, cm;

        /** Null if it can neither play videos nor start YouTube. */
        Chromecast.Device device() {
            if (av == null && dial.isEmpty()) return null;
            return new Chromecast.Device(name.isEmpty() ? "TV at " + host : name, host, model, av == null ? "" : location, dial);
        }
    }

    static Tv describe(String location) throws IOException {
        TvHttp.Answer a = TvHttp.get(location);
        if (!a.ok()) throw new IOException("the TV answered " + a.code);
        Tv t = parse(a.body, location);
        String app = a.header("Application-URL");
        if (app != null && t.host.equals(TvHttp.localHost(app))) t.dial = app.endsWith("/") ? app : app + "/";
        return t;
    }

    static Tv parse(String xml, String location) throws IOException {
        Tv t = new Tv();
        t.location = location;
        t.host = TvHttp.localHost(location);
        if (t.host == null) throw new IOException("not a local-network address");
        t.name = name(tag(xml, "friendlyName"));
        t.model = name(tag(xml, "modelName"));
        String base = tag(xml, "URLBase");
        if (base == null || !t.host.equals(TvHttp.localHost(base.trim()))) base = location;
        int at = 0;
        while (true) {
            int s = xml.indexOf("<service>", at);
            int e = s < 0 ? -1 : xml.indexOf("</service>", s);
            if (e < 0) break;
            String b = xml.substring(s, e);
            at = e;
            String type = tag(b, "serviceType"), control = tag(b, "controlURL");
            if (type == null || control == null || !type.trim().matches("[A-Za-z0-9:._-]{1,200}")) continue;
            type = type.trim();
            String abs;
            try { abs = URI.create(base.trim()).resolve(control.trim()).toString(); } catch (RuntimeException x) { continue; }
            if (!t.host.equals(TvHttp.localHost(abs))) continue; // controls on another device: refused
            Service sv = new Service(type, abs);
            if (type.contains(":AVTransport:") && t.av == null) t.av = sv;
            else if (type.contains(":RenderingControl:") && t.rc == null) t.rc = sv;
            else if (type.contains(":ConnectionManager:") && t.cm == null) t.cm = sv;
        }
        return t;
    }

    /** A name to show: one line, not endless. */
    private static String name(String s) {
        if (s == null) return "";
        s = s.replaceAll("[\\p{Cntrl}\\p{Cf}]", " ").trim();
        return s.length() > 60 ? s.substring(0, 60) : s;
    }

    /**
     * Where TVs of different makes keep their descriptions, for a TV that doesn't answer searches (some routers don't
     * pass them on): Samsung 2014 and newer, older Samsung, Sony, Philips.
     */
    private static final String[] RENDERERS = {":9197/dmr", ":52235/dmr/SamsungMRDesc.xml", ":52323/dmr.xml", ":49153/nmrDescription.xml"};
    private static final String[] APPS = {":8080/ws/apps/", ":8008/apps/", ":36866/apps/"};

    /** Looks for a TV at one address: asks it directly, then tries the usual places. Null if nothing there plays. */
    static Chromecast.Device probe(final String host) {
        if (!Chromecast.isLocal(host)) return null;
        List<Callable<Chromecast.Device>> jobs = new ArrayList<>();
        jobs.add(new Callable<Chromecast.Device>() {
            @Override public Chromecast.Device call() throws IOException {
                try (java.net.Socket s = new java.net.Socket()) { s.connect(new InetSocketAddress(host, 8009), 1500); }
                return new Chromecast.Device("TV at " + host, host, 8009, "Chromecast");
            }
        });
        jobs.add(new Callable<Chromecast.Device>() { @Override public Chromecast.Device call() throws IOException { return askDirectly(host); } });
        for (final String r : RENDERERS) jobs.add(new Callable<Chromecast.Device>() {
            @Override public Chromecast.Device call() throws IOException { return describe("http://" + url(host) + r).device(); }
        });
        for (final String a : APPS) jobs.add(new Callable<Chromecast.Device>() {
            @Override public Chromecast.Device call() throws IOException {
                String base = "http://" + url(host) + a;
                TvHttp.Answer x = TvHttp.get(base + "YouTube");
                return x.ok() && tag(x.body, "state") != null ? new Chromecast.Device("TV at " + host, host, "", "", base) : null;
            }
        });
        ExecutorService pool = Executors.newCachedThreadPool();
        Chromecast.Device best = null;
        try {
            for (Future<Chromecast.Device> f : pool.invokeAll(jobs, 7, TimeUnit.SECONDS)) {
                try {
                    Chromecast.Device d = f.get();
                    if (d != null) best = best == null ? d : best.merge(d);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException ignored) {
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            pool.shutdownNow();
        }
        return best;
    }

    private static String url(String host) { return host.contains(":") ? "[" + host + "]" : host; }

    /** The same question as a search, sent only to this TV. */
    private static Chromecast.Device askDirectly(String host) throws IOException {
        InetSocketAddress test = testSearch;
        InetSocketAddress to = test != null ? test : new InetSocketAddress(host, 1900);
        Chromecast.Device best = null;
        Set<String> seen = new HashSet<>();
        try (DatagramSocket s = new DatagramSocket()) {
            ask(s, to, RENDERER);
            ask(s, to, DIAL);
            long until = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < until && seen.size() < 8) {
                s.setSoTimeout((int) Math.max(1, until - System.currentTimeMillis()));
                DatagramPacket p = new DatagramPacket(new byte[4096], 4096);
                try { s.receive(p); } catch (SocketTimeoutException e) { break; }
                String loc = location(p);
                if (loc == null || !host.equals(TvHttp.localHost(loc)) || !seen.add(loc)) continue;
                try {
                    Chromecast.Device d = describe(loc).device();
                    if (d != null) best = best == null ? d : best.merge(d);
                } catch (IOException ignored) {
                }
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ commands

    /** The TV understood the command and refused it (a UPnP error). */
    static final class Refused extends IOException {
        private static final long serialVersionUID = 1L;
        final int code;
        Refused(int code, String what) { super(what + " refused (" + code + ")"); this.code = code; }
    }

    /** One command to the TV; its answer's XML. [kv]: argument names and values, in the service's order. */
    static String call(Service s, String action, String... kv) throws IOException {
        if (s == null) throw new IOException("this TV has no " + action);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body>");
        b.append("<u:").append(action).append(" xmlns:u=\"").append(s.type).append("\">");
        for (int i = 0; i + 1 < kv.length; i += 2) b.append('<').append(kv[i]).append('>').append(escape(kv[i + 1])).append("</").append(kv[i]).append('>');
        b.append("</u:").append(action).append("></s:Body></s:Envelope>");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "text/xml; charset=\"utf-8\"");
        h.put("SOAPACTION", "\"" + s.type + "#" + action + "\"");
        TvHttp.Answer a = TvHttp.request("POST", s.control, h, b.toString().getBytes(StandardCharsets.UTF_8), 10000);
        if (a.ok()) return a.body;
        String code = tag(a.body, "errorCode");
        int n = a.code;
        try { if (code != null) n = Integer.parseInt(code.trim()); } catch (NumberFormatException ignored) {}
        throw new Refused(n, action);
    }

    // ------------------------------------------------------------------ XML, as loosely as TVs write it

    /** The text of the first element called [name] (any namespace prefix), or null. No entities beyond XML's own. */
    static String tag(String xml, String name) {
        if (xml == null) return null;
        int at = 0;
        while ((at = xml.indexOf(name, at)) >= 0) {
            int p = at - 1, end = at + name.length();
            if (p >= 0 && xml.charAt(p) == ':') { p--; while (p >= 0 && Character.isLetterOrDigit(xml.charAt(p))) p--; }
            char after = end < xml.length() ? xml.charAt(end) : ' ';
            if (p >= 0 && xml.charAt(p) == '<' && (after == '>' || after == '/' || Character.isWhitespace(after))) {
                int gt = xml.indexOf('>', end);
                if (gt < 0) return null;
                if (xml.charAt(gt - 1) == '/') return "";
                int close = xml.indexOf("</" + xml.substring(p + 1, end) + ">", gt);
                return close < 0 ? null : unescape(xml.substring(gt + 1, close));
            }
            at = end;
        }
        return null;
    }

    static String escape(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String unescape(String s) {
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&");
    }

    /** "0:01:30.5" in seconds, or -1 ("NOT_IMPLEMENTED" and the like). */
    static double seconds(String t) {
        if (t == null || !t.trim().matches("\\d{1,4}:\\d{1,2}:\\d{1,2}(\\.\\d+)?")) return -1;
        String[] p = t.trim().split(":");
        return Integer.parseInt(p[0]) * 3600 + Integer.parseInt(p[1]) * 60 + Double.parseDouble(p[2]);
    }

    static String clock(double s) {
        long t = Math.max(0, Math.round(s));
        return String.format(Locale.US, "%d:%02d:%02d", t / 3600, t % 3600 / 60, t % 60);
    }
}
