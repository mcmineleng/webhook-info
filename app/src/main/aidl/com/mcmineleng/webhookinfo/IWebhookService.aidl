// IWebhookService.aidl
package com.mcmineleng.webhookinfo;

import com.mcmineleng.webhookinfo.IWebhookCallback;

// UI 进程通过 Binder 与后台进程(:backend)通信的契约
interface IWebhookService {
    void startService2();
    void stopService2();
    boolean isRunning();

    int  getPort();
    void setPort(int port);
    String getPath();
    void setPath(String path);
    String getToken();
    void setToken(String token);

    // webhook 命中记录（最新在前）
    List<String> getRecentHits();

    // frpc 相关
    boolean isFrpcDeployed();
    boolean deployFrpc();
    boolean isFrpcRunning();
    String  getCurrentConfig();

    // 回调注册
    void registerCallback(IWebhookCallback cb);
    void unregisterCallback(IWebhookCallback cb);
}
