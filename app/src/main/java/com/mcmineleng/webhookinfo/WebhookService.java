package com.mcmineleng.webhookinfo;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.util.Log;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * 后台进程（:backend）里的前台服务：
 *  - ServerSocket 监听端口处理 webhook（POST + 路径 + token -> 弹通知 + 经 Binder 回调推给 UI）
 *  - 托管 frpc 进程，挂了自动拉起
 *  - WakeLock + AlarmManager 自检保活；onTaskRemoved 重新排程防止划卡片被杀
 *  - 通过 AIDL(IWebhookService.Stub) 向 UI 进程暴露 Binder 接口
 */
public class WebhookService extends Service {

    private static final String TAG = "WebhookService";
    public static final String CHANNEL_ID = "webhook_info";
    public static final int NOTIF_ID = 1001;
    public static final String ACTION_START = "com.mcmineleng.webhookinfo.START";
    public static final String ACTION_STOP = "com.mcmineleng.webhookinfo.STOP";
    public static final String ACTION_KEEPALIVE = "com.mcmineleng.webhookinfo.KEEPALIVE";

    private ServerSocket server;
    private volatile boolean serve = false;
    private Thread acceptThread;
    private Process frpcProc;
    private PowerManager.WakeLock wakeLock;

    /** 跨进程回调注册表（Binder 自带死亡感知） */
    private final RemoteCallbackList<IWebhookCallback> callbacks = new RemoteCallbackList<>();

    // 进程内可见的运行状态（UI 通过 Binder 查询）
    volatile boolean running = false;
    final List<String> recentHits = new ArrayList<>();

