# Webhook Info

纯 Java 安卓 App：本地监听一个 HTTP 端口收 webhook，收到后发系统通知；同时内置并托管 frpc。

## 构建工具链

- **AGP 9.0.0** + **Gradle 9.1**（`gradle-wrapper.properties`）
- **JDK 17~21** 运行 Gradle（AGP 9 不支持 JDK 11；推荐 JDK 17）
- `compileSdk / targetSdk 36`，Java 17 源码级别

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64   # 或 JDK 21
./gradlew assembleRelease
```

> 若之前用 JDK 21 + 旧 AGP 8.1 报 `jlink / core-for-system-modules.jar`，
> 升级到本套 AGP 9 + Gradle 9.1 后已解决（Gradle 9 原生支持 JDK 21）。

## 架构（双进程 + Binder/AIDL）

跟微信那类 App 一样，后台任务放在**独立进程**：

- `:backend` 进程 —— `WebhookService`（前台服务）
  - `ServerSocket` 监听端口处理 webhook
  - 托管 frpc 子进程，挂了自动拉起
  - WakeLock + AlarmManager 自检保活，`onTaskRemoved` 划卡片自拉
  - 通过 AIDL `IWebhookService.Stub` 向外暴露 Binder
- 主进程（UI） —— `MainActivity`
  - `bindService` 拿到 `IWebhookService` 代理，所有启停/配置/命中记录走 **Binder IPC**
  - 命中记录用 `IWebhookCallback` 从后台进程**跨进程回调**推回 UI 刷新

AIDL 契约在 `app/src/main/aidl/com/mcmineleng/webhookinfo/`：
- `IWebhookService.aidl` —— UI 调后台
- `IWebhookCallback.aidl` —— 后台推 UI

UI **没有任何 XML 布局文件**，`MainActivity` 用纯 Java 代码构建整个界面，便于后期维护。

## 放 frpc 二进制

把 arm64 的 frpc 可执行文件重命名成 `libfrpc.so` 放到：

```
app/src/main/jniLibs/arm64-v8a/libfrpc.so
```

或兜底放到 `app/src/main/assets/frpc`（用原名）。`.gitignore` 不会忽略它们，可直接提交进仓库。

## 构建

```
./gradlew assembleDebug
```

产物在 `app/build/outputs/apk/debug/`。

## Webhook  HTTP 格式

```
POST /hook?token=xxx HTTP/1.1
Content-Type: application/json

{任意 body}
```

- 方法必须 POST（否则 405）
- 路径须精确匹配（否则 404）
- 设了 token 时须用 `?token=` 或 `X-Webhook-Token` 头校验（否则 401）
- 成功返回 `200 OK`，body 为 `OK`；命中后弹系统通知
