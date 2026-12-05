package com.mcmineleng.webhookinfo;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.util.List;

/**
 * 主界面：全部用 Java 代码构建，不依赖任何 XML 布局文件。
 * 通过 bindService 绑定后台进程(:backend)的 WebhookService，拿到 IWebhookService 的 Binder 代理后
 * 所有启停/配置/命中记录都走 Binder IPC；命中通过 IWebhookCallback 从后台推回这里刷新 UI。
 */
public class MainActivity extends AppCompatActivity {

    private TextView tvStatus, tvHits, tvIp, tvFrpcInfo;
    private EditText etPort, etPath, etToken, etName, etBody;
    private Spinner spType, spCfg;
    private Button btnToggle, btnDeploy;
    private ArrayAdapter<String> cfgAdapter;
    private final java.util.ArrayList<String> cfgNames = new java.util.ArrayList<>();
    private final java.util.ArrayList<String> cfgIds = new java.util.ArrayList<>();

    private IWebhookService svc;      // Binder 代理（跨进程）
    private boolean bound = false;

    // UI 进程的回调存根，注册到后台进程
    private final IWebhookCallback.Stub callback = new IWebhookCallback.Stub() {
        @Override public void onHit(String body) {
            runOnUiThread(() -> refreshHits());
        }
        @Override public void onStatusChanged(boolean running) {
            runOnUiThread(() -> {
                tvStatus.setText(running ? "服务：运行中" : "服务：未运行");
                btnToggle.setText(running ? "停止 Webhook" : "启动 Webhook");
            });
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            svc = IWebhookService.Stub.asInterface(binder);
            bound = true;
            try { svc.registerCallback(callback); } catch (RemoteException ignored) {}
            syncFromBackend();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            svc = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        askNotifyPermission();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(16), dp(16), dp(16));

        TextView title = new TextView(this);
        title.setText("Webhook Info");
        title.setTextSize(22);
        title.setPadding(0, 0, 0, dp(12));
        root.addView(title);

        final LinearLayout pageWebhook = buildWebhookPage();
        final LinearLayout pageFrpc = buildFrpcPage();

        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        Button tab1 = new Button(this);
        tab1.setText("Webhook");
        Button tab2 = new Button(this);
        tab2.setText("FRPC 配置");
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tab1.setLayoutParams(tp);
        tab2.setLayoutParams(tp);
        tabs.addView(tab1);
        tabs.addView(tab2);
        root.addView(tabs);

        final ScrollView scroller = new ScrollView(this);
        final LinearLayout pages = new LinearLayout(this);
        pages.setOrientation(LinearLayout.VERTICAL);
        pages.addView(pageWebhook);
        pages.addView(pageFrpc);
        scroller.addView(pages);
        root.addView(scroller);

        tab1.setOnClickListener(v -> {
            pageWebhook.setVisibility(View.VISIBLE);
            pageFrpc.setVisibility(View.GONE);
        });
        tab2.setOnClickListener(v -> {
            pageFrpc.setVisibility(View.VISIBLE);
            pageWebhook.setVisibility(View.GONE);
            reloadCfgList();
        });
        pageFrpc.setVisibility(View.GONE);

        setContentView(root);
        tvIp.setText("本机 IP: " + localIp());
    }

    @Override
    protected void onStart() {
        super.onStart();
        bindBackend();
    }

