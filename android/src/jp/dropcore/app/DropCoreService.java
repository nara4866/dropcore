package jp.dropcore.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.MediaScannerConnection;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Base64;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

public class DropCoreService extends Service {
    public static final int PORT = 8080;
    private static final String CHANNEL_ID = "dropcore_server";
    private static final int NOTIF_ID = 1001;

    public static volatile boolean isRunning = false;
    public static volatile String currentIp = "";
    public static volatile String currentQrUrl = "";
    public static volatile String currentDisplayUrl = "";
    public static volatile String currentPin = "";
    public static volatile String currentUploadDir = "";
    public static final List<String> logs = Collections.synchronizedList(new ArrayList<>());
    public static volatile Runnable stateListener = null;

    private static volatile DropCoreService instance = null;

    private Process serverProcess;
    private BufferedWriter serverStdin;
    private WifiManager.WifiLock wifiLock;
    private NsdManager nsdManager;
    private NsdManager.RegistrationListener nsdListener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            stopServer();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!isRunning) {
            startServer();
        }
        return START_STICKY;
    }

    private void startServer() {
        instance = this;
        createNotificationChannel();
        Notification notif = buildNotification("起動中...");
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, notif);
        }

        acquireWifiLock();

        String ip = detectLanIp();
        if (ip == null) ip = "127.0.0.1";
        currentIp = ip;

        SecureRandom rng = new SecureRandom();
        String token = randomHex(rng, 10);
        String pin = String.format(Locale.US, "%04d", rng.nextInt(10000));
        currentPin = pin;
        currentDisplayUrl = "http://" + ip + ":" + PORT;
        currentQrUrl = currentDisplayUrl + "/?t=" + token;

        File uploadDir = resolveUploadDir();
        currentUploadDir = uploadDir.getAbsolutePath();
        File shareDir = getShareDir(this);

        File bin = new File(getApplicationInfo().nativeLibraryDir, "libdropcore_bin.so");
        addLog("サーバー起動: " + currentDisplayUrl);

        try {
            ProcessBuilder pb = new ProcessBuilder(
                bin.getAbsolutePath(),
                "--port", String.valueOf(PORT),
                "--upload-dir", uploadDir.getAbsolutePath(),
                "--share-dir", shareDir.getAbsolutePath(),
                "--token", token,
                "--pin", pin
            );
            pb.redirectErrorStream(true);
            serverProcess = pb.start();
            serverStdin = new BufferedWriter(
                new OutputStreamWriter(serverProcess.getOutputStream(), StandardCharsets.UTF_8)
            );
            isRunning = true;
            registerMdns();
            updateNotification("LAN待機中: " + currentDisplayUrl + " (PIN: " + pin + ")");
            notifyUi();

            Thread readerThread = new Thread(this::readServerEvents, "dropcore-stdout");
            readerThread.start();
        } catch (Exception e) {
            addLog("起動エラー: " + e.getMessage());
            stopServer();
            stopSelf();
        }
    }

    private void readServerEvents() {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(serverProcess.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                handleServerJson(line);
            }
        } catch (Exception ignored) {
        } finally {
            if (isRunning) {
                addLog("サーバーが終了しました");
                stopServer();
                stopSelf();
            }
        }
    }

    private void handleServerJson(String line) {
        try {
            JSONObject obj = new JSONObject(line);
            String ev = obj.optString("event", "");
            if ("ready".equals(ev)) {
                addLog("Rustエンジン準備完了 (Port " + PORT + ")");
            } else if ("uploaded".equals(ev)) {
                String name = obj.optString("name", "file");
                String path = obj.optString("path", "");
                long size = obj.optLong("size", 0);
                addLog("受信完了: " + name + " (" + formatSize(size) + ")");
                if (!path.isEmpty()) {
                    MediaScannerConnection.scanFile(this, new String[]{path}, null, null);
                }
            } else if ("clipboard".equals(ev)) {
                String b64 = obj.optString("b64", "");
                if (!b64.isEmpty()) {
                    byte[] decoded = Base64.decode(b64, Base64.DEFAULT);
                    String text = new String(decoded, StandardCharsets.UTF_8);
                    mainHandler.post(() -> {
                        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(ClipData.newPlainText("DropCore", text));
                        }
                    });
                    String preview = text.length() > 40 ? text.substring(0, 40) + "..." : text;
                    addLog("クリップボード受信: " + preview);
                }
            } else if ("error".equals(ev)) {
                addLog("エラー: " + obj.optString("message", "unknown"));
            }
        } catch (Exception ignored) {
        }
    }

    public static void pushClipboardToPc(String text) {
        DropCoreService svc = instance;
        if (svc == null || !isRunning || text == null || text.isEmpty()) return;
        String b64 = Base64.encodeToString(text.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        svc.sendStdin("CLIP|" + b64);
        String preview = text.length() > 40 ? text.substring(0, 40) + "..." : text;
        addLog("クリップボード送信: " + preview);
    }

    public static void notifySharedFilesUpdated() {
        DropCoreService svc = instance;
        if (svc != null && isRunning) {
            svc.sendStdin("REFRESH_FILES");
        }
    }

    private synchronized void sendStdin(String cmd) {
        try {
            if (serverStdin != null) {
                serverStdin.write(cmd);
                serverStdin.newLine();
                serverStdin.flush();
            }
        } catch (Exception ignored) {
        }
    }

    private void stopServer() {
        isRunning = false;
        unregisterMdns();
        releaseWifiLock();
        try {
            if (serverStdin != null) {
                serverStdin.write("QUIT\n");
                serverStdin.flush();
                serverStdin.close();
            }
        } catch (Exception ignored) {}
        serverStdin = null;
        if (serverProcess != null) {
            serverProcess.destroy();
            serverProcess = null;
        }
        instance = null;
        notifyUi();
    }

    @Override
    public void onDestroy() {
        stopServer();
        super.onDestroy();
    }

    private void acquireWifiLock() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int mode = (Build.VERSION.SDK_INT >= 29)
                    ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "DropCore:LanTransfer");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception ignored) {}
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {}
        wifiLock = null;
    }

    private void registerMdns() {
        try {
            nsdManager = (NsdManager) getSystemService(Context.NSD_SERVICE);
            if (nsdManager == null) return;
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName("DropCore");
            info.setServiceType("_http._tcp.");
            info.setPort(PORT);
            nsdListener = new NsdManager.RegistrationListener() {
                @Override public void onServiceRegistered(NsdServiceInfo s) {
                    addLog("mDNS公開: " + s.getServiceName() + " (_http._tcp)");
                }
                @Override public void onRegistrationFailed(NsdServiceInfo s, int err) {}
                @Override public void onServiceUnregistered(NsdServiceInfo s) {}
                @Override public void onUnregistrationFailed(NsdServiceInfo s, int err) {}
            };
            nsdManager.registerService(info, NsdManager.PROTOCOL_DNS_SD, nsdListener);
        } catch (Exception ignored) {}
    }

    private void unregisterMdns() {
        try {
            if (nsdManager != null && nsdListener != null) {
                nsdManager.unregisterService(nsdListener);
            }
        } catch (Exception ignored) {}
        nsdListener = null;
    }

    private File resolveUploadDir() {
        File pub = new File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "DropCore"
        );
        if (pub.exists() || pub.mkdirs()) {
            if (pub.canWrite()) return pub;
        }
        File ext = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (ext != null) {
            File f = new File(ext, "DropCore");
            f.mkdirs();
            return f;
        }
        File fallback = new File(getFilesDir(), "DropCore");
        fallback.mkdirs();
        return fallback;
    }

    public static File getShareDir(Context ctx) {
        File dir = new File(ctx.getCacheDir(), "shared");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private String detectLanIp() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface nif = ifaces.nextElement();
                if (!nif.isUp() || nif.isLoopback()) continue;
                Enumeration<InetAddress> addrs = nif.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress addr = addrs.nextElement();
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String host = addr.getHostAddress();
                        if (nif.getName().startsWith("wlan") || host.startsWith("192.168.")) {
                            return host;
                        }
                        if (fallback == null) fallback = host;
                    }
                }
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    private String randomHex(SecureRandom rng, int len) {
        final String chars = "0123456789abcdef";
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            sb.append(chars.charAt(rng.nextInt(chars.length())));
        }
        return sb.toString();
    }

    public static void addLog(String msg) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        logs.add(0, "[" + ts + "] " + msg);
        while (logs.size() > 50) logs.remove(logs.size() - 1);
        notifyUi();
    }

    private static void notifyUi() {
        Runnable r = stateListener;
        if (r != null) {
            new Handler(Looper.getMainLooper()).post(r);
        }
    }

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
            CHANNEL_ID,
            "DropCore LANサーバー",
            NotificationManager.IMPORTANCE_LOW
        );
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(
            this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
        );
        return new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("DropCore")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(pi)
            .setOngoing(true)
            .build();
    }

    private void updateNotification(String text) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
    }

    private static String formatSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1048576) return String.format(Locale.US, "%.1f KB", b / 1024.0);
        if (b < 1073741824) return String.format(Locale.US, "%.2f MB", b / 1048576.0);
        return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
    }
}
