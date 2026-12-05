package com.mcmineleng.webhookinfo;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.MediaPlayer;
import android.net.wifi.WifiManager;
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
    private WifiManager.WifiLock wifiLock;
    private MediaPlayer silencePlayer;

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
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int lvl = WifiManager.WIFI_MODE_FULL_LOW_LATENCY;
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    lvl = 3; // WIFI_MODE_FULL_HIGH_PERF 常量值（API<29 用旧常量）
                }
                wifiLock = wm.createWifiLock(lvl, "webhookinfo::wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception e) {
            appendLog(this, "WifiLock 获取失败: " + e.getMessage());
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stopEverything();
            return START_NOT_STICKY;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, buildNotification("服务启动中…"),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, buildNotification("服务启动中…"));
        }
        running = true;

        if (ACTION_KEEPALIVE.equals(action)) {
            // 保活自检：只“重新确认”前台与监听，【绝不能 stopSelf】。
            // 之前这里 stopSelf(startId) 会把整个服务停掉 -> onDestroy -> stopForeground(true)
            // 撤掉前台通知 + 关闭 ServerSocket，导致每 60s 前台保护消失一次、进程被冻结/
            // 端口空响应。正确做法：重申前台通知（防被折叠降级）+ 确保监听在，服务持续存活。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotification("服务启动中…"),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, buildNotification("服务启动中…"));
            }
            ensureServer();
            ensureFrpc();
            ensureAntiFreeze();
            scheduleSelf();
            broadcastStatus();
            return START_STICKY;
        }
        ensureServer();
        ensureFrpc();
        ensureAntiFreeze();
        scheduleSelf();
        broadcastStatus();
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 划掉卡片后只排一个兜底 Alarm 由 RestartReceiver 单路拉起。
        // 【不再就地 startForegroundService】——否则会和 Alarm 路径并发，造成多实例
        // 同时抢绑 18080 -> "Address already in use" -> 僵尸前台服务(通知在、端口死)。
        scheduleSelfNow();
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
        stopSilenceAudio();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        broadcastStatus();
        stopForeground(true);
    }

    // ---------------- 防冻（抄 Termux sleepless：静音音频会话让系统不把进程判为可冻结） ----------------
    /**
     * 关键点：PARTIAL_WAKE_LOCK 只保证 CPU 不睡，但国产 ROM 的“智能冻结”(cgroup v2 freezer)
     * 会连前台服务一起冻。一个【活跃的音频播放会话】是系统判定“App 在做前台类工作”的强信号，
     * 可让进程免于被冻结 —— 这正是 termux-sleepless 循环播放静音 WAV 的原理。
     * 这里播放一段静音 PCM 并 setLooping，仅需 WAKE_LOCK 权限，复用现有 dataSync 前台服务，
     * 不额外声明 mediaPlayback 类型，规避 Android 14 后台起 media 服务的合规限制。
     */
    private void ensureAntiFreeze() {
        ensureWakeLock();
        ensureWifiLock();
        ensureSilenceAudio();
    }

    private void ensureWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(10 * 60 * 60 * 1000L);
        } catch (Exception ignored) {}
    }

    private void ensureWifiLock() {
        try {
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception ignored) {}
    }

    private void ensureSilenceAudio() {
        try {
            if (silencePlayer != null && silencePlayer.isPlaying()) return;
            File wav = new File(getFilesDir(), "silence.wav");
            if (!wav.exists() || wav.length() != 44 + 8000 * 2) writeSilenceWav(wav);
            if (silencePlayer != null) { try { silencePlayer.release(); } catch (Exception ignored) {} }
            silencePlayer = new MediaPlayer();
            silencePlayer.setLooping(true);
            silencePlayer.setVolume(0f, 0f);          // 双保险：即便解码异常也无声
            try {
                java.io.FileInputStream fis = new java.io.FileInputStream(wav);
                silencePlayer.setDataSource(fis.getFD());
                fis.close();
            } catch (Exception e) {
                silencePlayer.setDataSource(wav.getAbsolutePath());
            }
            silencePlayer.prepare();
            silencePlayer.start();
            appendLog(this, "静音防冻音频已启动");
        } catch (Exception e) {
            appendLog(this, "静音防冻音频启动失败: " + e.getMessage());
        }
    }

    private void stopSilenceAudio() {
        if (silencePlayer != null) {
            try { silencePlayer.stop(); } catch (Exception ignored) {}
            try { silencePlayer.release(); } catch (Exception ignored) {}
            silencePlayer = null;
        }
    }

    /** 生成 1 秒单声道 8000Hz 16bit PCM 静音 WAV（44 字节头 + 全 0 采样 = 数字静音） */
    private static void writeSilenceWav(File f) throws java.io.IOException {
        int sampleRate = 8000, channels = 1, bits = 16;
        int dataBytes = sampleRate * channels * (bits / 8); // 1 秒
        java.io.RandomAccessFile raf = new java.io.RandomAccessFile(f, "rw");
        raf.setLength(0);
        raf.write("RIFF".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        raf.write(le32(36 + dataBytes));
        raf.write("WAVE".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        raf.write("fmt ".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        raf.write(le32(16));                       // fmt chunk size
        raf.write(le16(1));                        // PCM
        raf.write(le16(channels));
        raf.write(le32(sampleRate));
        raf.write(le32(sampleRate * channels * (bits / 8))); // byte rate
        raf.write(le16(channels * (bits / 8)));    // block align
        raf.write(le16(bits));
        raf.write("data".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        raf.write(le32(dataBytes));
        raf.write(new byte[dataBytes]);            // 静音采样
        raf.close();
    }

    private static byte[] le32(int v) {
        return new byte[]{ (byte) v, (byte) (v >>> 8), (byte) (v >>> 16), (byte) (v >>> 24) };
    }

    private static byte[] le16(int v) {
        return new byte[]{ (byte) v, (byte) (v >>> 8) };
    }

    // ---------------- webhook 监听 ----------------
    /** 进程内单例守卫：保证全局只有一个 accept 循环在抢绑端口，杜绝多实例并发 bind。 */
    private static final Object SERVER_LOCK = new Object();

    // 代际计数：只有最新一代 accept 线程才允许 bind/handle，旧代线程醒来即自杀，杜绝多实例抢绑。
    private static int SERVER_GEN = 0;

    private void ensureServer() {
        synchronized (SERVER_LOCK) {
            final int port = ConfigStore.getPort(this);
            // 端到端探活：真的发一个 HTTP 请求、要拿到响应才算健康。
            // 不能用"TCP 能不能连上"——进程被冻住时内核仍会替 backlog 完成握手，会误判健康。
            if (acceptThread != null && acceptThread.isAlive()
                    && server != null && !server.isClosed()
                    && probeSelfHttp(port)) {
                return;
            }
            // 端口没在健康应答：升代 -> 旧代线程立刻退出；强制关掉旧 socket 释放端口，再起新代。
            SERVER_GEN++;
            final int gen = SERVER_GEN;
            appendLog(this, "端口未健康应答，重建 accept 循环(gen=" + gen + ")…");
            serve = false;
            if (server != null) { try { server.close(); } catch (Exception ignored) {} server = null; }
            if (acceptThread != null) acceptThread.interrupt();

            final int port2 = port;
            serve = true;
            acceptThread = new Thread(() -> runAcceptLoop(gen, port2), "webhook-accept-" + gen);
            acceptThread.setDaemon(true);
            acceptThread.start();
        }
    }

    /** 单代 accept 循环：绑端口 -> 收连接 -> 派发。被新一代取代或 serve=false 时退出。 */
    private void runAcceptLoop(int gen, int port) {
        boolean notifiedDown = false;
        while (serve && gen == SERVER_GEN) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new InetSocketAddress(port));
                if (gen != SERVER_GEN) { ss.close(); return; } // 已被新一代取代
                server = ss;
                updateForegroundText("服务运行中 · 端口 " + port + " 已监听");
                appendLog(this, "端口 " + port + " 监听成功(gen=" + gen + ")");
                notifiedDown = false;
                while (serve && gen == SERVER_GEN) {
                    final Socket c = ss.accept();
                    if (gen != SERVER_GEN) { c.close(); return; }
                    new Thread(() -> handleClient(c)).start();
                }
            } catch (Exception e) {
                if (gen != SERVER_GEN) return; // 旧代线程被关 socket 唤醒，静默退出
                // 端口占用/绑定失败：不刷屏——只在状态翻转时提示一次，退避后由外层重试。
                if (!notifiedDown) {
                    updateForegroundText("端口 " + port + " 被占用，重试中…");
                    appendLog(this, "监听端口 " + port + " 异常: " + e.getMessage());
                    notifiedDown = true;
                }
                try { Thread.sleep(2000); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt(); return;
                }
            } finally {
                if (ss != null) try { ss.close(); } catch (Exception ignored) {}
                if (server == ss) server = null;
            }
        }
    }

    /**
     * 端到端探活：自连 127.0.0.1:port 发一个最小 HTTP 请求，拿到任意响应字节才算活。
     * 关键区别：TCP 连得上 ≠ accept 线程在处理（进程被冻时内核会代答握手），
     * 必须验证"真的有应用层应答"，才不会被僵尸 socket 骗过。
     */
    private boolean probeSelfHttp(int port) {
        try (Socket probe = new Socket()) {
            probe.setSoTimeout(600);
            probe.connect(new InetSocketAddress("127.0.0.1", port), 400);
            OutputStream os = probe.getOutputStream();
            os.write("POST / HTTP/1.0\r\nContent-Length: 0\r\n\r\n".getBytes("ISO-8859-1"));
            os.flush();
            int r = probe.getInputStream().read(); // 读到任意字节即说明 accept 线程活着
            return r >= 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** 更新前台通知文案（服务已前台时才有效，异常吞掉不影响主流程）。 */
    private void updateForegroundText(String text) {
        try {
            Notification n = buildNotification(text);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, n);
        } catch (Exception ignored) {}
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
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 20_000, pi);
        } else {
            am.set(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + 20_000, pi);
        }
    }

    private void scheduleSelfNow() {
        AlarmManager am = (AlarmManager) getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = keepAlivePi();
        long at = System.currentTimeMillis() + 1500; // 单路兜底拉起，不与就地直拉抢绑
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } else {
            am.set(AlarmManager.RTC_WAKEUP, at, pi);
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
