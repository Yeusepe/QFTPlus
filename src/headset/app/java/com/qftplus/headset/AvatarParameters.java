package com.qftplus.headset;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.HashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

final class AvatarParameters implements AutoCloseable {
    volatile Map<String, Character> present;
    volatile byte[] watch; volatile int watchBits; volatile long watchSent;
    long echoTotal; int echoCount;
    private static final byte[] CHANGE = "/avatar/change\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PARAMETERS = "/avatar/parameters/".getBytes(StandardCharsets.US_ASCII);
    private final NsdManager nsd;
    private final DatagramSocket osc;
    private final ServerSocket http;
    private final String name = "QFTPlus-" + Long.toHexString(System.nanoTime() & 0xffffff).toUpperCase();
    private final NsdManager.RegistrationListener[] registrations = new NsdManager.RegistrationListener[2];
    private final InetAddress destination;
    private final int destinationPort;
    private final ScheduledExecutorService queries = Executors.newSingleThreadScheduledExecutor();
    private final OscDiscovery discovery;
    private String queryHost, avatarId = "";
    private int queryPort, generation;
    private long queryAfter, probeAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
    private boolean heard, probed, probedHeard, fromProbe;
    private Map<InetAddress, Map<String, Character>> echoes;
    private InetAddress sender;
    private volatile boolean closed;