    @Override
    protected void onStop() {
        // 关键：切后台时【不解绑】。AOSP 缓存冻结机制规定：客户端 unbindService 后，
        // 服务端(:backend)进程就可能进入 cached 并被冻结（线程停摆、不给 CPU），
        // 表现为监听 socket 还在、TCP 能握手、但 accept 不跑，curl 连上却永不返回。
        // 保持绑定 + 前台服务通知，才能让 :backend 在后台继续拿到 CPU。
        // 只注销 UI 回调，避免后台还往已停止的界面刷新。
        if (bound && svc != null) {
            try { svc.unregisterCallback(callback); } catch (RemoteException ignored) {}
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        // 真正销毁时才解绑
        if (bound && svc != null) {
            try { svc.unregisterCallback(callback); } catch (RemoteException ignored) {}
        }
        try { unbindService(conn); } catch (Exception ignored) {}
        bound = false;
        svc = null;
        super.onDestroy();
    }

    /** 绑定后台进程的服务，若未运行则先 start 起来再 bind */
    private void bindBackend() {
        Intent i = new Intent();
        i.setComponent(new ComponentName(this, WebhookService.class));
        try { startForegroundService(i); } catch (Exception e) { try { startService(i); } catch (Exception ignored) {} }
        bindService(i, conn, Context.BIND_AUTO_CREATE);
    }

    /** 从后台拉一次当前状态回填 UI */
    private void syncFromBackend() {
        if (!bound || svc == null) return;
        try {
            etPort.setText(String.valueOf(svc.getPort()));
            etPath.setText(svc.getPath());
            etToken.setText(svc.getToken());
            boolean running = svc.isRunning();
            tvStatus.setText(running ? "服务：运行中" : "服务：未运行");
            btnToggle.setText(running ? "停止 Webhook" : "启动 Webhook");
            refreshHits();
            updateFrpcInfo();
        } catch (RemoteException e) {
            toast("与后台进程通信失败");
        }
    }

    // ---------------- 第 1 页：Webhook ----------------
    private LinearLayout buildWebhookPage() {
        LinearLayout p = card();

        etPort = new EditText(this);
        etPort.setHint("端口 (默认 18080)");
        etPort.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        p.addView(labeled("监听端口", etPort));

        etPath = new EditText(this);
        etPath.setHint("/hook");
        p.addView(labeled("路径", etPath));

        etToken = new EditText(this);
        etToken.setHint("可留空");
        p.addView(labeled("Token", etToken));

        tvIp = new TextView(this);
        tvIp.setText("本机 IP: -");
        p.addView(tvIp);

        tvStatus = new TextView(this);
        tvStatus.setText("服务：未运行");
        p.addView(tvStatus);

        btnToggle = new Button(this);
        btnToggle.setText("启动 Webhook");
        btnToggle.setOnClickListener(v -> toggleService());
        p.addView(btnToggle);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        Button bIgnore = new Button(this);
        bIgnore.setText("忽略电池优化");
        bIgnore.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bIgnore.setOnClickListener(v -> openIgnoreBattery());
        Button bNotif = new Button(this);
        bNotif.setText("通知权限");
        bNotif.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bNotif.setOnClickListener(v -> openNotifSettings());
        btns.addView(bIgnore);
        btns.addView(bNotif);
        p.addView(btns);

        TextView hitTitle = new TextView(this);
        hitTitle.setText("最近命中记录");
        hitTitle.setPadding(0, dp(12), 0, dp(4));
        p.addView(hitTitle);
        tvHits = new TextView(this);
        tvHits.setText("(暂无)");
        tvHits.setTextIsSelectable(true);
        p.addView(tvHits);

        return p;
    }

    private void toggleService() {
        int port = 18080;
        try { port = Integer.parseInt(etPort.getText().toString().trim()); } catch (Exception ignored) {}
        String path = etPath.getText().toString().trim();
        if (path.isEmpty()) path = "/hook";
        String token = etToken.getText().toString().trim();

        if (!bound || svc == null) {
            toast("尚未连接后台进程，稍候再试");
            bindBackend();
            return;
        }
        try {
            // 先把配置写进后台进程
            svc.setPort(port);
            svc.setPath(path);
            svc.setToken(token);
            boolean running = svc.isRunning();
            if (running) {
                svc.stopService2();
                tvStatus.setText("服务：停止中");
                btnToggle.setText("启动 Webhook");
            } else {
                svc.startService2();
                tvStatus.setText("服务：启动中…");
                btnToggle.setText("停止 Webhook");
            }
        } catch (RemoteException e) {
            toast("调用后台进程失败");
        }
    }

    private void refreshHits() {
        if (tvHits == null) return;
        if (bound && svc != null) {
            try {
                List<String> hits = svc.getRecentHits();
                if (hits == null || hits.isEmpty()) {
                    tvHits.setText("(暂无)");
                } else {
                    tvHits.setText(TextUtils.join("\n", hits));
                }
                boolean running = svc.isRunning();
                tvStatus.setText(running ? "服务：运行中" : "服务：未运行");
                btnToggle.setText(running ? "停止 Webhook" : "启动 Webhook");
                return;
            } catch (RemoteException ignored) {}
        }
        tvHits.setText("(未连接后台)");
    }

    // ---------------- 第 2 页：FRPC 配置 ----------------
    private LinearLayout buildFrpcPage() {
        LinearLayout p = card();

        etName = new EditText(this);
        etName.setHint("配置名称");
        p.addView(labeled("名称", etName));

        spType = new Spinner(this);
        spType.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item,
                new String[]{ConfigStore.TYPE_TOML, ConfigStore.TYPE_INI}));
        p.addView(labeled("类型", spType));

