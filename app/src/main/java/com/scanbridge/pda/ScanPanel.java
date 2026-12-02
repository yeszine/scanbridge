package com.scanbridge.pda;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.Camera;
import android.media.AudioManager;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 全屏扫码悬浮窗（ML Kit 解码引擎）。
 *
 * 两个硬性约束（都是踩坑换来的）：
 *
 * 1) 必须是 WindowManager 悬浮窗，不能是 Activity。
 *    目标系统在 onPause 里会清空扫码回调，此时发出的广播会被静默丢弃。
 *
 * 2) 相机所有操作必须在独立 HandlerThread 上串行执行。
 *    主线程里 release 会卡死相机 HAL，之后 open 永久阻塞，表现为 App 假死。
 *
 * 解码：ML Kit 的 Barcode Scanning。模型自带旋转与畸变容忍，
 * 不再需要"梯度算角度 + 多角度盲扫"那一整套手写管线。
 */
public class ScanPanel implements SurfaceHolder.Callback, Camera.PreviewCallback {

    private static final String TAG = "ScanBridge";

    public interface Listener {
        void onClosed();
    }

    // ---- 共享的 ML Kit 扫描器 ----
    // 每次点悬浮球都重新创建 client 会重新加载模型（几百毫秒），
    // 这里做成静态缓存，整个进程只建一次，扫完不清。
    private static BarcodeScanner sharedScanner;
    private static int sharedFormatKey = -1;

    public static void closeSharedScanner() {
        if (sharedScanner != null) {
            try {
                sharedScanner.close();
            } catch (Throwable ignored) {
            }
            sharedScanner = null;
        }
        sharedFormatKey = -1;
    }

    private final Context ctx;
    private final WindowManager wm;
    private final Listener listener;

    // ---- UI ----
    private FrameLayout root;
    private SurfaceView surface;
    private TextView hint;
    private Button btnTorch;
    private WindowManager.LayoutParams wlp;
    private boolean added = false;

    // ---- 线程 ----
    private HandlerThread camThread;
    private Handler camH;
    private HandlerThread decThread;
    private Handler decH;
    private final Handler ui = new Handler(Looper.getMainLooper());

    // ---- 相机 ----
    private Camera camera;
    private final int cameraId = 0;
    private int displayRotation = 90;
    private int previewW = 0;
    private int previewH = 0;
    private boolean previewing = false;
    private boolean torchOn = false;

    // ---- 解码 ----
    /** 单帧解码上限，超时说明解码线程卡住，必须复位 decBusy 才能继续扫。 */
    private static final long DECODE_TIMEOUT_MS = 3000L;
    private volatile boolean decBusy = false;
    private volatile boolean closing = false;
    private boolean hidden = false;
    private byte[] frameBuf;
    private volatile int decFrameW = 0;
    private volatile int decFrameH = 0;
    private volatile long ewmaDecodeMs = 0L;

    // ---- 设置 ----
    private int formatsPreset = MainActivity.FMT_STD;
    private boolean qrEnabled = false;
    private boolean autoTorchEnabled = false;
    private boolean ignoreRotation = true;
    private boolean torchSuppressed = false;
    private boolean continuous = false;
    private boolean strictMode = false;

    // ---- 表决 ----
    private final HashMap<String, Integer> votes = new HashMap<String, Integer>();
    private long sessionStart = 0L;
    private int sessionTotal = 0;
    private boolean voting = true;
    private String lastSentCode = null;
    private long lastSentTime = 0L;
    private volatile long goneSince = 0L;
    private int sentCount = 0;

    // ---- 看门狗 ----
    private volatile int frameCount = 0;
    private int recoverCount = 0;
    private volatile boolean hintReady = false;

    // ---- 亮度 / 补光 ----
    private int frameMean = -1;
    private long lastBrightnessAt = 0L;

    private ToneGenerator tone;
    private Vibrator vibrator;
    private int density = 1;

    private final Runnable decodeTask = new Runnable() {
        @Override
        public void run() {
            try {
                if (!closing) {
                    decodeFrame();
                }
            } catch (Throwable t) {
                Log.w(TAG, "decode", t);
            } finally {
                decBusy = false;
            }
        }
    };

