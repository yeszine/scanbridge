package com.scanbridge.pda;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.CheckBox;
import android.widget.RadioGroup;
import android.widget.TextView;
import android.widget.Toast;

public class MainActivity extends Activity {

    public static final String PREFS = "sb_prefs";
    public static final String KEY_AUTO_TORCH = "auto_torch";
    public static final String KEY_FORMATS = "barcode_formats";
    public static final String KEY_IGNORE_ROTATION = "ignore_rotation";
    public static final String KEY_STRICT = "strict_mode";

    /** 全部码制 */
    public static final int FMT_ALL = 0;
    /** EAN-13 + Code128（推荐） */
    public static final int FMT_STD = 1;
    /** 仅 EAN-13 */
    public static final int FMT_EAN13 = 2;

    private TextView tvStatus;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = (TextView) findViewById(R.id.tv_status);

        findViewById(R.id.btn_overlay_perm).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestOverlayPermission();
            }
        });

        findViewById(R.id.btn_start_ball).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!canDrawOverlays()) {
                    Toast.makeText(MainActivity.this, R.string.toast_no_overlay, Toast.LENGTH_LONG).show();
                    requestOverlayPermission();
                    return;
                }
                startService(new Intent(MainActivity.this, OverlayService.class));
                refreshStatus();
            }
        });

        findViewById(R.id.btn_stop_ball).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopService(new Intent(MainActivity.this, OverlayService.class));
                refreshStatus();
            }
        });

        findViewById(R.id.btn_scan_now).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (Build.VERSION.SDK_INT >= 23 && !hasCamera()) {
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, 1001);
                    return;
                }
                if (!canDrawOverlays()) {
                    Toast.makeText(MainActivity.this, R.string.toast_no_overlay, Toast.LENGTH_LONG).show();
                    requestOverlayPermission();
                    return;
                }
                Intent i = new Intent(MainActivity.this, OverlayService.class);
                i.setAction(OverlayService.ACTION_SCAN);
                startService(i);
            }
        });

        requestCameraIfNeeded();

        final CheckBox cbTorch = (CheckBox) findViewById(R.id.cb_auto_torch);
        final SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        cbTorch.setChecked(sp.getBoolean(KEY_AUTO_TORCH, false));
        cbTorch.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sp.edit().putBoolean(KEY_AUTO_TORCH, cbTorch.isChecked()).apply();
            }
        });

        final RadioGroup rg = (RadioGroup) findViewById(R.id.rg_formats);
        int saved = sp.getInt(KEY_FORMATS, FMT_STD);
        if (saved == FMT_ALL) {
            rg.check(R.id.rb_formats_all);
        } else if (saved == FMT_EAN13) {
            rg.check(R.id.rb_formats_ean13);
        } else {
            rg.check(R.id.rb_formats_std);
        }
        rg.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                int v;
                if (checkedId == R.id.rb_formats_all) {
                    v = FMT_ALL;
                } else if (checkedId == R.id.rb_formats_ean13) {
                    v = FMT_EAN13;
                } else {
                    v = FMT_STD;
                }
                sp.edit().putInt(KEY_FORMATS, v).apply();
            }
        });

        final CheckBox cbRot = (CheckBox) findViewById(R.id.cb_ignore_rotation);
        cbRot.setChecked(sp.getBoolean(KEY_IGNORE_ROTATION, true));
        cbRot.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sp.edit().putBoolean(KEY_IGNORE_ROTATION, cbRot.isChecked()).apply();
            }
        });

        final CheckBox cbStrict = (CheckBox) findViewById(R.id.cb_strict);
        cbStrict.setChecked(sp.getBoolean(KEY_STRICT, false));
        cbStrict.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                sp.edit().putBoolean(KEY_STRICT, cbStrict.isChecked()).apply();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshStatus();
    }

    private void refreshStatus() {
        StringBuilder sb = new StringBuilder();
        sb.append("当前版本：").append(appVersion());
        sb.append("\n悬浮窗权限：").append(canDrawOverlays() ? "已授予" : "未授予");
        sb.append("\n相机权限：").append(hasCamera() ? "已授予" : "未授予");
        tvStatus.setText(sb.toString());
    }

    /** 直接读已安装 APK 的元信息，永远反映真实版本，不会和代码脱节。 */
    private String appVersion() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return pi.versionName + "  (versionCode " + pi.versionCode + ")";
        } catch (Throwable t) {
            return "未知";
        }
    }

    /** Android 6.0 以下没有悬浮窗权限体系，按已授权处理。 */
    private boolean canDrawOverlays() {
        return Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this);
    }

    private boolean hasCamera() {
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestCameraIfNeeded() {
        if (Build.VERSION.SDK_INT >= 23 && !hasCamera()) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1001);
        }
    }

    private void requestOverlayPermission() {
        try {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Throwable ignored) {
            }
        }
    }
}
