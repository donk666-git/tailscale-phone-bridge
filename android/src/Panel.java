// SPDX-License-Identifier: MIT
package local.tailbridge.helper;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.net.*;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.text.DateFormat;
import java.util.Date;

public final class Panel extends Activity {
    static final String PKG = "net.christianbeier.droidvnc_ng";
    static final int REQ_MEDIA = 101;

    static final class VpnEndpoint {
        final String iface;
        final String ip;
        VpnEndpoint(String iface, String ip) {
            this.iface = iface;
            this.ip = ip;
        }
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("owner", MODE_PRIVATE);
    }

    static boolean isTailscaleIpv4(InetAddress addr) {
        if (!(addr instanceof Inet4Address)) return false;
        byte[] b = addr.getAddress();
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        // Tailscale CGNAT range: 100.64.0.0/10
        return b0 == 100 && b1 >= 64 && b1 <= 127;
    }

    static VpnEndpoint detectVpn(Context c) {
        String pinnedIp = prefs(c).getString("pinned_ts_ip", "").trim();
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        if (cm == null) return null;
        for (Network n : cm.getAllNetworks()) {
            NetworkCapabilities cap = cm.getNetworkCapabilities(n);
            LinkProperties lp = cm.getLinkProperties(n);
            if (cap == null || !cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) || lp == null) continue;
            String name = lp.getInterfaceName();
            if (name == null || !name.matches("tun[0-9]+")) continue;
            for (LinkAddress a : lp.getLinkAddresses()) {
                InetAddress addr = a.getAddress();
                if (!isTailscaleIpv4(addr)) continue;
                String ip = addr.getHostAddress();
                if (pinnedIp.isEmpty() || pinnedIp.equals(ip)) {
                    return new VpnEndpoint(name, ip);
                }
            }
        }
        return null;
    }

    static void note(Context c, String msg) {
        prefs(c).edit().putString("status", DateFormat.getDateTimeInstance().format(new Date()) + "\n" + msg).commit();
    }

    static void notePhoto(Context c, String msg) {
        prefs(c).edit().putString("photo_status", DateFormat.getDateTimeInstance().format(new Date()) + "\n" + msg).commit();
    }

    static boolean stopVnc(Context c) {
        String key = prefs(c).getString("key", "");
        if (key.isEmpty()) return false;
        Intent i = new Intent(PKG + ".ACTION_STOP").setClassName(PKG, PKG + ".MainService");
        i.putExtra(PKG + ".EXTRA_ACCESS_KEY", key);
        try {
            c.startForegroundService(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean start(Context c, boolean automatic) {
        String key = prefs(c).getString("key", "");
        VpnEndpoint ep = detectVpn(c);
        if (ep == null || key.isEmpty() || (automatic && !prefs(c).getBoolean("boot", false))) return false;
        Intent i = new Intent(PKG + ".ACTION_START").setClassName(PKG, PKG + ".MainService");
        i.putExtra(PKG + ".EXTRA_ACCESS_KEY", key);
        i.putExtra(PKG + ".EXTRA_INTERFACE", ep.iface);
        i.putExtra(PKG + ".EXTRA_FILE_TRANSFER", false);
        i.putExtra(PKG + ".EXTRA_FALLBACK_SCREEN_CAPTURE", true);
        i.putExtra(PKG + ".EXTRA_SCALING", 0.5f);
        i.putExtra(PKG + ".EXTRA_PORT", 5900);
        try {
            VpnEndpoint check = detectVpn(c);
            if (check == null || !ep.iface.equals(check.iface)) return false;
            if (c.startForegroundService(i) == null) throw new IllegalStateException();
            note(c, (automatic ? "开机" : "手动") + "启动请求已发出 · " + ep.ip + " (" + ep.iface + ")");
            return true;
        } catch (RuntimeException e) {
            note(c, "启动受限，请打开助手点「启动远控」。\n" + e.getClass().getSimpleName());
            return false;
        }
    }

    static boolean restartVnc(Context c) {
        if (detectVpn(c) == null || prefs(c).getString("key", "").isEmpty()) return false;
        stopVnc(c);
        try { Thread.sleep(1300); } catch (InterruptedException ignored) {}
        return start(c, false);
    }

    static void startPhotoService(Context c) {
        if (detectVpn(c) == null) {
            notePhoto(c, "请先连接 Tailscale");
            return;
        }
        try {
            c.startForegroundService(new Intent(c, PhotoServer.class));
        } catch (RuntimeException e) {
            notePhoto(c, "启动失败：" + e.getClass().getSimpleName());
        }
    }

    public static final class Boot extends BroadcastReceiver {
        @Override public void onReceive(Context c, Intent i) {
            if (!Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) return;
            boolean bootVnc = prefs(c).getBoolean("boot", false);
            boolean bootPhoto = prefs(c).getBoolean("boot_photo", false);
            if (!bootVnc && !bootPhoto) return;
            if (detectVpn(c) != null) {
                if (bootVnc) start(c, true);
                if (bootPhoto) startPhotoService(c);
                return;
            }
            note(c, "正在等待 Tailscale 连接");
            try { c.startForegroundService(new Intent(c, WaitForVpn.class)); }
            catch (RuntimeException e) { note(c, "系统阻止等待 VPN，请手动启动。"); }
        }
    }

    public static final class WaitForVpn extends Service {
        final Handler handler = new Handler(Looper.getMainLooper());
        long deadline;
        public IBinder onBind(Intent i) { return null; }
        public int onStartCommand(Intent i, int flags, int id) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            nm.createNotificationChannel(new NotificationChannel("vpn", "等待 Tailscale", NotificationManager.IMPORTANCE_LOW));
            startForeground(1, new Notification.Builder(this, "vpn").setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("TailBridge 助手").setContentText("正在等待 Tailscale，最多 100 秒")
                .setContentIntent(PendingIntent.getActivity(this, 0, new Intent(this, Panel.class), PendingIntent.FLAG_IMMUTABLE)).build());
            deadline = SystemClock.elapsedRealtime() + 100000;
            handler.post(this::tick);
            return START_NOT_STICKY;
        }
        void tick() {
            boolean bootVnc = prefs(this).getBoolean("boot", false);
            boolean bootPhoto = prefs(this).getBoolean("boot_photo", false);
            if (!bootVnc && !bootPhoto) { stopSelf(); return; }
            if (detectVpn(this) != null) {
                if (bootVnc) start(this, true);
                if (bootPhoto) startPhotoService(this);
                stopSelf();
                return;
            }
            if (SystemClock.elapsedRealtime() >= deadline) { note(this, "未找到匹配的 VPN，未启动远控。"); stopSelf(); return; }
            handler.postDelayed(this::tick, 1500);
        }
        @Override public void onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy(); }
    }

    TextView state, photoState, tokenView;
    EditText key, pinnedIpInput;
    LinearLayout body;

    TextView label(String s, int size) {
        TextView t = new TextView(this); t.setText(s); t.setTextSize(size); t.setPadding(0, 22, 0, 14); body.addView(t); return t;
    }

    void button(String title, View.OnClickListener click) {
        Button b = new Button(this); b.setText(title); b.setOnClickListener(click); body.addView(b);
    }

    void requestMediaPerms() {
        String[] perms = Build.VERSION.SDK_INT >= 33
            ? new String[]{Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION, Manifest.permission.POST_NOTIFICATIONS}
            : new String[]{Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION};
        requestPermissions(perms, REQ_MEDIA);
    }

    void refresh() {
        VpnEndpoint ep = detectVpn(this);
        String pinned = prefs(this).getString("pinned_ts_ip", "");
        String lockNote = pinned.isEmpty() ? "（自动识别 Tailscale 100.64/10）" : ("（已锁定 " + pinned + "）");
        state.setText((ep == null ? "未找到匹配的 Tailscale VPN" : ep.ip + " · " + ep.iface) + " " + lockNote
            + "\n" + prefs(this).getString("status", "首次使用可按需配置下方选项。"));
        boolean img = PhotoServer.hasPerm(this, Manifest.permission.READ_MEDIA_IMAGES);
        boolean vid = PhotoServer.hasPerm(this, Manifest.permission.READ_MEDIA_VIDEO);
        boolean loc = PhotoServer.hasPerm(this, Manifest.permission.ACCESS_MEDIA_LOCATION);
        String pStatus = (PhotoServer.isRunning() ? "【运行中】" : "【已停止】")
            + " 图片:" + (img ? "✓" : "✗") + " 视频:" + (vid ? "✓" : "✗") + " 原图位置:" + (loc ? "✓" : "✗")
            + "\n" + prefs(this).getString("photo_status", "未启动");
        photoState.setText(pStatus);
        tokenView.setText("同步码：" + PhotoServer.getOrCreateToken(this));
    }

    @Override public void onRequestPermissionsResult(int req, String[] p, int[] r) {
        super.onRequestPermissionsResult(req, p, r);
        refresh();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        ScrollView scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(64, 120, 64, 120);
        scroll.addView(body);
        setContentView(scroll);

        label("TailBridge 助手 v2.1", 26);
        state = label("", 15);

        label("── 照片同步（严格只读 · Tailscale + 热点直连加速）──", 17);
        photoState = label("", 14);
        tokenView = label("", 20);
        Switch swLan = new Switch(this);
        swLan.setText("同热点/局域网时自动开启高速直连（5902）");
        swLan.setChecked(PhotoServer.isLanAccelEnabled(this));
        swLan.setPadding(0, 12, 0, 16);
        body.addView(swLan);
        swLan.setOnCheckedChangeListener((v, x) -> prefs(this).edit().putBoolean("lan_accel", x).commit());

        button("1. 授予相册读取权限", v -> requestMediaPerms());
        button("2. 启动照片同步服务（5901/5902）", v -> {
            if (!PhotoServer.hasPerm(this, Manifest.permission.READ_MEDIA_IMAGES)) {
                requestMediaPerms();
                Toast.makeText(this, "请先允许相册权限，再点启动", Toast.LENGTH_SHORT).show();
                return;
            }
            startPhotoService(this);
            body.postDelayed(this::refresh, 600);
        });
        button("停止照片同步服务", v -> { stopService(new Intent(this, PhotoServer.class)); body.postDelayed(this::refresh, 300); });
        button("复制同步码", v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("tailbridge-token", PhotoServer.getOrCreateToken(this)));
            Toast.makeText(this, "已复制同步码", Toast.LENGTH_SHORT).show();
        });
        button("重新生成同步码", v -> { PhotoServer.regenerateToken(this); refresh(); });
        Switch swPhoto = new Switch(this);
        swPhoto.setText("开机解锁后自动启动照片同步");
        swPhoto.setChecked(prefs(this).getBoolean("boot_photo", false));
        swPhoto.setPadding(0, 20, 0, 20);
        body.addView(swPhoto);
        swPhoto.setOnCheckedChangeListener((v, x) -> prefs(this).edit().putBoolean("boot_photo", x).commit());

        label("── 屏幕远控（droidVNC-NG）──", 18);
        key = new EditText(this);
        key.setHint("droidVNC-NG 意图 API 访问密钥（已保存可留空）");
        key.setSingleLine();
        key.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        key.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        key.setSaveEnabled(false);
        body.addView(key);
        button("保存启动密钥", v -> {
            String k = key.getText().toString().trim();
            if (!k.matches("[a-f0-9]{48}")) { key.setError("需要 48 位专用密钥"); return; }
            prefs(this).edit().putString("key", k).commit();
            key.setText("");
            note(this, "启动密钥已保存");
            refresh();
        });
        Switch sw = new Switch(this);
        sw.setText("开机解锁后自动启动远控");
        sw.setChecked(prefs(this).getBoolean("boot", false));
        sw.setPadding(0, 20, 0, 20);
        body.addView(sw);
        sw.setOnCheckedChangeListener((v, x) -> {
            prefs(this).edit().putBoolean("boot", x).commit();
            if (!x && !prefs(this).getBoolean("boot_photo", false)) stopService(new Intent(this, WaitForVpn.class));
        });
        button("启动远控", v -> {
            if (detectVpn(this) == null) note(this, "请先连接 Tailscale");
            else if (!prefs(this).contains("key")) note(this, "请先保存密钥");
            else start(this, false);
            refresh();
        });
        button("重启远控（修复卡屏）", v -> new Thread(() -> {
            restartVnc(this);
            runOnUiThread(this::refresh);
        }).start());
        button("打开 droidVNC-NG 管理或停止", v -> {
            Intent a = getPackageManager().getLaunchIntentForPackage(PKG);
            if (a != null) startActivity(a);
        });

        label("── 可选：锁定指定 Tailscale IPv4 ──", 16);
        pinnedIpInput = new EditText(this);
        pinnedIpInput.setHint("留空自动匹配 100.64.0.0/10，或填固定 100.x.y.z");
        pinnedIpInput.setText(prefs(this).getString("pinned_ts_ip", ""));
        pinnedIpInput.setSingleLine();
        body.addView(pinnedIpInput);
        button("保存 Tailscale IP 锁定设置", v -> {
            String ip = pinnedIpInput.getText().toString().trim();
            if (!ip.isEmpty() && !ip.matches("100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\\.([0-9]{1,3})\\.([0-9]{1,3})")) {
                pinnedIpInput.setError("请输入有效的 Tailscale 100.64.0.0/10 地址，或留空");
                return;
            }
            prefs(this).edit().putString("pinned_ts_ip", ip).commit();
            refresh();
        });
    }

    @Override protected void onResume() { super.onResume(); refresh(); }
}
