package com.scanbridge.pda;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.IBinder;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * 悬浮球 + 扫码悬浮窗的宿主。
 * 用 Service 持有 WindowManager 悬浮窗，不改变接收方应用的 Activity 生命周期。
 *
 * 扫码期间必须以前台服务（type=camera）身份运行：
 * Android 11+ 禁止后台应用使用相机，否则 Camera.open() 会直接抛
 * "Fail to connect to camera service"。前台服务带 camera 类型才被放行。
 */
public class OverlayService extends Service implements ScanPanel.Listener {

    private static final String TAG = "ScanBridge";
    public static final String ACTION_SCAN = "com.scanbridge.pda.ACTION_SCAN";

    private static final String CHANNEL_ID = "sb_camera";
    private static final int NOTIF_ID = 1001;
    private boolean fgsRunning = false;

    // 悬浮球位置（跟随用户拖拽，跨扫码、跨重启都保留）
    private static final String KEY_BALL_X = "ball_x";
    private static final String KEY_BALL_Y = "ball_y";

    private WindowManager wm;
    private TextView ball;
    private WindowManager.LayoutParams ballLp;
    private boolean ballAdded = false;
    private int density = 1;

    private ScanPanel panel;

    private DisplayManager displayManager;
    private DisplayManager.DisplayListener displayListener;
    private int lastRotation = -1;
    private long lastRotationAt = 0L;

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        DisplayMetrics dm = getResources().getDisplayMetrics();
        density = dm.densityDpi / DisplayMetrics.DENSITY_DEFAULT;
        if (density < 1) {
            density = 1;
        }
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);

        // 预热解码模型，避免第一次扫码等模型加载
        ScanPanel.warmUp(getApplicationContext());

        // 监听屏幕旋转：悬浮窗不是 Activity，收不到 onConfigurationChanged，
        // 必须自己监听 DisplayManager，否则转屏后相机预览方向不会更新。
        try {
            displayManager = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            displayListener = new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    if (panel == null || !panel.isShowing()) {
                        return;
                    }
                    // onDisplayChanged 不只代表旋转：亮度、密度、窗口叠加都可能触发。
                    // 必须判断"方向是否真的变了"，否则会不停重开相机，
                    // 表现就是预览卡顿 + 对焦反复重置变模糊（v1.6 的 bug）。
                    int rot = currentRotation();
                    if (rot < 0 || rot == lastRotation) {
                        return;
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastRotationAt < 500L) {
                        return;
                    }
                    lastRotation = rot;
                    lastRotationAt = now;
                    panel.onOrientationChanged();
                }
            };
            if (displayManager != null) {
                displayManager.registerDisplayListener(displayListener, null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "registerDisplayListener failed", t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!canDrawOverlays()) {
            Log.w(TAG, "no overlay permission");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_SCAN.equals(intent.getAction())) {
            showScan();
        } else {
            addBall();
        }
        return START_STICKY;
    }

    // ---------------- 悬浮球 ----------------

    private void addBall() {
        if (ballAdded || wm == null) {
            return;
        }
        ball = new TextView(this);
        ball.setText("扫");
        ball.setTextSize(20f);
        ball.setTextColor(0xFFFFFFFF);
        ball.setGravity(Gravity.CENTER);
        ball.setBackgroundResource(R.drawable.ball_bg);

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        ballLp = new WindowManager.LayoutParams(
                dp(58), dp(58), type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        ballLp.gravity = Gravity.TOP | Gravity.START;
        ballLp.x = dp(10);
        ballLp.y = dp(240);
        restoreBallPos();

        ball.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX, downRawY;
            private int startX, startY;
            private boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = e.getRawX();
                        downRawY = e.getRawY();
                        startX = ballLp.x;
                        startY = ballLp.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        int dx = (int) (e.getRawX() - downRawX);
                        int dy = (int) (e.getRawY() - downRawY);
                        if (Math.abs(dx) > dp(6) || Math.abs(dy) > dp(6)) {
                            moved = true;
                        }
                        ballLp.x = clampX(startX + dx);
                        ballLp.y = clampY(startY + dy);
                        if (ballAdded) {
                            try {
                                wm.updateViewLayout(ball, ballLp);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            saveBallPos();
                        } else {
                            showScan();
                        }
                        return true;
                    default:
                        return false;
                }
            }
        });

        try {
            wm.addView(ball, ballLp);
            ballAdded = true;
        } catch (Throwable t) {
            Log.e(TAG, "addBall failed", t);
        }
    }

    private void removeBall() {
        if (ballAdded && wm != null && ball != null) {
            try {
                wm.removeView(ball);
            } catch (Throwable ignored) {
            }
        }
        ballAdded = false;
        ball = null;
    }

    // ---------------- 扫码悬浮窗 ----------------

    /** Android 6.0 以下没有悬浮窗权限体系，按已授权处理。 */
    private boolean canDrawOverlays() {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
    }

    private boolean hasCamera() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void showScan() {
        if (!hasCamera()) {
            Log.w(TAG, "camera permission missing");
            return;
        }
        if (panel != null && panel.isShowing()) {
            panel.hide();
            return;
        }
        removeBall();
        lastRotation = currentRotation();
        lastRotationAt = System.currentTimeMillis();
        startCameraFgs();
        panel = new ScanPanel(this, wm, this);
        panel.show();
    }

    /**
     * 提升为前台服务（type=camera），否则 Android 11+ 会拒绝后台进程连相机，
     * Camera.open() 直接抛 "Fail to connect to camera service"。
     */
    private void startCameraFgs() {
        if (fgsRunning) {
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationManager nm =
                        (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                    NotificationChannel ch = new NotificationChannel(
                            CHANNEL_ID, "扫码中", NotificationManager.IMPORTANCE_LOW);
                    ch.setShowBadge(false);
                    nm.createNotificationChannel(ch);
                }
            }

            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(this, CHANNEL_ID);
            } else {
                b = new Notification.Builder(this);
            }
            b.setContentTitle("扫码输入桥")
                    .setContentText("正在使用相机扫码")
                    .setSmallIcon(android.R.drawable.ic_menu_camera)
                    .setOngoing(true);

            Notification n = b.build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA);
            } else {
                startForeground(NOTIF_ID, n);
            }
            fgsRunning = true;
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
        }
    }

    private void stopCameraFgs() {
        if (!fgsRunning) {
            return;
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        fgsRunning = false;
    }

    private int currentRotation() {
        try {
            if (wm != null && wm.getDefaultDisplay() != null) {
                return wm.getDefaultDisplay().getRotation();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    @Override
    public void onClosed() {
        stopCameraFgs();
        if (!canDrawOverlays()) {
            return;
        }
        // 回到悬浮球状态
        addBall();
    }

    private int dp(int v) {
        return (int) (v * density + 0.5f);
    }

    private int ballSize() {
        return dp(58);
    }

    private int clampX(int x) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int max = dm.widthPixels - ballSize();
        if (max < 0) {
            max = 0;
        }
        return x < 0 ? 0 : (x > max ? max : x);
    }

    private int clampY(int y) {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int max = dm.heightPixels - ballSize();
        if (max < 0) {
            max = 0;
        }
        return y < 0 ? 0 : (y > max ? max : y);
    }

    /** 恢复用户上次拖到的位置；首次使用时用默认位置。 */
    private void restoreBallPos() {
        if (ballLp == null) {
            return;
        }
        try {
            SharedPreferences sp = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
            ballLp.x = clampX(sp.getInt(KEY_BALL_X, ballLp.x));
            ballLp.y = clampY(sp.getInt(KEY_BALL_Y, ballLp.y));
        } catch (Throwable ignored) {
        }
    }

    /** 拖动结束后保存位置，并夹回屏幕内，避免拖出边界后找不回来。 */
    private void saveBallPos() {
        if (ballLp == null) {
            return;
        }
        try {
            ballLp.x = clampX(ballLp.x);
            ballLp.y = clampY(ballLp.y);
            if (ballAdded && ball != null && wm != null) {
                wm.updateViewLayout(ball, ballLp);
            }
            getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_BALL_X, ballLp.x)
                    .putInt(KEY_BALL_Y, ballLp.y)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        stopCameraFgs();
        // 进程级共享的 ML Kit 扫描器在这里统一释放
        ScanPanel.closeSharedScanner();
        if (displayManager != null && displayListener != null) {
            try {
                displayManager.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) {
            }
        }
        if (panel != null) {
            panel.hide();
            panel = null;
        }
        removeBall();
        super.onDestroy();
    }
}
