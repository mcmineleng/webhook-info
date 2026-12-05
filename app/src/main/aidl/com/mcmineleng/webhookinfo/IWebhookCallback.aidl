// IWebhookCallback.aidl
package com.mcmineleng.webhookinfo;

// 后台进程 -> UI 进程的单向回调：webhook 命中时推送
interface IWebhookCallback {
    void onHit(String body);
    void onStatusChanged(boolean running);
}
