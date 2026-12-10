package com.runpilot.app;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Criteria;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.TextView;

/** 首次使用引导页：带实时状态自检的四步图文页，WebView 承载。 */
public class GuideActivity extends Activity {
    public static final String EXTRA_FORCE = "force_guide";
    private static final String PREFS = "runpilot";
    private static final String KEY_GUIDE_DONE = "guide_done_v1";
    private static final int REQ_PERMS = 1301;
    private static final String PROBE = "runpilot_probe";

    private SharedPreferences prefs;
    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        boolean force = getIntent() != null && getIntent().getBooleanExtra(EXTRA_FORCE, false);
        if (!force && prefs.getBoolean(KEY_GUIDE_DONE, false)) {
            enterApp();
            return;
        }

        // v3.10：部分 ROM（HyperOS / 精简版系统）的 WebView 组件损坏或被禁用，
        // new WebView() 会直接抛异常导致一进应用就闪退。失败时退回原生文本引导，
        // 保证用户至少能进应用、开无障碍、导出日志。
        try {
            web = new WebView(this);
            WebSettings s = web.getSettings();
            s.setJavaScriptEnabled(true);
            s.setDomStorageEnabled(true);
            s.setAllowFileAccess(true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            }
            web.setWebViewClient(new WebViewClient());
            web.addJavascriptInterface(new Bridge(), "Native");
            setContentView(web);
            web.loadUrl(HotAssets.webUrl(this, "guide.html"));
            HotAssets.refreshAsync(this);
        } catch (Throwable t) {
            CrashLog.saveCrash(this, t);
            web = null;
            setContentView(nativeFallback());
        }
    }

    /** WebView 不可用时的原生兜底页：只保留最关键的引导和「导出诊断日志」。 */
    private android.view.View nativeFallback() {
        android.widget.LinearLayout root = new android.widget.LinearLayout(this);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#F5F7FA"));
        root.setPadding(dp(20), dp(36), dp(20), dp(24));

        TextView title = new TextView(this);
        title.setText("首次使用引导（精简模式）");
        title.setTextSize(20);
        title.setTextColor(Color.parseColor("#101828"));
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView rom = new TextView(this);
        rom.setTextSize(12);
        rom.setTextColor(Color.parseColor("#475467"));
        rom.setText("已识别：" + RomDetect.label(this) + "\n机型：" + Build.MODEL + "\n" + RomDetect.pathsJson(this));
        root.addView(rom);

        Button b1 = new Button(this);
        b1.setText("① 开启无障碍（自动助手）");
        b1.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { new Bridge().openA11y(); }
        });
        root.addView(b1);
        Button b2 = new Button(this);
        b2.setText("② 开发者选项 / 模拟位置");
        b2.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { new Bridge().openDev(); }
        });
        root.addView(b2);
        Button b3 = new Button(this);
        b3.setText("③ 申请定位与通知权限");
        b3.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { new Bridge().requestPerms(); }
        });
        root.addView(b3);
        Button b4 = new Button(this);
        b4.setText("导出诊断日志（闪退排查）");
        b4.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { new Bridge().exportLogs(); }
        });
        root.addView(b4);
        Button b5 = new Button(this);
        b5.setText("我已设置好，进入应用");
        b5.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { enterApp(); }
        });
        root.addView(b5);
        return root;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPage();
    }

    /** 从系统设置返回后自动重新读取四项状态。 */
    private void refreshPage() {
        if (web == null) return;
        try {
            web.loadUrl("javascript:if(window.refreshStatus){window.refreshStatus()}");
        } catch (Exception ignored) { }
    }

    @Override
    public void onBackPressed() {
        enterApp();
    }

    private void enterApp() {
        prefs.edit().putBoolean(KEY_GUIDE_DONE, true).apply();
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
        finish();
    }

    /* ---------------- 状态检测 ---------------- */

    private boolean devEnabled() {
        try {
            return Settings.Global.getInt(getContentResolver(),
                    Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 0) == 1;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 判断本应用是否被选为「模拟位置信息应用」。
     * Android 6.0+ 只有被选中的应用才能 addTestProvider，
     * 因此用一个临时探针 provider 实测，用完立刻移除。
     */
    private boolean mockAppEnabled() {
        if (Build.VERSION.SDK_INT < 23) {
            try {
                return Settings.Secure.getInt(getContentResolver(),
                        Settings.Secure.ALLOW_MOCK_LOCATION, 0) == 1;
            } catch (Exception e) {
                return false;
            }
        }
        LocationManager lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) return false;
        try {
            lm.addTestProvider(PROBE, false, false, false, false,
                    true, true, true, Criteria.POWER_LOW, Criteria.ACCURACY_FINE);
            lm.setTestProviderEnabled(PROBE, true);
            try { lm.removeTestProvider(PROBE); } catch (Exception ignored) { }
            return true;
        } catch (SecurityException e) {
            return false;
        } catch (IllegalArgumentException e) {
            // 探针已存在，说明之前成功添加过，视为已授权
            try { lm.removeTestProvider(PROBE); } catch (Exception ignored) { }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean locationGranted() {
        return Build.VERSION.SDK_INT < 23 ||
                checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean notificationEnabled() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private String brand() {
        String m = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase();
        if (m.contains("xiaomi") || m.contains("redmi") || m.contains("miui")) return "xiaomi";
        if (m.contains("huawei")) return "huawei";
        if (m.contains("honor")) return "honor";
        if (m.contains("oppo") || m.contains("oneplus")) return "oppo";
        if (m.contains("vivo")) return "vivo";
        if (m.contains("samsung")) return "samsung";
        return "other";
    }

    /** v3.6：无障碍是否已开启（引导页第 0 步要用）。 */
    private boolean a11yOn() {
        return AutoPilotHelper.accessibilityOn(this);
    }

    private String statusJson() {
        return String.format(java.util.Locale.US,
                "{\"dev\":%d,\"mock\":%d,\"loc\":%d,\"notif\":%d,\"a11y\":%d,\"brand\":\"%s\",\"rom\":\"%s\",\"model\":\"%s\"}",
                devEnabled() ? 1 : 0,
                mockAppEnabled() ? 1 : 0,
                locationGranted() ? 1 : 0,
                notificationEnabled() ? 1 : 0,
                a11yOn() ? 1 : 0,
                RomDetect.brand(this),
                RomDetect.label(this).replace("\"", ""),
                Build.MODEL.replace("\"", ""));
    }

    private class Bridge {
        @JavascriptInterface
        public String getStatus() {
            return statusJson();
        }

        @JavascriptInterface
        public void openDev() {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception ignored) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        android.widget.Toast.makeText(GuideActivity.this,
                                "未能直接打开，请手动进入 设置 → 系统 → 开发者选项",
                                android.widget.Toast.LENGTH_LONG).show();
                    }
                });
            }
        }

        @JavascriptInterface
        public void openDetails() {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void requestPerms() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (Build.VERSION.SDK_INT >= 33) {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                Manifest.permission.POST_NOTIFICATIONS}, REQ_PERMS);
                    } else {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION,
                                Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_PERMS);
                    }
                }
            });
        }

        /** v3.6：引导页第 0 步 —— 直接跳无障碍设置，并记住回来后自动接管授权链。 */
        @JavascriptInterface
        public void openA11y() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    prefs.edit().putBoolean("wait_a11y", true).apply();
                    if (!AutoPilotHelper.openServiceDetail(GuideActivity.this)) {
                        AutoPilotHelper.openAccessibilitySettings(GuideActivity.this);
                    }
                }
            });
        }

        /** v3.9：按机型给出准确设置路径，K90/HyperOS 与 K40/MIUI 不同。 */
        @JavascriptInterface
        public String getPaths() {
            return RomDetect.pathsJson(GuideActivity.this);
        }

        @JavascriptInterface
        public void setBrand(final String brand) {
            RomDetect.setOverride(GuideActivity.this, brand);
            runOnUiThread(new Runnable() {
                @Override public void run() { refreshPage(); }
            });
        }

        /** v3.9：权限全给仍闪退时，一键导出机型/权限/崩溃堆栈。 */
        @JavascriptInterface
        public void exportLogs() {
            final String path = CrashLog.export(GuideActivity.this);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    android.widget.Toast.makeText(GuideActivity.this,
                            "诊断日志已保存：" + path + "，请发我 QQ ***REDACTED***", android.widget.Toast.LENGTH_LONG).show();
                }
            });
        }

        @JavascriptInterface
        public void enter() {
            runOnUiThread(new Runnable() {
                @Override public void run() { enterApp(); }
            });
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == REQ_PERMS) refreshPage();
    }
}