    /** 没有连续对焦模式时（退化成 AUTO），定期触发一次对焦，避免停在模糊处。 */
    private final Runnable focusTick = new Runnable() {
        @Override
        public void run() {
            if (closing || camera == null || !previewing) {
                return;
            }
            try {
                String mode = camera.getParameters().getFocusMode();
                if (Camera.Parameters.FOCUS_MODE_AUTO.equals(mode)
                        || Camera.Parameters.FOCUS_MODE_MACRO.equals(mode)) {
                    camera.autoFocus(null);
                }
            } catch (Throwable ignored) {
            }
            if (camH != null) {
                camH.postDelayed(this, 1500L);
            }
        }
    };

    public ScanPanel(Context ctx, WindowManager wm, Listener listener) {
        this.ctx = ctx;
        this.wm = wm;
        this.listener = listener;

        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        density = dm.densityDpi / DisplayMetrics.DENSITY_DEFAULT;
        if (density < 1) {
            density = 1;
        }

        try {
            android.content.SharedPreferences sp =
                    ctx.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
            formatsPreset = sp.getInt(MainActivity.KEY_FORMATS, MainActivity.FMT_STD);
            ignoreRotation = sp.getBoolean(MainActivity.KEY_IGNORE_ROTATION, true);
            autoTorchEnabled = sp.getBoolean(MainActivity.KEY_AUTO_TORCH, false);
            strictMode = sp.getBoolean(MainActivity.KEY_STRICT, false);
        } catch (Throwable ignored) {
        }

        try {
            vibrator = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
        } catch (Throwable ignored) {
        }

        camThread = new HandlerThread("sao-camera");
        camThread.start();
        camH = new Handler(camThread.getLooper());

        decThread = new HandlerThread("sao-decode");
        decThread.start();
        decH = new Handler(decThread.getLooper());
    }

    private int dp(int v) {
        return (int) (v * density + 0.5f);
    }

    public boolean isShowing() {
        return added && !hidden;
    }

    // ================= 显示 / 隐藏 =================

