package com.scanbridge.pda;

import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 把条码通过广播发送给接收方应用。
 *
 * action / extra 由 local.properties 的 scan.action / scan.extra 注入 BuildConfig，
 * 默认使用系统扫码服务的通用标准值。
 * 目标包名由 target.package 注入；未配置时为空，广播不限定接收方。
 */
public final class Bridge {

    private static final String TAG = "ScanBridge";
    public static final String ACTION_SCAN_CONTEXT = BuildConfig.SCAN_ACTION;
    public static final String EXTRA_SCAN_CONTEXT = BuildConfig.SCAN_EXTRA;

    private Bridge() {
    }

    public static void send(Context ctx, String raw) {
        if (raw == null) {
            return;
        }
        String code = raw.trim();
        if (code.length() == 0) {
            return;
        }

        Intent intent = new Intent(ACTION_SCAN_CONTEXT);
        String target = BuildConfig.TARGET_PACKAGE;
        if (target != null) {
            target = target.trim();
        }
        if (target != null && target.length() > 0) {
            intent.setPackage(target);
        }
        intent.putExtra(EXTRA_SCAN_CONTEXT, code);
        intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
        try {
            ctx.sendBroadcast(intent);
        } catch (Throwable t) {
            Log.w(TAG, "sendBroadcast failed: " + code, t);
        }
    }
}
