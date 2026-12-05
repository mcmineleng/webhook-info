package com.mcmineleng.webhookinfo;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * frpc 二进制部署。
 *  - 优先从 APK 的 native lib 目录读取 libfrpc.so（jniLibs 里放的真实 arm64 frpc）
 *  - 兜底从 assets/frpc 读取（原名 frpc，不改后缀，方便直接塞二进制）
 *  - 复制到 getCodeCacheDir()/frpc 并加可执行位（codeCacheDir 无 noexec 限制）
 */
public final class FrpcDeployer {

    public static final String BIN_NAME = "frpc";
    public static final String SO_NAME = "libfrpc.so";

    private FrpcDeployer() {}

    public static File binaryFile(Context ctx) {
        return new File(ctx.getCodeCacheDir(), BIN_NAME);
    }

    public static boolean exists(Context ctx) {
        File f = binaryFile(Context);
        return f.exists() && f.length() > 0;
    }

    public static synchronized boolean ensureBinary(Context ctx) {
        try {
            File out = binaryFile(Context);
            if (out.exists() && out.length() > 0) {
                if (!out.canExecute()) out.setExecutable(true, false);
                return true;
            }
            // 1) native lib 目录（jniLibs/arm64-v8a/libfrpc.so）
            File nativeLib = new File(ctx.getApplicationInfo().nativeLibraryDir, SO_NAME);
            if (nativeLib.exists() && nativeLib.length() > 0) {
                if (copy(nativeLib, out)) {
                    out.setExecutable(true, false);
                    WebhookService.appendLog(ctx, "frpc 已从 nativeLibraryDir 部署: " + out.getAbsolutePath());
                    return true;
                }
            }
            // 2) 兜底 assets/frpc
            try (InputStream is = ctx.getAssets().open(BIN_NAME)) {
                File tmp = new File(ctx.getCacheDir(), BIN_NAME + ".part");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                }
                if (!tmp.renameTo(out)) {
                    copy(tmp, out);
                    tmp.delete();
                }
                out.setExecutable(true, false);
                WebhookService.appendLog(ctx, "frpc 已从 assets 部署: " + out.getAbsolutePath());
                return true;
            } catch (Exception ignored) {
                // assets 没有，继续
            }
            return false;
        } catch (Throwable t) {
            WebhookService.appendLog(ctx, "frpc 部署失败: " + t.getMessage());
            return false;
        }
    }

    private static boolean copy(File src, File dst) {
        try (FileInputStream fis = new FileInputStream(src);
             FileOutputStream fos = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
            return dst.length() > 0;
        } catch (Exception e) {
            return false;
        }
    }
}