        etBody = new EditText(this);
        etBody.setHint("粘贴 frpc 的 toml / ini 原文…");
        etBody.setMinLines(8);
        etBody.setGravity(Gravity.TOP | Gravity.START);
        etBody.setInputType(android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        p.addView(labeled("配置内容", etBody));

        LinearLayout saveRow = new LinearLayout(this);
        saveRow.setOrientation(LinearLayout.HORIZONTAL);
        Button bSave = new Button(this);
        bSave.setText("保存配置");
        bSave.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bSave.setOnClickListener(v -> saveCurrentCfg());
        Button bNew = new Button(this);
        bNew.setText("新建空白");
        bNew.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bNew.setOnClickListener(v -> {
            etName.setText("");
            etBody.setText("");
            spType.setSelection(0);
        });
        saveRow.addView(bSave);
        saveRow.addView(bNew);
        p.addView(saveRow);

        spCfg = new Spinner(this);
        cfgAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, cfgNames);
        spCfg.setAdapter(cfgAdapter);
        spCfg.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override public void onNothingSelected(android.widget.AdapterView<?> a) {}
            @Override public void onItemSelected(android.widget.AdapterView<?> a, View v, int pos, long id) {
                if (pos >= 0 && pos < cfgIds.size()) loadCfg(cfgIds.get(pos));
            }
        });
        p.addView(labeled("已存配置", spCfg));

        LinearLayout cfgRow = new LinearLayout(this);
        cfgRow.setOrientation(LinearLayout.HORIZONTAL);
        Button bUse = new Button(this);
        bUse.setText("设为当前");
        bUse.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bUse.setOnClickListener(v -> {
            int pos = spCfg.getSelectedItemPosition();
            if (pos >= 0 && pos < cfgIds.size()) {
                ConfigStore.setCurrent(this, cfgIds.get(pos));
                toast("已切换当前配置，重启服务后生效");
                updateFrpcInfo();
            }
        });
        Button bDel = new Button(this);
        bDel.setText("删除");
        bDel.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        bDel.setOnClickListener(v -> {
            int pos = spCfg.getSelectedItemPosition();
            if (pos >= 0 && pos < cfgIds.size()) {
                ConfigStore.delete(this, cfgIds.get(pos));
                reloadCfgList();
                toast("已删除");
            }
        });
        cfgRow.addView(bUse);
        cfgRow.addView(bDel);
        p.addView(cfgRow);

        tvFrpcInfo = new TextView(this);
        tvFrpcInfo.setText("frpc: 查询中…");
        p.addView(tvFrpcInfo);

        btnDeploy = new Button(this);
        btnDeploy.setText("部署 frpc 二进制");
        btnDeploy.setOnClickListener(v -> {
            if (!bound || svc == null) { toast("未连接后台进程"); return; }
            try {
                boolean ok = svc.deployFrpc();
                updateFrpcInfo();
                toast(ok ? "部署成功" : "部署失败：assets/frpc 或 jniLibs 里没有二进制");
            } catch (RemoteException e) { toast("调用后台进程失败"); }
        });
        p.addView(btnDeploy);

        Button btnFrpcToggle = new Button(this);
        btnFrpcToggle.setText("启动 frpc（随服务）");
        btnFrpcToggle.setOnClickListener(v -> {
            if (!bound || svc == null) { toast("未连接后台进程"); return; }
            try {
                svc.startService2(); // frpc 由后台服务托管并自动拉起
                toast("服务已启动，frpc 将由后台进程托管");
            } catch (RemoteException e) { toast("调用后台进程失败"); }
        });
        p.addView(btnFrpcToggle);

        return p;
    }

    private void saveCurrentCfg() {
        String name = etName.getText().toString().trim();
        String body = etBody.getText().toString();
        String type = (String) spType.getSelectedItem();
        if (body.trim().isEmpty()) {
            toast("配置内容为空");
            return;
        }
        int pos = spCfg.getSelectedItemPosition();
        String id = (pos >= 0 && pos < cfgIds.size()) ? cfgIds.get(pos) : null;
        ConfigStore.save(this, id, name, type, body);
        reloadCfgList();
        toast("已保存");
    }

    private void loadCfg(String id) {
        List<ConfigStore.Cfg> all = ConfigStore.list(this);
        for (ConfigStore.Cfg c : all) {
            if (c.id.equals(id)) {
                etName.setText(c.name);
                etBody.setText(c.body);
                spType.setSelection(c.type.equals(ConfigStore.TYPE_INI) ? 1 : 0);
                break;
            }
        }
    }

    private void reloadCfgList() {
        cfgNames.clear();
        cfgIds.clear();
        List<ConfigStore.Cfg> all = ConfigStore.list(this);
        String cur = (bound && svc != null) ? "" : "";
        try { if (bound && svc != null) cur = svc.getCurrentConfig(); } catch (RemoteException ignored) {}
        for (ConfigStore.Cfg c : all) {
            cfgIds.add(c.id);
            cfgNames.add(c.name + (c.id.equals(cur) ? "（当前）" : ""));
        }
        if (cfgAdapter != null) cfgAdapter.notifyDataSetChanged();
        updateFrpcInfo();
    }

    private void updateFrpcInfo() {
        if (tvFrpcInfo == null) return;
        boolean deployed = false;
        String cur = "";
        if (bound && svc != null) {
            try {
                deployed = svc.isFrpcDeployed();
                cur = svc.getCurrentConfig();
            } catch (RemoteException ignored) {}
        } else {
            deployed = FrpcDeployer.exists(this);
        }
        tvFrpcInfo.setText("frpc: " + (deployed ? "已部署" : "未部署")
                + "\n当前配置: " + (cur == null || cur.isEmpty() ? "无" : cur));
    }

    // ---------------- 权限入口 ----------------
    private void askNotifyPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
            }
        }
    }

    private void openIgnoreBattery() {
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Exception ignored) { toast("无法打开电池优化设置"); }
        }
    }

    private void openNotifSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(i);
        } catch (Exception e) {
            toast("无法打开通知设置");
        }
    }

    // ---------------- 工具 ----------------
    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(0, dp(8), 0, dp(8));
        return l;
    }

    private LinearLayout labeled(String label, View field) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(12);
        t.setPadding(0, dp(8), 0, dp(2));
        l.addView(t);
        l.addView(field);
        return l;
    }

    private String localIp() {
        try {
            java.util.Enumeration<java.net.NetworkInterface> en = java.net.NetworkInterface.getNetworkInterfaces();
            while (en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                java.util.Enumeration<java.net.InetAddress> ia = ni.getInetAddresses();
                while (ia.hasMoreElements()) {
                    java.net.InetAddress a = ia.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "-";
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
