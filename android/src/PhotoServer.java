// SPDX-License-Identifier: MIT
package local.tailbridge.helper;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.net.Uri;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class PhotoServer extends Service {
    public static final int PORT = 5901;
    public static final int LAN_PORT = 5902;
    private static final String ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static volatile boolean running = false;
    private static volatile String activeTsIp = "";
    private static volatile String activeTsIface = "";
    private static volatile List<String> activeLanIps = Collections.emptyList();

    private final List<ServerSocket> serverSockets = Collections.synchronizedList(new ArrayList<>());
    private ExecutorService pool;
    private final AtomicInteger failCount = new AtomicInteger(0);
    private volatile long lockedUntil = 0;

    public static boolean isRunning() { return running; }

    public static boolean isLanAccelEnabled(Context c) {
        return Panel.prefs(c).getBoolean("lan_accel", true);
    }

    public static String getOrCreateToken(Context c) {
        SharedPreferences p = Panel.prefs(c);
        String t = p.getString("photo_token", "");
        if (t.matches("[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{5}-[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{5}")) {
            return t;
        }
        return regenerateToken(c);
    }

    public static String regenerateToken(Context c) {
        SecureRandom rng = new SecureRandom();
        StringBuilder sb = new StringBuilder(11);
        for (int i = 0; i < 10; i++) {
            if (i == 5) sb.append('-');
            sb.append(ALPHABET.charAt(rng.nextInt(ALPHABET.length())));
        }
        String t = sb.toString();
        Panel.prefs(c).edit().putString("photo_token", t).commit();
        return t;
    }

    public static boolean hasPerm(Context c, String perm) {
        return c.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean isPrivateLanIpv4(InetAddress addr) {
        if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) return false;
        byte[] b = addr.getAddress();
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        if (b0 == 10) return true;
        if (b0 == 192 && b1 == 168) return true;
        if (b0 == 172 && b1 >= 16 && b1 <= 31) return true;
        return false;
    }

    private static boolean isAllowedLanInterface(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.US);
        return n.startsWith("wlan") || n.startsWith("swlan") || n.startsWith("ap")
            || n.startsWith("softap") || n.startsWith("rndis") || n.startsWith("eth");
    }

    private static boolean isAllowedPeerIp(String ip, boolean isLanSocket) {
        if (ip == null) return false;
        try {
            InetAddress addr = InetAddress.getByName(ip);
            return isLanSocket ? isPrivateLanIpv4(addr) : Panel.isTailscaleIpv4(addr);
        } catch (Exception e) {
            return false;
        }
    }

    public static List<String> discoverPrivateLanIps() {
        List<String> res = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback() || !isAllowedLanInterface(nif.getName())) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (isPrivateLanIpv4(addr)) {
                        String host = addr.getHostAddress();
                        if (!res.contains(host)) res.add(host);
                    }
                }
            }
        } catch (Exception ignored) {}
        return res;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) return START_NOT_STICKY;
        Panel.VpnEndpoint ep = Panel.detectVpn(this);
        if (ep == null) {
            Panel.notePhoto(this, "未找到 Tailscale VPN 地址，未启动照片服务。");
            stopSelf();
            return START_NOT_STICKY;
        }
        activeTsIp = ep.ip;
        activeTsIface = ep.iface;
        getOrCreateToken(this);

        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("photo", "照片同步服务", NotificationManager.IMPORTANCE_LOW));
        Notification notif = new Notification.Builder(this, "photo")
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("TailBridge 照片同步运行中")
            .setContentText("Tailscale " + activeTsIp + ":" + PORT + (isLanAccelEnabled(this) ? " + 局域网直连加速" : ""))
            .setContentIntent(PendingIntent.getActivity(this, 1, new Intent(this, Panel.class), PendingIntent.FLAG_IMMUTABLE))
            .build();
        startForeground(2, notif);

        pool = Executors.newFixedThreadPool(6);
        new Thread(() -> startListeners(ep.ip), "tailbridge-photo-init").start();
        return START_NOT_STICKY;
    }

    private void startListeners(String tsIp) {
        try {
            ServerSocket tsSock = new ServerSocket();
            tsSock.setReuseAddress(true);
            tsSock.bind(new InetSocketAddress(InetAddress.getByName(tsIp), PORT), 16);
            serverSockets.add(tsSock);
            running = true;

            List<String> boundLan = new ArrayList<>();
            if (isLanAccelEnabled(this)) {
                for (String lanIp : discoverPrivateLanIps()) {
                    try {
                        ServerSocket lanSock = new ServerSocket();
                        lanSock.setReuseAddress(true);
                        lanSock.bind(new InetSocketAddress(InetAddress.getByName(lanIp), LAN_PORT), 16);
                        serverSockets.add(lanSock);
                        boundLan.add(lanIp);
                        new Thread(() -> acceptLoop(lanSock, true), "tailbridge-lan-" + lanIp).start();
                    } catch (IOException ignored) {}
                }
            }
            activeLanIps = Collections.unmodifiableList(boundLan);
            String desc = "运行中 · Tailscale " + tsIp + ":" + PORT;
            if (!boundLan.isEmpty()) {
                desc += "\n局域网/热点直连加速：" + String.join(", ", boundLan) + ":" + LAN_PORT;
            }
            Panel.notePhoto(this, desc);

            acceptLoop(tsSock, false);
        } catch (IOException e) {
            if (running) Panel.notePhoto(this, "服务异常停止：" + e.getMessage());
        } finally {
            running = false;
            activeLanIps = Collections.emptyList();
            closeAllSockets();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void acceptLoop(ServerSocket ss, boolean isLan) {
        try {
            while (running && !ss.isClosed()) {
                Socket sock = ss.accept();
                pool.execute(() -> handleClient(sock, isLan));
            }
        } catch (IOException ignored) {}
    }

    private void closeAllSockets() {
        synchronized (serverSockets) {
            for (ServerSocket ss : serverSockets) closeQuietly(ss);
            serverSockets.clear();
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        activeLanIps = Collections.emptyList();
        closeAllSockets();
        if (pool != null) pool.shutdownNow();
        Panel.notePhoto(this, "已停止");
        super.onDestroy();
    }

    private void handleClient(Socket sock, boolean isLan) {
        try {
            sock.setSoTimeout(30000);
            String remoteIp = sock.getInetAddress().getHostAddress();
            BufferedInputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = new BufferedOutputStream(sock.getOutputStream(), 65536);

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) return;
            String[] parts = reqLine.split(" ");
            if (parts.length < 2) {
                sendJson(out, 400, "{\"ok\":false,\"error\":\"bad_request\"}");
                return;
            }
            String method = parts[0];
            String fullPath = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int idx = line.indexOf(':');
                if (idx > 0) {
                    headers.put(line.substring(0, idx).trim().toLowerCase(Locale.US), line.substring(idx + 1).trim());
                }
            }

            if (!isAllowedPeerIp(remoteIp, isLan)) {
                sendJson(out, 403, "{\"ok\":false,\"error\":\"forbidden_peer\"}");
                return;
            }

            long now = SystemClock.elapsedRealtime();
            if (now < lockedUntil) {
                sendJson(out, 429, "{\"ok\":false,\"error\":\"rate_limited\"}");
                return;
            }

            String expected = getOrCreateToken(this);
            String provided = headers.getOrDefault("x-tailbridge-token", "");
            if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8))) {
                if (failCount.incrementAndGet() >= 5) {
                    lockedUntil = now + 60000;
                    failCount.set(0);
                }
                sendJson(out, 401, "{\"ok\":false,\"error\":\"unauthorized\"}");
                return;
            }
            failCount.set(0);

            String path = fullPath;
            String query = "";
            int qIdx = fullPath.indexOf('?');
            if (qIdx >= 0) {
                path = fullPath.substring(0, qIdx);
                query = fullPath.substring(qIdx + 1);
            }
            Map<String, String> params = parseQuery(query);

            if ("GET".equals(method) && "/health".equals(path)) {
                boolean img = hasPerm(this, Manifest.permission.READ_MEDIA_IMAGES);
                boolean vid = hasPerm(this, Manifest.permission.READ_MEDIA_VIDEO);
                boolean loc = hasPerm(this, Manifest.permission.ACCESS_MEDIA_LOCATION);
                StringBuilder lanJson = new StringBuilder("[");
                List<String> lans = activeLanIps;
                for (int i = 0; i < lans.size(); i++) {
                    if (i > 0) lanJson.append(',');
                    lanJson.append(q(lans.get(i)));
                }
                lanJson.append(']');
                String json = "{\"ok\":true,\"ip\":" + q(activeTsIp) + ",\"iface\":" + q(activeTsIface)
                    + ",\"images\":" + img + ",\"video\":" + vid + ",\"location\":" + loc
                    + ",\"lan_port\":" + LAN_PORT + ",\"lan_ips\":" + lanJson + ",\"via\":" + q(isLan ? "lan" : "tailscale") + "}";
                sendJson(out, 200, json);
            } else if ("GET".equals(method) && "/photos".equals(path)) {
                handleList(out, params);
            } else if ("GET".equals(method) && path.startsWith("/item/")) {
                handleItem(out, path);
            } else if ("POST".equals(method) && "/vnc/restart".equals(path) && !isLan) {
                boolean ok = Panel.restartVnc(this);
                sendJson(out, ok ? 200 : 500, "{\"ok\":" + ok + "}");
            } else {
                sendJson(out, 404, "{\"ok\":false,\"error\":\"not_found\"}");
            }
        } catch (Exception ignored) {
        } finally {
            closeQuietly(sock);
        }
    }

    private void handleList(OutputStream out, Map<String, String> params) throws Exception {
        String sinceStr = params.getOrDefault("since", "1970-01-01");
        boolean includeVideo = "1".equals(params.get("video")) || "true".equalsIgnoreCase(params.get("video"));
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        sdf.setLenient(false);
        Date d = sdf.parse(sinceStr);
        long sinceMs = d.getTime();
        long sinceSec = sinceMs / 1000L;

        StringBuilder sb = new StringBuilder();
        sb.append("{\"ok\":true,\"since\":").append(q(sinceStr)).append(",\"items\":[");
        int count = 0;

        if (hasPerm(this, Manifest.permission.READ_MEDIA_IMAGES)) {
            count = appendMedia(sb, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image", sinceMs, sinceSec, count);
        }
        if (includeVideo && hasPerm(this, Manifest.permission.READ_MEDIA_VIDEO)) {
            count = appendMedia(sb, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video", sinceMs, sinceSec, count);
        }

        sb.append("],\"count\":").append(count).append("}");
        sendJson(out, 200, sb.toString());
    }

    private int appendMedia(StringBuilder sb, Uri uri, String type, long sinceMs, long sinceSec, int count) {
        String[] proj = {
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.MIME_TYPE
        };
        String sel = "(" + MediaStore.MediaColumns.DATE_TAKEN + " >= ? OR " + MediaStore.MediaColumns.DATE_MODIFIED + " >= ?) AND " + MediaStore.MediaColumns.SIZE + " > 0";
        String[] args = { String.valueOf(sinceMs), String.valueOf(sinceSec) };
        String sort = MediaStore.MediaColumns.DATE_TAKEN + " ASC, " + MediaStore.MediaColumns.DATE_MODIFIED + " ASC";
        try (Cursor c = getContentResolver().query(uri, proj, sel, args, sort)) {
            if (c == null) return count;
            while (c.moveToNext()) {
                if (count > 0) sb.append(',');
                sb.append("{\"id\":").append(c.getLong(0))
                  .append(",\"type\":").append(q(type))
                  .append(",\"name\":").append(q(c.getString(1)))
                  .append(",\"bucket\":").append(q(c.getString(2)))
                  .append(",\"relative_path\":").append(q(c.getString(3)))
                  .append(",\"size\":").append(c.getLong(4))
                  .append(",\"date_taken_ms\":").append(c.getLong(5))
                  .append(",\"date_modified_s\":").append(c.getLong(6))
                  .append(",\"mime\":").append(q(c.getString(7)))
                  .append('}');
                count++;
            }
        }
        return count;
    }

    private void handleItem(OutputStream out, String path) throws Exception {
        String[] segs = path.split("/");
        if (segs.length < 4 || segs.length > 5) {
            sendJson(out, 400, "{\"ok\":false,\"error\":\"bad_item_path\"}");
            return;
        }
        String type = segs[2];
        long id;
        try { id = Long.parseLong(segs[3]); }
        catch (NumberFormatException e) { sendJson(out, 400, "{\"ok\":false,\"error\":\"bad_id\"}"); return; }

        boolean wantHash = segs.length == 5 && "sha256".equals(segs[4]);
        if (segs.length == 5 && !wantHash) {
            sendJson(out, 404, "{\"ok\":false,\"error\":\"not_found\"}");
            return;
        }

        Uri base;
        if ("image".equals(type)) base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        else if ("video".equals(type)) base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
        else { sendJson(out, 400, "{\"ok\":false,\"error\":\"bad_type\"}"); return; }

        Uri itemUri = ContentUris.withAppendedId(base, id);
        Uri openUri = itemUri;
        if (hasPerm(this, Manifest.permission.ACCESS_MEDIA_LOCATION)) {
            try { openUri = MediaStore.setRequireOriginal(itemUri); } catch (Exception ignored) {}
        }

        if (wantHash) {
            InputStream src = openWithFallback(openUri, itemUri);
            if (src == null) { sendJson(out, 404, "{\"ok\":false,\"error\":\"open_failed\"}"); return; }
            try (InputStream s = src) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[131072];
                long total = 0;
                int n;
                while ((n = s.read(buf)) > 0) { md.update(buf, 0, n); total += n; }
                sendJson(out, 200, "{\"ok\":true,\"id\":" + id + ",\"type\":" + q(type) + ",\"sha256\":" + q(toHex(md.digest())) + ",\"size\":" + total + "}");
            }
            return;
        }

        AssetFileDescriptor afd = null;
        InputStream src = null;
        long length = -1;
        try {
            try { afd = getContentResolver().openAssetFileDescriptor(openUri, "r"); }
            catch (Exception e) { afd = getContentResolver().openAssetFileDescriptor(itemUri, "r"); }
            if (afd != null) { length = afd.getLength(); src = afd.createInputStream(); }
            else { src = openWithFallback(openUri, itemUri); }
            if (src == null) { sendJson(out, 404, "{\"ok\":false,\"error\":\"open_failed\"}"); return; }
            String mime = getContentResolver().getType(itemUri);
            if (mime == null) mime = "application/octet-stream";
            StringBuilder hdr = new StringBuilder();
            hdr.append("HTTP/1.1 200 OK\r\nContent-Type: ").append(mime).append("\r\n");
            if (length >= 0) hdr.append("Content-Length: ").append(length).append("\r\n");
            hdr.append("Connection: close\r\n\r\n");
            out.write(hdr.toString().getBytes(StandardCharsets.US_ASCII));
            byte[] buf = new byte[131072];
            int n;
            while ((n = src.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
        } finally {
            closeQuietly(src);
            closeQuietly(afd);
        }
    }

    private InputStream openWithFallback(Uri primary, Uri fallback) {
        try { return getContentResolver().openInputStream(primary); }
        catch (Exception e) {
            try { return getContentResolver().openInputStream(fallback); }
            catch (Exception e2) { return null; }
        }
    }

    private static void sendJson(OutputStream out, int code, String body) throws IOException {
        byte[] data = body.getBytes(StandardCharsets.UTF_8);
        String reason = code == 200 ? "OK" : (code == 401 ? "Unauthorized" : (code == 403 ? "Forbidden" : (code == 404 ? "Not Found" : "Error")));
        String hdr = "HTTP/1.1 " + code + " " + reason + "\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: " + data.length + "\r\nConnection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(data);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') baos.write(b);
            if (baos.size() > 8192) throw new IOException("line too long");
        }
        return (b == -1 && baos.size() == 0) ? null : baos.toString("UTF-8");
    }

    private static Map<String, String> parseQuery(String q) throws UnsupportedEncodingException {
        Map<String, String> map = new HashMap<>();
        if (q == null || q.isEmpty()) return map;
        for (String pair : q.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) map.put(URLDecoder.decode(pair.substring(0, i), "UTF-8"), URLDecoder.decode(pair.substring(i + 1), "UTF-8"));
        }
        return map;
    }

    private static String q(String s) {
        if (s == null) return "null";
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) { try { c.close(); } catch (Exception ignored) {} }
    }
}