    AvatarParameters(Context context, InetAddress vrchat, int port) throws IOException {
        destination = vrchat; destinationPort = port;
        nsd = context.getSystemService(NsdManager.class);
        InetAddress local;
        try (DatagramSocket route = new DatagramSocket()) { route.connect(vrchat, 9); local = route.getLocalAddress(); }
        osc = new DatagramSocket(0); http = new ServerSocket(0);
        String hostInfo = "{\"NAME\":\"" + name + "\",\"OSC_IP\":\"" + local.getHostAddress() + "\",\"OSC_PORT\":" + osc.getLocalPort()
            + ",\"OSC_TRANSPORT\":\"UDP\",\"EXTENSIONS\":{\"ACCESS\":true,\"VALUE\":true}}";
        String tree = "{\"FULL_PATH\":\"/\",\"ACCESS\":0,\"CONTENTS\":{\"avatar\":{\"FULL_PATH\":\"/avatar\",\"ACCESS\":0,\"CONTENTS\":"
            + "{\"change\":{\"FULL_PATH\":\"/avatar/change\",\"ACCESS\":2,\"TYPE\":\"s\"}}}}}";
        Thread server = new Thread(() -> serve(hostInfo, tree), "qft-oscquery"); server.setDaemon(true); server.start();
        Thread receiver = new Thread(this::receive, "qft-avatar-parameters"); receiver.setDaemon(true); receiver.start();
        register("_oscjson._tcp", http.getLocalPort(), 0);
        register("_osc._udp", osc.getLocalPort(), 1);
        discovery = new OscDiscovery(context, this::destinations);
        queries.scheduleWithFixedDelay(this::query, 0, 500, TimeUnit.MILLISECONDS);
    }
    private synchronized void destinations(java.util.List<OscDiscovery.Destination> destinations) {
        if (closed) return;
        OscDiscovery.Destination selected = null;
        for (OscDiscovery.Destination d : destinations) {
            if (d.queryPort > 0 && d.port == destinationPort && d.host.equals(destination.getHostAddress())) {
                selected = d;
                if (d.queryPort == queryPort && java.util.Objects.equals(d.queryHost, queryHost)) break;
            }
        }
        String host = selected == null ? null : selected.queryHost;
        int port = selected == null ? 0 : selected.queryPort;
        if (port == queryPort && java.util.Objects.equals(host, queryHost)) return;
        queryHost = host; queryPort = port;
        generation++; queryAfter = 0;
        if (present != null && !fromProbe) forget(TimeUnit.SECONDS.toNanos(3));
    }
    private void forget(long probeDelay) {
        present = null; echoes = null; probed = fromProbe = false;
        probeAfter = System.nanoTime() + probeDelay;
    }
    // VRChat can advertise its parameter list on 127.0.0.1, which the headset cannot reach from another device.
    // The replies to test values then show which parameters the avatar has.
    synchronized boolean beginProbe() {
        if (closed || present != null || System.nanoTime() < probeAfter || probed && (probedHeard || !heard)) return false;
        probed = true; probedHeard = heard; echoes = new HashMap<>();
        return true;
    }
    synchronized void endProbe() {
        Map<InetAddress, Map<String, Character>> received = echoes;
        echoes = null;
        if (closed || received == null || present != null) return;
        // A PC with two network adapters can reply from an address other than the saved one.
        InetAddress from = destination;
        if (!received.containsKey(from)) for (Map.Entry<InetAddress, Map<String, Character>> e : received.entrySet())
            if (!received.containsKey(from) || e.getValue().size() > received.get(from).size()) from = e.getKey();
        Map<String, Character> parameters = received.get(from);
        if (parameters == null) { android.util.Log.i("QFT", "No face parameter replies; sending defaults"); return; }
        sender = from; present = java.util.Collections.unmodifiableMap(parameters); fromProbe = true;
        android.util.Log.i("QFT", "Face parameters found from replies: " + parameters.size());
    }
    private void query() {
        String host, expectedAvatar; int port, revision;
        synchronized (this) {
            if (closed || queryHost == null || System.nanoTime() < queryAfter) return;
            host = queryHost; port = queryPort; revision = generation; expectedAvatar = present == null || fromProbe ? avatarId : "";
            queryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        }
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection)new URL("http", host, port, "/").openConnection();
            connection.setConnectTimeout(1500); connection.setReadTimeout(1500); connection.setInstanceFollowRedirects(false);
            if (connection.getResponseCode() != 200) throw new IOException("OSCQuery HTTP " + connection.getResponseCode());
            byte[] bytes;
            try (InputStream input = connection.getInputStream()) { bytes = input.readNBytes(2 * 1024 * 1024 + 1); }
            if (bytes.length > 2 * 1024 * 1024) throw new IOException("OSCQuery response exceeds size limit");
            JSONObject root = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            Map<String, Character> parameters = writableParameters(root);
            String receivedAvatar = queryAvatar(root);
            synchronized (this) {
                // An avatar change can arrive while the previous HTTP response is in flight.
                if (closed || revision != generation || !expectedAvatar.isEmpty() && !expectedAvatar.equals(receivedAvatar)) return;
                if (!receivedAvatar.isEmpty()) avatarId = receivedAvatar;
                fromProbe = false;
                if (!parameters.equals(present)) {
                    present = parameters;
                    android.util.Log.i("QFT", "OSCQuery writable face parameters: " + parameters.size());
                }
                queryAfter = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            }
        } catch (IOException | org.json.JSONException error) {
            synchronized (this) {
                if (!closed && revision == generation && present == null)
                    android.util.Log.w("QFT", "OSCQuery parameter lookup pending", error);
            }
        } finally { if (connection != null) connection.disconnect(); }
    }
    static Map<String, Character> writableParameters(JSONObject root) throws org.json.JSONException {
        if (!"/".equals(root.optString("FULL_PATH")) || root.optJSONObject("CONTENTS") == null)
            throw new org.json.JSONException("Invalid OSCQuery root");
        Map<String, Character> parameters = new HashMap<>();
        collect(root, parameters);
        return java.util.Collections.unmodifiableMap(parameters);
    }
    private static void collect(JSONObject node, Map<String, Character> parameters) {
        String path = node.optString("FULL_PATH"), type = node.optString("TYPE");
        if ((node.optInt("ACCESS", 0) & 2) != 0 && type.length() == 1) add(parameters, path, type.charAt(0));
        JSONObject children = node.optJSONObject("CONTENTS");
        if (children != null) for (java.util.Iterator<String> keys = children.keys(); keys.hasNext();) {
            JSONObject child = children.optJSONObject(keys.next());
            if (child != null) collect(child, parameters);
        }
    }
    private static void add(Map<String, Character> parameters, String path, char type) {
        if ((path.startsWith("/avatar/parameters/FT/v2/") || path.startsWith("/avatar/parameters/v2/")) && (type == 'f' || type == 'T' || type == 'F'))
            parameters.put(path.substring(PARAMETERS.length), type == 'F' ? 'T' : type);
    }
    private static String queryAvatar(JSONObject root) {
        JSONObject contents = root.optJSONObject("CONTENTS");
        JSONObject avatar = contents == null ? null : contents.optJSONObject("avatar");
        JSONObject children = avatar == null ? null : avatar.optJSONObject("CONTENTS");
        JSONObject change = children == null ? null : children.optJSONObject("change");
        org.json.JSONArray value = change == null ? null : change.optJSONArray("VALUE");
        return value == null ? "" : value.optString(0, "");
    }
    private void register(String type, int port, int slot) {
        NsdServiceInfo info = new NsdServiceInfo(); info.setServiceName(name); info.setServiceType(type); info.setPort(port);
        registrations[slot] = new NsdManager.RegistrationListener() {
            public void onServiceRegistered(NsdServiceInfo i) { }
            public void onRegistrationFailed(NsdServiceInfo i, int error) { android.util.Log.w("QFT", "OSCQuery registration failed " + error); }
            public void onServiceUnregistered(NsdServiceInfo i) { }
            public void onUnregistrationFailed(NsdServiceInfo i, int error) { }
        };
        try { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registrations[slot]); } catch (RuntimeException e) { registrations[slot] = null; }
    }
    private void serve(String hostInfo, String tree) {
        while (!closed) try (Socket client = http.accept()) {
            client.setSoTimeout(2000);
            InputStream in = client.getInputStream(); byte[] request = new byte[2048]; int n = in.read(request);
            String line = n > 0 ? new String(request, 0, n, StandardCharsets.US_ASCII).split("\r\n", 2)[0] : "";
            byte[] body = (line.contains("HOST_INFO") ? hostInfo : tree).getBytes(StandardCharsets.UTF_8);
            OutputStream out = client.getOutputStream();
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(body); out.flush();
        } catch (IOException ignored) { }
    }
    private void receive() {
        byte[] buffer = new byte[65535];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        while (!closed) try {
            packet.setLength(buffer.length); osc.receive(packet);
            read(buffer, 0, packet.getLength(), packet.getAddress());
        } catch (IOException | RuntimeException ignored) { }
    }
    private void read(byte[] b, int at, int length, InetAddress from) {
        if (length >= 16 && b[at] == '#') {
            for (int i = at + 16; i + 4 <= at + length; ) {
                int size = big(b, i);
                if (size <= 0 || size > at + length - i - 4) return;
                read(b, i + 4, size, from); i += 4 + size;
            }
            return;
        }
        boolean known;
        synchronized (this) {
            heard = true;
            known = from.equals(destination) || from.equals(sender);
            if (echoes != null && length > PARAMETERS.length && starts(b, at, PARAMETERS)) {
                int pathEnd = end(b, at, length), tagAt = ((pathEnd + 4) & ~3) + 1;
                Map<String, Character> replies = echoes.getOrDefault(from, new HashMap<>());
                if (tagAt < at + length) add(replies, new String(b, at, pathEnd - at, StandardCharsets.US_ASCII), (char)b[tagAt]);
                if (!replies.isEmpty()) echoes.put(from, replies);
            }
        }
        if (!known) return;
        byte[] w = watch;
        if (w != null && length >= w.length + 8 && starts(b, at, w) && b[at + w.length] == ',' && b[at + w.length + 1] == 'f'
                && big(b, at + w.length + 4) == watchBits) {
            synchronized (this) { echoTotal += System.nanoTime() - watchSent; echoCount++; }
            watch = null;
        }
        if (length < CHANGE.length || !starts(b, at, CHANGE)) return;
        int addressEnd = end(b, at, length), tagsAt = (addressEnd + 4) & ~3, tagsEnd = end(b, tagsAt, at + length - tagsAt);
        String address = new String(b, at, addressEnd - at, StandardCharsets.US_ASCII);
        char type = tagsEnd - tagsAt > 1 ? (char)b[tagsAt + 1] : 0;
        if (address.equals("/avatar/change") && type == 's') {
            int valueAt = (tagsEnd + 4) & ~3;
            int valueEnd = end(b, valueAt, at + length - valueAt);
            String id = new String(b, valueAt, valueEnd - valueAt, StandardCharsets.US_ASCII);
            synchronized (this) {
                // Replies describe the avatar as it was, so an avatar that reloads must be tested again.
                if (!id.equals(avatarId) || present == null || fromProbe) {
                    avatarId = id; generation++;
                    forget(TimeUnit.MILLISECONDS.toNanos(queryHost == null ? 1500 : 5000));
                    queryAfter = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
                    watch = null;
                }
            }
        }
    }
    private static int big(byte[] b, int at) { return (b[at] & 255) << 24 | (b[at + 1] & 255) << 16 | (b[at + 2] & 255) << 8 | (b[at + 3] & 255); }
    private static boolean starts(byte[] b, int at, byte[] prefix) {
        for (int i = 0; i < prefix.length; i++) if (b[at + i] != prefix[i]) return false;
        return true;
    }
    private static int end(byte[] b, int at, int length) {
        int i = at; while (i < at + length && b[i] != 0) i++;
        return i;
    }
    @Override public void close() {
        synchronized (this) { closed = true; generation++; }
        discovery.close(); queries.shutdownNow();
        for (NsdManager.RegistrationListener r : registrations) if (r != null) try { nsd.unregisterService(r); } catch (RuntimeException ignored) { }
        osc.close(); try { http.close(); } catch (IOException ignored) { }
    }
}
