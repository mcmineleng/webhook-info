package com.mcmineleng.webhookinfo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        String a = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(a)
                || "android.intent.action.LOCKED_BOOT_COMPLETED".equals(a)) {
            startSvc(context);
        }
    }

    static void startSvc(Context ctx) {
        Intent i = new Intent(ctx, WebhookService.class);
        i.setAction(WebhookService.ACTION_START);
        try {
            ctx.startForegroundService(i);
        } catch (Exception e) {
            try { ctx.startService(i); } catch (Exception ignored) {}
        }
    }
}