    // ---------------- Binder 桩：UI 进程拿到的就是这个 ----------------
    private final IWebhookService.Stub binder = new IWebhookService.Stub() {
        @Override public void startService2() {
            Intent i = new Intent(WebhookService.this, WebhookService.class);
            i.setAction(ACTION_START);
            try { startForegroundService(i); } catch (Exception e) { startService(i); }
        }
        @Override public void stopService2() {
            Intent i = new Intent(WebhookService.this, WebhookService.class);
            i.setAction(ACTION_STOP);
            startService(i);
        }
        @Override public boolean isRunning() { return running && serve; }

        @Override public int getPort() { return ConfigStore.getPort(WebhookService.this); }
        @Override public void setPort(int port) { ConfigStore.setPort(WebhookService.this, port); }
        @Override public String getPath() { return ConfigStore.getPath(WebhookService.this); }
        @Override public void setPath(String path) { ConfigStore.setPath(WebhookService.this, path); }
        @Override public String getToken() { return ConfigStore.getToken(WebhookService.this); }
        @Override public void setToken(String token) { ConfigStore.setToken(WebhookService.this, token); }

        @Override public List<String> getRecentHits() {
            synchronized (recentHits) { return new ArrayList<>(recentHits); }
        }

        @Override public boolean isFrpcDeployed() { return FrpcDeployer.exists(WebhookService.this); }
        @Override public boolean deployFrpc() { return FrpcDeployer.ensureBinary(WebhookService.this); }
        @Override public boolean isFrpcRunning() { return frpcProc != null; }
        @Override public String getCurrentConfig() { return ConfigStore.getCurrent(WebhookService.this); }

        @Override public void registerCallback(IWebhookCallback cb) { if (cb != null) callbacks.register(cb); }
        @Override public void unregisterCallback(IWebhookCallback cb) { if (cb != null) callbacks.unregister(cb); }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    // ---------------- 生命周期 ----------------
    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "webhookinfo::keep");
        wakeLock.acquire(10 * 60 * 60 * 1000L);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopEverything();
            return START_NOT_STICKY;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification("服务运行中…"),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, buildNotification("服务运行中…"));
        }
        running = true;

        if (ACTION_KEEPALIVE.equals(action)) {
            // 保活自检：只“重新确认”前台与监听，【绝不能 stopSelf】。
            // 之前这里 stopSelf(startId) 会把整个服务停掉 -> onDestroy -> stopForeground(true)
            // 撤掉前台通知 + 关闭 ServerSocket，导致每 60s 前台保护消失一次、进程被冻结/
            // 端口空响应。正确做法：重申前台通知（防被折叠降级）+ 确保监听在，服务持续存活。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotification("服务运行中…"),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, buildNotification("服务运行中…"));
            }
            ensureServer();
            ensureFrpc();
            scheduleSelf();
            broadcastStatus();
            return START_STICKY;
        }
        ensureServer();
        ensureFrpc();
        scheduleSelf();
        broadcastStatus();
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        scheduleSelfNow(); // 划掉卡片立刻重新排一个闹钟自拉
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        stopEverything();
        super.onDestroy();
    }

    private void stopEverything() {
        running = false;
        serve = false;
        if (server != null) { try { server.close(); } catch (Exception ignored) {} }
        if (acceptThread != null) acceptThread.interrupt();
        stopFrpc();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        broadcastStatus();
        stopForeground(true);
    }

    // ---------------- webhook 监听 ----------------
    private void ensureServer() {
        if (acceptThread != null && acceptThread.isAlive() && server != null && !server.isClosed()) return;
        final int port = ConfigStore.getPort(this);
        serve = true;
        acceptThread = new Thread(() -> {
            while (serve) {
                ServerSocket ss = null;
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(port));
                    server = ss;
                    while (serve) {
                        final Socket c = ss.accept();
                        new Thread(() -> handleClient(c)).start();
                    }
                } catch (Exception e) {
                    appendLog(this, "监听端口 " + port + " 异常: " + e.getMessage());
                    try { Thread.sleep(3000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
                } finally {
                    if (ss != null) try { ss.close(); } catch (Exception ignored) {}
                }
            }
        }, "webhook-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    private void handleClient(Socket c) {
        try (Socket sock = c;
             InputStream is = sock.getInputStream();
             OutputStream os = sock.getOutputStream()) {
            // 任何异常/半截请求最多卡 15s 就断，绝不无限阻塞、不泄漏线程
            try { sock.setSoTimeout(15000); } catch (Exception ignored) {}
            // 逐字节读请求行，避免 BufferedReader 预读把 body 字节吞进缓冲区
            String line = readLine(is);
            if (line == null || line.isEmpty()) return;
            String[] req = line.split(" ");
            String method = req.length > 0 ? req[0] : "";
            String target = req.length > 1 ? req[1] : "/";
            String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
            String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";

            int contentLength = 0;
            boolean expectContinue = false;
            boolean chunked = false;
            String gotToken = null;
            String header;
            while ((header = readLine(is)) != null && !header.trim().isEmpty()) {
                int colon = header.indexOf(':');
                if (colon <= 0) continue;
                String k = header.substring(0, colon).trim().toLowerCase();
                String v = header.substring(colon + 1).trim();
                if (k.equals("content-length")) {
                    try { contentLength = Integer.parseInt(v); } catch (Exception ignored) {}
                } else if (k.equals("expect")) {
                    expectContinue = v.contains("100-continue");
                } else if (k.equals("transfer-encoding")) {
                    chunked = v.toLowerCase().contains("chunked");
                } else if (k.equals("x-webhook-token")) {
                    gotToken = v;
                }
            }

            // 关键：curl -d 默认先发 Expect:100-continue 再等服务端放行才发 body。
            // 不回这行，curl 死等发 body、服务端死等收 body -> 互锁 -> Ctrl+C 才断、body 空。
            if (expectContinue) {
                os.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                os.flush();
            }

            // body 读取：chunked 走分块解码；否则严格按 Content-Length 读原始字节，读完即止，不等 EOF
            byte[] bodyBytes = new byte[0];
            try {
                if (chunked) {
                    bodyBytes = readChunked(is);
                } else if (contentLength > 0 && contentLength <= 512 * 1024) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    byte[] buf = new byte[Math.min(contentLength, 8192)];
                    int remain = contentLength, n;
                    while (remain > 0 && (n = is.read(buf, 0, Math.min(remain, buf.length))) > 0) {
                        baos.write(buf, 0, n);
                        remain -= n;
                    }
                    bodyBytes = baos.toByteArray();
                }
            } catch (Exception ignored) {}
            String body = new String(bodyBytes, java.nio.charset.StandardCharsets.UTF_8);

            String wantPath = ConfigStore.getPath(this);
            String wantToken = ConfigStore.getToken(this);

            if (!"POST".equalsIgnoreCase(method)) {
                os.write("HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                os.flush(); return;
            }
            if (!wantPath.equals(path)) {
                os.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                os.flush(); return;
            }
            if (wantToken != null && !wantToken.isEmpty()) {
                // token 先做 URL 解码再比对，避免 %XX 编码导致误判
                String qTokenRaw = getQueryParam(query, "token");
                String qToken = qTokenRaw == null ? null : urlDecode(qTokenRaw);
                String headToken = gotToken == null ? null : gotToken.trim();
                if (!wantToken.equals(headToken) && !wantToken.equals(qToken)) {
                    os.write("HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    os.flush(); return;
                }
            }

            os.write("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            os.flush();

            String b = body.isEmpty() ? "(空 body)" : body;
            notifyHit(b);
            recordHit(b);
        } catch (Exception ignored) {
        }
    }

    /** 读 Transfer-Encoding: chunked 的 body：逐块解析长度，拼装原始字节，遇到 0 长度块结束 */
    private static byte[] readChunked(InputStream is) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(is);
            if (sizeLine == null) break;
            int semi = sizeLine.indexOf(';');           // 块大小后可跟扩展 ";xxx"，忽略
            String sz = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
            int len;
            try { len = Integer.parseInt(sz, 16); } catch (Exception e) { break; }
            if (len <= 0) {
                // 读完最后的 0 块后的尾随 CRLF
                readLine(is);
                break;
            }
            byte[] buf = new byte[len];
            int off = 0, n;
            while (off < len && (n = is.read(buf, off, len - off)) > 0) off += n;
            out.write(buf, 0, off);
            readLine(is);                                // 每块数据后有一个 CRLF
            if (out.size() > 512 * 1024) break;          // 兜底限流
        }
        return out.toByteArray();
    }

    /** 逐字节读一行（以 \n 结尾），按 ISO-8859-1 解码保证头部字节 1:1；流未读到任何字节且遇 EOF 返回 null */
    private static String readLine(InputStream is) throws java.io.IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        int b;
        while ((b = is.read()) != -1) {
            if (b == '\n') break;
            baos.write(b);
        }
        if (b == -1 && baos.size() == 0) return null;
        // 关键修复：HTTP 行以 CRLF 结尾，必须剥掉末尾的 \r。
        // 否则空行 "\r\n" 会读成 "\r"（非空），导致 header 循环越过空行把 body 当 header 吞掉 -> 空 body。
        byte[] arr = baos.toByteArray();
        int len = arr.length;
        if (len > 0 && arr[len - 1] == '\r') len--;
        return new String(arr, 0, len, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** 极简 URL 解码：把 + 还原为空格、%XX 还原为字节，再按 UTF-8 解码 */
    private static String urlDecode(String s) {
        if (s == null) return null;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch == '+') {
                baos.write(' ');
            } else if (ch == '%' && i + 2 < s.length()) {
                try {
                    baos.write(Integer.parseInt(s.substring(i + 1, i + 3), 16));
                    i += 2;
                } catch (Exception e) {
                    baos.write(ch);
                }
            } else {
                // 非 ASCII 原样按 UTF-8 落入
                if (ch < 0x80) {
                    baos.write(ch);
                } else {
                    String ss = String.valueOf(ch);
                    byte[] bytes = ss.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    for (byte by : bytes) baos.write(by);
                }
            }
        }
        return new String(baos.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
    }

    private static String getQueryParam(String query, String key) {
        if (query == null) return null;
        for (String p : query.split("&")) {
            int eq = p.indexOf('=');
            if (eq > 0 && p.substring(0, eq).equals(key)) return p.substring(eq + 1);
        }
        return null;
    }

    private void notifyHit(String body) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("webhook 收到请求")
                .setContentText(body.length() > 200 ? body.substring(0, 200) : body)
                .setStyle(new Notification.BigTextStyle().bigText(body.length() > 2000 ? body.substring(0, 2000) : body))
                .setAutoCancel(true)
                .setDefaults(Notification.DEFAULT_ALL)
                .build();
        nm.notify((int) System.currentTimeMillis(), n);
    }

    private void recordHit(String body) {
        synchronized (recentHits) {
            recentHits.add(0, "[" + java.text.DateFormat.getTimeInstance().format(new java.util.Date()) + "] " + body);
            while (recentHits.size() > 50) recentHits.remove(recentHits.size() - 1);
        }
        appendLog(this, "webhook hit: " + (body.length() > 200 ? body.substring(0, 200) : body));
        // 经 Binder 推给所有已注册的 UI 进程
        final int n = callbacks.beginBroadcast();
        for (int i = 0; i < n; i++) {
            try { callbacks.getBroadcastItem(i).onHit(body); } catch (RemoteException ignored) {}
        }
        callbacks.finishBroadcast();
    }

    private void broadcastStatus() {
        final int n = callbacks.beginBroadcast();
        for (int i = 0; i < n; i++) {
            try { callbacks.getBroadcastItem(i).onStatusChanged(running && serve); } catch (RemoteException ignored) {}
        }
        callbacks.finishBroadcast();
    }

    // ---------------- frpc 托管 ----------------
    private void ensureFrpc() {
        if (frpcProc != null) {
            try {
                frpcProc.exitValue();
                frpcProc = null;
            } catch (IllegalThreadStateException e) {
                return;
            }
        }
        if (!FrpcDeployer.exists(this) && !FrpcDeployer.ensureBinary(this)) {
            appendLog(this, "frpc 二进制缺失，跳过启动");
            return;
        }
        File conf = ConfigStore.currentConfigFile(this);
        if (conf == null) {
            appendLog(this, "没有可用 frpc 配置，跳过启动");
            return;
        }
        try {
            File bin = FrpcDeployer.binaryFile(this);
            ProcessBuilder pb = new ProcessBuilder(bin.getAbsolutePath(), "-c", conf.getAbsolutePath());
            pb.redirectErrorStream(true);
            frpcProc = pb.start();
            appendLog(this, "frpc 已启动 pid=" + frpcProc);
            final Process p = frpcProc;
            new Thread(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String l;
                    while ((l = r.readLine()) != null) appendLog(WebhookService.this, "frpc: " + l);
                } catch (Exception ignored) {}
            }, "frpc-log").start();
        } catch (Exception e) {
            appendLog(this, "frpc 启动失败: " + e.getMessage());
        }
    }

    private void stopFrpc() {
        if (frpcProc != null) {
            frpcProc.destroy();
            frpcProc = null;
        }
    }

    // ---------------- 保活 ----------------
    private void scheduleSelf() {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = keepAlivePi();
        am.cancel(pi);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 60_000, pi);
        } else {
            am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 60_000, pi);
        }
    }

    private void scheduleSelfNow() {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = keepAlivePi();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 2000, pi);
        } else {
            am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 2000, pi);
        }
    }

    private PendingIntent keepAlivePi() {
        Intent i = new Intent(this, RestartReceiver.class);
        i.setAction(ACTION_KEEPALIVE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(this, 0, i, flags);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Webhook Info", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("webhook 命中与后台服务");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle("Webhook Info")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setPriority(Notification.PRIORITY_LOW);
        // 关键：后台拉起前台服务时要求"立即"提权，避免部分 ROM 把通知折叠/降级导致进程仍被判为 cached 而冻结
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return nb.build();
    }

    public static synchronized void appendLog(Context ctx, String line) {
        String msg = "[" + java.text.DateFormat.getTimeInstance().format(new java.util.Date()) + "] " + line;
        Log.d(TAG, msg);
        try {
            java.io.FileWriter fw = new java.io.FileWriter(new File(ctx.getFilesDir(), "service.log"), true);
            fw.write(msg + "\n");
            fw.close();
        } catch (Exception ignored) {}
    }
}