    public void show() {
        if (added) {
            return;
        }
        closing = false;
        hidden = false;
        votes.clear();
        sessionTotal = 0;
        sessionStart = 0L;
        voting = true;
        ewmaDecodeMs = 0L;
        frameMean = -1;
        lastBrightnessAt = 0L;
        torchSuppressed = false;
        frameCount = 0;
        recoverCount = 0;
        hintReady = false;
        decBusy = false;

        // ① 先把相机打开（纯 open，不需要 Surface），与后面的界面构建并行
        prewarmCamera();

        // ② ToneGenerator 构造在部分机型上要一两百毫秒，丢到后台线程，别卡主线程
        if (decH != null) {
            decH.post(new Runnable() {
                @Override
                public void run() {
                    if (tone == null) {
                        try {
                            tone = new ToneGenerator(AudioManager.STREAM_MUSIC, 90);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            });
        }

        root = new FrameLayout(ctx) {
            @Override
            public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                    if (event.getAction() == KeyEvent.ACTION_UP) {
                        hide();
                    }
                    return true;
                }
                return super.dispatchKeyEvent(event);
            }
        };
        root.setBackgroundColor(Color.rgb(18, 20, 24));
        root.setClickable(true);
        root.setFocusableInTouchMode(true);

        surface = new SurfaceView(ctx);
        try {
            surface.setZOrderMediaOverlay(true);
        } catch (Throwable ignored) {
        }
        root.addView(surface, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        root.addView(new ViewfinderView(ctx), new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        hint = new TextView(ctx);
        hint.setText("正在启动相机…");
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(15f);
        hint.setShadowLayer(3f, 1f, 1f, Color.BLACK);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        hp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        hp.topMargin = dp(48);
        root.addView(hint, hp);

        LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        bp.gravity = Gravity.BOTTOM;
        bp.bottomMargin = dp(26);
        bp.leftMargin = dp(10);
        bp.rightMargin = dp(10);

        btnTorch = makeBtn("开灯");
        btnTorch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                postToggleTorch();
            }
        });

        Button btnCont = makeBtn("连扫:关");
        btnCont.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                continuous = !continuous;
                btnCont.setText(continuous ? "连扫:开" : "连扫:关");
                hint.setText(continuous ? "连续扫描：开（同码需离开画面才会再次计数）" : "对准条码");
            }
        });

        Button btnQr = makeBtn("仅一维码");
        btnQr.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                qrEnabled = !qrEnabled;
                btnQr.setText(qrEnabled ? "含二维码" : "仅一维码");
                hint.setText(qrEnabled ? "已开启二维码识别" : "仅识别一维条码");
            }
        });

        Button btnClose = makeBtn("关闭");
        btnClose.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                hide();
            }
        });

        addBarChild(bar, btnTorch, 0);
        addBarChild(bar, btnCont, 6);
        addBarChild(bar, btnQr, 6);
        addBarChild(bar, btnClose, 6);
        root.addView(bar, bp);

        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        wlp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                type,
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                PixelFormat.TRANSLUCENT);
        wlp.gravity = Gravity.TOP | Gravity.START;

        try {
            wm.addView(root, wlp);
            added = true;
        } catch (Throwable t) {
            Log.e(TAG, "add overlay failed", t);
            root = null;
            return;
        }

        // 抢焦点并收起目标系统残留的软键盘
        try {
            root.requestFocus();
            InputMethodManager imm = (InputMethodManager)
                    ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(root.getWindowToken(), 0);
            }
        } catch (Throwable ignored) {
        }

        surface.getHolder().addCallback(this);

        // 看门狗：2.5 秒没收到任何预览帧就自动重启相机
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                checkPreviewAlive();
            }
        }, 2500L);

        // 安全阀：5 分钟无操作自动退出
        ui.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!hidden) {
                    Log.w(TAG, "auto close by timeout");
                    hide();
                }
            }
        }, 5 * 60 * 1000L);
    }

    private Button makeBtn(String text) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setTextSize(12f);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(4), dp(6), dp(4), dp(6));
        return b;
    }

    private void addBarChild(LinearLayout bar, View v, int leftMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(leftMarginDp);
        bar.addView(v, lp);
    }

    public void hide() {
        synchronized (this) {
            if (hidden) {
                return;
            }
            hidden = true;
        }
        closing = true;

        final java.util.concurrent.CountDownLatch released =
                new java.util.concurrent.CountDownLatch(1);
        if (camH != null) {
            camH.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        releaseCameraLocked();
                    } finally {
                        released.countDown();
                    }
                }
            });
            camH.post(new Runnable() {
                @Override
                public void run() {
                    if (camThread != null) {
                        camThread.quitSafely();
                    }
                }
            });
        } else {
            released.countDown();
        }
        if (decH != null) {
            decH.post(new Runnable() {
                @Override
                public void run() {
                    if (decThread != null) {
                        decThread.quitSafely();
                    }
                }
            });
        }

        // 等相机真正释放，避免下次点开时 Camera.open 撞上"设备被占用"
        try {
            released.await(350L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Throwable ignored) {
        }

        if (surface != null) {
            try {
                surface.getHolder().removeCallback(this);
            } catch (Throwable ignored) {
            }
        }

        if (added && wm != null && root != null) {
            try {
                wm.removeView(root);
            } catch (Throwable ignored) {
            }
        }
        added = false;
        root = null;
        surface = null;

        if (tone != null) {
            try {
                tone.release();
            } catch (Throwable ignored) {
            }
            tone = null;
        }

        if (listener != null) {
            listener.onClosed();
        }
    }

    /** 屏幕方向变化：重算相机显示方向并重启预览。默认忽略（见设置项）。 */
    public void onOrientationChanged() {
        if (!added || hidden || ignoreRotation) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (nowMs - restartWindowStart > 8000L) {
            restartWindowStart = nowMs;
            restartCount = 0;
        }
        if (restartCount >= 4) {
            Log.w(TAG, "too many camera restarts, skip");
            return;
        }
        restartCount++;
        restartCamera();
    }

    private long restartWindowStart = 0L;
    private int restartCount = 0;

    // ================= Surface 回调（主线程） =================

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        final SurfaceHolder h = holder;
        if (camH == null) {
            return;
        }
        camH.post(new Runnable() {
            @Override
            public void run() {
                openCameraLocked(h);
            }
        });
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (camH == null) {
            return;
        }
        camH.post(new Runnable() {
            @Override
            public void run() {
                startPreviewLocked();
            }
        });
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        if (camH == null) {
            return;
        }
        camH.post(new Runnable() {
            @Override
            public void run() {
                releaseCameraLocked();
            }
        });
    }

    // ================= 相机（全部在 camThread 上） =================

    private void openCameraLocked() {
        openCameraLocked(null);
    }

    /**
     * 预热相机：点悬浮球的一瞬间就把 open() 发出去，和界面构建、Surface 创建并行。
     * open() 本身不需要 Surface，所以可以提前做 —— 这是缩短"黑屏"时间的关键。
     */
    private void prewarmCamera() {
        if (camH == null) {
            return;
        }
        camH.post(new Runnable() {
            @Override
            public void run() {
                if (closing || camera != null) {
                    return;
                }
                openCameraInternal();
            }
        });
    }

    /** 真正打开相机并设定显示方向。返回是否成功。 */
    private boolean openCameraInternal() {
        // 上一次的 release 是异步的，紧接着再开可能撞上"设备被占用"，这里退避重试
        Camera opened = null;
        Throwable lastError = null;
        long[] backoff = new long[]{200L, 400L, 800L, 1200L};
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                opened = Camera.open(cameraId);
                if (opened != null) {
                    break;
                }
                lastError = new RuntimeException("Camera.open returned null");
            } catch (Throwable t) {
                lastError = t;
                Log.w(TAG, "Camera.open attempt " + attempt + " failed", t);
            }
            if (attempt < backoff.length) {
                try {
                    Thread.sleep(backoff[attempt]);
                } catch (InterruptedException ignored) {
                }
            }
        }

        if (opened == null) {
            Log.e(TAG, "Camera.open failed after retries", lastError);
            showOpenError(lastError);
            return false;
        }
        camera = opened;

        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(cameraId, info);
        int rotation = 0;
        try {
            if (wm != null) {
                rotation = wm.getDefaultDisplay().getRotation();
            }
        } catch (Throwable ignored) {
        }
        int degrees = 0;
        switch (rotation) {
            case Surface.ROTATION_90:
                degrees = 90;
                break;
            case Surface.ROTATION_180:
                degrees = 180;
                break;
            case Surface.ROTATION_270:
                degrees = 270;
                break;
            default:
                degrees = 0;
                break;
        }
        if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
            displayRotation = (info.orientation + degrees) % 360;
            displayRotation = (360 - displayRotation) % 360;
        } else {
            displayRotation = (info.orientation - degrees + 360) % 360;
        }
        try {
            camera.setDisplayOrientation(displayRotation);
        } catch (Throwable ignored) {
        }
        return true;
    }

    private void openCameraLocked(SurfaceHolder holder) {
        if (closing) {
            return;
        }
        if (camera == null && !openCameraInternal()) {
            return;
        }
        if (holder != null) {
            try {
                camera.setPreviewDisplay(holder);
            } catch (Throwable t) {
                Log.e(TAG, "setPreviewDisplay", t);
            }
        }
        startPreviewLocked();
    }

    private void showOpenError(Throwable lastError) {
        final String msg = lastError == null ? "" : String.valueOf(lastError.getMessage());
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (hint != null) {
                    hint.setText("相机连不上，点这里重试\n(" + msg + ")");
                    hint.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            retryOpen();
                        }
                    });
                }
            }
        });
    }

    private void startPreviewLocked() {
        if (camera == null || previewing || closing) {
            return;
        }
        try {
            Camera.Parameters p = camera.getParameters();
            p.setPreviewFormat(android.graphics.ImageFormat.NV21);

            Camera.Size best = chooseSize(p.getSupportedPreviewSizes());
            if (best != null) {
                p.setPreviewSize(best.width, best.height);
                previewW = best.width;
                previewH = best.height;
            }

            List<String> focus = p.getSupportedFocusModes();
            boolean needTick = false;
            if (focus != null) {
                if (focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                } else if (focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
                } else if (focus.contains(Camera.Parameters.FOCUS_MODE_AUTO)) {
                    p.setFocusMode(Camera.Parameters.FOCUS_MODE_AUTO);
                    needTick = true;
                }
            }
            camera.setParameters(p);

            int size = previewW * previewH * 3 / 2;
            try {
                camera.setPreviewCallbackWithBuffer(null);
                camera.addCallbackBuffer(new byte[size]);
                camera.addCallbackBuffer(new byte[size]);
                camera.addCallbackBuffer(new byte[size]);
                camera.setPreviewCallbackWithBuffer(this);
            } catch (Throwable t) {
                Log.w(TAG, "withBuffer unsupported, fallback", t);
                camera.setPreviewCallback(this);
            }

            camera.startPreview();
            previewing = true;
            if (needTick) {
                camH.removeCallbacks(focusTick);
                camH.postDelayed(focusTick, 1200L);
            }
        } catch (Throwable t) {
            Log.e(TAG, "startPreview", t);
        }
    }

    /**
     * 预览分辨率：目标长边 1280。
     * 之前为了迁就 ZXing 降到 1024，现在 ML Kit 单帧只要几十毫秒，
     * 提高分辨率能明显改善远距离和小码的读取率。
     */
    private Camera.Size chooseSize(List<Camera.Size> sizes) {
        if (sizes == null || sizes.isEmpty()) {
            return null;
        }
        Camera.Size best = null;
        int bestDiff = Integer.MAX_VALUE;
        for (Camera.Size s : sizes) {
            int longSide = Math.max(s.width, s.height);
            if (longSide > 1600) {
                continue;
            }
            int diff = Math.abs(longSide - 1280);
            if (diff < bestDiff) {
                bestDiff = diff;
                best = s;
            }
        }
        if (best == null) {
            for (Camera.Size s : sizes) {
                if (best == null
                        || Math.max(s.width, s.height) < Math.max(best.width, best.height)) {
                    best = s;
                }
            }
        }
        return best;
    }

    private void releaseCameraLocked() {
        if (camera == null) {
            previewing = false;
            return;
        }
        try {
            camera.setPreviewCallbackWithBuffer(null);
        } catch (Throwable ignored) {
        }
        try {
            camera.setPreviewCallback(null);
        } catch (Throwable ignored) {
        }
        try {
            if (previewing) {
                camera.stopPreview();
            }
        } catch (Throwable ignored) {
        }
        previewing = false;
        try {
            camera.release();
        } catch (Throwable ignored) {
        }
        camera = null;
    }

    private void postToggleTorch() {
        if (camH == null) {
            return;
        }
        camH.post(new Runnable() {
            @Override
            public void run() {
                if (camera == null) {
                    return;
                }
                try {
                    Camera.Parameters p = camera.getParameters();
                    p.setFlashMode(torchOn ? Camera.Parameters.FLASH_MODE_OFF
                            : Camera.Parameters.FLASH_MODE_TORCH);
                    camera.setParameters(p);
                    torchOn = !torchOn;
                    if (!torchOn) {
                        torchSuppressed = true;
                    }
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (btnTorch != null) {
                                btnTorch.setText(torchOn ? "关灯" : "开灯");
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        });
    }

    /** 看门狗：判断预览是否真的在出帧，没帧就自愈。 */
    private void checkPreviewAlive() {
        if (closing || hidden) {
            return;
        }
        if (frameCount > 0) {
            return;
        }
        if (recoverCount < 2) {
            recoverCount++;
            Log.w(TAG, "no preview frames, restarting camera #" + recoverCount);
            restartCamera();
            frameCount = 0;
            ui.postDelayed(new Runnable() {
                @Override
                public void run() {
                    checkPreviewAlive();
                }
            }, 2500L);
        } else {
            ui.post(new Runnable() {
                @Override
                public void run() {
                    if (hint != null) {
                        hint.setText("相机没有画面，点这里重试");
                        hint.setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                retryOpen();
                            }
                        });
                    }
                }
            });
        }
    }

    /** 相机/预览自愈：已开但没预览就重启预览，否则整个重开。 */
    private void restartCamera() {
        if (camH == null) {
            return;
        }
        final SurfaceHolder h = (surface != null) ? surface.getHolder() : null;
        camH.post(new Runnable() {
            @Override
            public void run() {
                if (closing) {
                    return;
                }
                if (camera != null && !previewing) {
                    startPreviewLocked();
                    return;
                }
                releaseCameraLocked();
                if (h != null) {
                    openCameraLocked(h);
                } else {
                    openCameraLocked();
                }
            }
        });
    }

    /** 相机打不开时，点提示文字手动重试。 */
    private void retryOpen() {
        if (camH == null || closing || hidden) {
            return;
        }
        final SurfaceHolder h = (surface != null) ? surface.getHolder() : null;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (hint != null) {
                    hint.setText("正在重试…");
                    hint.setOnClickListener(null);
                }
            }
        });
        camH.post(new Runnable() {
            @Override
            public void run() {
                if (closing || camera != null) {
                    return;
                }
                if (h != null) {
                    openCameraLocked(h);
                } else {
                    openCameraLocked();
                }
            }
        });
    }

    // ================= 帧回调（在 camThread 上） =================

    @Override
    public void onPreviewFrame(byte[] data, Camera cam) {
        try {
            frameCount++;
            // 第一帧到达 = 画面已经出来了，把"启动中"换成正式提示
            if (!hintReady) {
                hintReady = true;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (hint != null) {
                            hint.setText("对准条码 · v" + appVersion());
                            hint.setOnClickListener(null);
                        }
                    }
                });
            }
            if (closing || hidden || data == null || decBusy) {
                return;
            }
            int w = previewW;
            int h = previewH;
            if (w <= 0 || h <= 0) {
                return;
            }
            int need = w * h * 3 / 2;
            if (frameBuf == null || frameBuf.length != need) {
                frameBuf = new byte[need];
            }
            System.arraycopy(data, 0, frameBuf, 0, Math.min(data.length, need));
            decFrameW = w;
            decFrameH = h;
            decBusy = true;
            if (decH != null) {
                decH.post(decodeTask);
            } else {
                decBusy = false;
            }
        } catch (Throwable t) {
            decBusy = false;
        } finally {
            // 必须归还缓冲，否则预览停止回调，表现为"画面卡住"
            try {
                if (cam != null) {
                    cam.addCallbackBuffer(data);
                }
            } catch (Throwable ignored) {
            }
        }
    }

    // ================= 解码（在 decThread 上） =================

    private void decodeFrame() {
        byte[] src = frameBuf;
        int w = decFrameW;
        int h = decFrameH;
        if (src == null || w <= 0 || h <= 0) {
            return;
        }

        long t0 = System.currentTimeMillis();
        String text = null;
        boolean centerOk = false;
        try {
            InputImage image = InputImage.fromByteArray(
                    src, w, h, displayRotation, InputImage.IMAGE_FORMAT_NV21);
            List<Barcode> codes = Tasks.await(
                    scanner().process(image), DECODE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (codes != null) {
                for (Barcode b : codes) {
                    String v = b.getRawValue();
                    if (v == null || v.trim().length() == 0) {
                        continue;
                    }
                    text = v;
                    centerOk = bboxCenterOk(b);
                    break;
                }
            }
        } catch (TimeoutException te) {
            // 解码卡住时立即放开 decBusy，否则后续帧会被全部丢掉，表现为"扫了没反应"
            decBusy = false;
            Log.w(TAG, "mlkit decode timeout after " + DECODE_TIMEOUT_MS + "ms");
        } catch (Throwable t) {
            Log.w(TAG, "mlkit decode", t);
        }

        long dur = System.currentTimeMillis() - t0;
        ewmaDecodeMs = ewmaDecodeMs <= 0L ? dur : (ewmaDecodeMs * 4 + dur) / 5;

        long now = System.currentTimeMillis();
        if (now - lastBrightnessAt > 600L) {
            lastBrightnessAt = now;
            frameMean = measureMean(src, w, h);
            maybeAutoTorch();
        }

        onDecodeResult(text, centerOk, now);
    }

    /**
     * 复用的扫描器。
     * 按当前码制设置生成 key，设置变了才重建 —— 避免每次扫码都重新加载模型。
     */
    private BarcodeScanner scanner() {
        return ensureScanner(formatsPreset, qrEnabled);
    }

    private static BarcodeScanner ensureScanner(int preset, boolean qr) {
        int key = preset * 2 + (qr ? 1 : 0);
        if (sharedScanner == null || sharedFormatKey != key) {
            if (sharedScanner != null) {
                try {
                    sharedScanner.close();
                } catch (Throwable ignored) {
                }
            }
            int[] f = formatsFor(preset, qr);
            sharedScanner = BarcodeScanning.getClient(
                    new BarcodeScannerOptions.Builder()
                            .setBarcodeFormats(f[0], Arrays.copyOfRange(f, 1, f.length))
                            .build());
            sharedFormatKey = key;
        }
        return sharedScanner;
    }

    /**
     * 预热：在用户第一次点悬浮球之前就把模型加载好。
     * 不预热的话，首次 process() 要等模型装载，会明显慢一拍。
     */
    public static void warmUp(final Context ctx) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    int preset = MainActivity.FMT_STD;
                    try {
                        android.content.SharedPreferences sp = ctx.getSharedPreferences(
                                MainActivity.PREFS, Context.MODE_PRIVATE);
                        preset = sp.getInt(MainActivity.KEY_FORMATS, MainActivity.FMT_STD);
                    } catch (Throwable ignored) {
                    }
                    BarcodeScanner s = ensureScanner(preset, false);
                    byte[] buf = new byte[64 * 64 * 3 / 2];
                    Arrays.fill(buf, (byte) 0xFF);
                    InputImage img = InputImage.fromByteArray(
                            buf, 64, 64, 0, InputImage.IMAGE_FORMAT_NV21);
                    Tasks.await(s.process(img));
                } catch (Throwable ignored) {
                    // 预热失败不影响正常使用，首次扫码会自然加载
                }
            }
        }, "sao-warmup").start();
    }

    /** 把码制预设翻译成 ML Kit 的格式常量。 */
    private static int[] formatsFor(int preset, boolean qr) {
        List<Integer> out = new ArrayList<Integer>();
        if (preset == MainActivity.FMT_EAN13) {
            out.add(Barcode.FORMAT_EAN_13);
        } else if (preset == MainActivity.FMT_ALL) {
            out.add(Barcode.FORMAT_EAN_13);
            out.add(Barcode.FORMAT_EAN_8);
            out.add(Barcode.FORMAT_UPC_A);
            out.add(Barcode.FORMAT_UPC_E);
            out.add(Barcode.FORMAT_CODE_128);
            out.add(Barcode.FORMAT_CODE_39);
            out.add(Barcode.FORMAT_CODE_93);
            out.add(Barcode.FORMAT_CODABAR);
            out.add(Barcode.FORMAT_ITF);
        } else {
            out.add(Barcode.FORMAT_EAN_13);
            out.add(Barcode.FORMAT_CODE_128);
        }
        if (qr) {
            out.add(Barcode.FORMAT_QR_CODE);
            out.add(Barcode.FORMAT_DATA_MATRIX);
            out.add(Barcode.FORMAT_AZTEC);
            out.add(Barcode.FORMAT_PDF417);
        }
        int[] arr = new int[out.size()];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = out.get(i).intValue();
        }
        return arr;
    }

    /** ML Kit 边界框中心是否落在取景区域内。 */
    private boolean bboxCenterOk(Barcode b) {
        Rect r = b.getBoundingBox();
        if (r == null) {
            return true;
        }
        boolean swapped = (displayRotation == 90 || displayRotation == 270);
        int iw = swapped ? decFrameH : decFrameW;
        int ih = swapped ? decFrameW : decFrameH;
        if (iw <= 0 || ih <= 0) {
            return true;
        }
        double cx = (r.left + r.right) / 2.0;
        double cy = (r.top + r.bottom) / 2.0;
        double dx = Math.abs(cx - iw / 2.0) / (iw / 2.0);
        double dy = Math.abs(cy - ih / 2.0) / (ih / 2.0);
        // 放宽到 95%/85%：ML Kit 很少读半截码，闸门太紧反而会把靠边的合法码拒掉
        return dx <= 0.95 && dy <= 0.85;
    }

    /**
     * 解码结果统一入口：空结果处理 + 位置闸 + 多数表决 + 提交。
     */
    private void onDecodeResult(String text, boolean centerOk, long now) {
        if (text == null || text.trim().length() == 0) {
            if (goneSince == 0L) {
                goneSince = now;
            } else if (!voting && (now - goneSince) >= 500L) {
                voting = true;
                votes.clear();
                sessionTotal = 0;
            }
            return;
        }
        final String code = text.trim();

        if (!centerOk) {
            return;
        }

        if (!voting) {
            if (code.equals(lastSentCode)) {
                return;
            }
            voting = true;
            votes.clear();
            sessionTotal = 0;
        }

        if (sessionTotal == 0) {
            sessionStart = now;
        }
        Integer prevCount = votes.get(code);
        votes.put(code, prevCount == null ? 1 : prevCount + 1);
        sessionTotal++;

        String leader = code;
        int lead = 0;
        int second = 0;
        for (Map.Entry<String, Integer> e : votes.entrySet()) {
            int v = e.getValue().intValue();
            if (v > lead) {
                second = lead;
                lead = v;
                leader = e.getKey();
            } else if (v > second) {
                second = v;
            }
        }

        long elapsed = now - sessionStart;
        // 低光 / 慢机时放宽节奏（仅严格模式用得上）
        boolean degraded = (frameMean >= 0 && frameMean < 60) || ewmaDecodeMs > 200L;

        boolean confident;
        long tTimeout;
        long tForce;
        if (strictMode) {
            // 严格模式：2 票且领先，宁可慢一点也要防误码
            confident = lead >= 2 && lead >= second + 1;
            tTimeout = degraded ? 1200L : 700L;
            tForce = degraded ? 2000L : 1400L;
        } else {
            // 快速模式：ML Kit 准确率足够，首票即提交，只留一个极短的防抖窗口
            confident = lead >= 1;
            tTimeout = 250L;
            tForce = 600L;
        }

        boolean timeout = elapsed >= tTimeout && lead >= 1;
        boolean force = elapsed >= tForce;
        if (!(confident || timeout || force)) {
            return;
        }

        votes.clear();
        sessionTotal = 0;
        voting = false;

        if (leader.equals(lastSentCode)) {
            boolean leftView = goneSince != 0L && (now - goneSince) >= 600L;
            if (!(leftView && (now - lastSentTime) >= 400L)) {
                return;
            }
        } else if ((now - lastSentTime) < 120L) {
            return;
        }

        final String sendCode = leader;
        lastSentCode = leader;
        lastSentTime = now;
        goneSince = 0L;
        sentCount++;
        final int n = sentCount;

        Bridge.send(ctx, sendCode);

        ui.post(new Runnable() {
            @Override
            public void run() {
                onSent(sendCode, n);
            }
        });
    }

    private void onSent(String text, int n) {
        if (closing || hidden || root == null) {
            return;
        }
        beep();
        vibrate();

        if (continuous) {
            if (hint != null) {
                hint.setText("已扫 " + n + " 件：" + text);
            }
        } else {
            hide();
        }
    }

    /** 抽样估计画面平均亮度（0~255）。 */
    private int measureMean(byte[] lum, int w, int h) {
        if (lum == null || w <= 0 || h <= 0) {
            return -1;
        }
        long sum = 0;
        int n = 0;
        int step = 24;
        for (int y = 0; y < h; y += step) {
            int base = y * w;
            for (int x = 0; x < w; x += step) {
                sum += (lum[base + x] & 0xFF);
                n++;
            }
        }
        return n == 0 ? -1 : (int) (sum / n);
    }

    /**
     * 低光自动补光。只自动开、不自动关 —— 开了灯画面变亮，
     * 若按亮度再自动关会在明暗之间来回震荡。要关由用户点按钮，且当次不再自动开启。
     */
    private void maybeAutoTorch() {
        if (!autoTorchEnabled || torchSuppressed || torchOn) {
            return;
        }
        if (frameMean < 0 || frameMean > 50) {
            return;
        }
        if (camH == null) {
            return;
        }
        camH.post(new Runnable() {
            @Override
            public void run() {
                if (camera == null || closing) {
                    return;
                }
                try {
                    Camera.Parameters p = camera.getParameters();
                    p.setFlashMode(Camera.Parameters.FLASH_MODE_TORCH);
                    camera.setParameters(p);
                    torchOn = true;
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            if (btnTorch != null) {
                                btnTorch.setText("关灯");
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void beep() {
        try {
            if (tone != null) {
                tone.startTone(ToneGenerator.TONE_PROP_BEEP, 120);
            }
        } catch (Throwable ignored) {
        }
    }

    private void vibrate() {
        try {
            if (vibrator == null || !vibrator.hasVibrator()) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(60);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 读已安装 APK 的真实版本，显示在取景界面。 */
    private String appVersion() {
        try {
            android.content.pm.PackageInfo pi = ctx.getPackageManager()
                    .getPackageInfo(ctx.getPackageName(), 0);
            return pi.versionName;
        } catch (Throwable t) {
            return "?";
        }
    }
}
