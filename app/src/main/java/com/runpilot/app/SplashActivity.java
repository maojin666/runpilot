package com.runpilot.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.AlphaAnimation;
import android.view.animation.Animation;
import android.view.animation.AnimationSet;
import android.view.animation.ScaleAnimation;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 品牌封面启动页：展示 Logo / 品牌名 / Slogan，短暂停留后进入引导或首页。 */
public class SplashActivity extends Activity {
    private static final long DELAY_MS = 1800;
    private final Handler handler = new Handler();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            getWindow().setStatusBarColor(Color.parseColor("#0B8F58"));
            getWindow().setNavigationBarColor(Color.parseColor("#045C46"));
        }

        // 封面渐变背景（与品牌主视觉一致）
        FrameLayout root = new FrameLayout(this);
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#0FC17B"), Color.parseColor("#045C46")});
        root.setBackground(bg);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(32), dp(64), dp(32), dp(32));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        box.setLayoutParams(blp);

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.splash_logo);
        logo.setAdjustViewBounds(true);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int logoSize = dp(168);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(logoSize, logoSize);
        llp.gravity = Gravity.CENTER_HORIZONTAL;
        logo.setLayoutParams(llp);
        box.addView(logo);

        TextView title = new TextView(this);
        title.setText("步道智跑");
        title.setTextColor(Color.WHITE);
        title.setTextSize(30);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = dp(28);
        title.setLayoutParams(tlp);
        box.addView(title);

        TextView en = new TextView(this);
        en.setText("RUNPILOT");
        en.setTextColor(Color.parseColor("#DFFAEC"));
        en.setTextSize(13);
        en.setLetterSpacing(0.18f);
        en.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        elp.topMargin = dp(6);
        en.setLayoutParams(elp);
        box.addView(en);

        TextView slogan = new TextView(this);
        slogan.setText("无需 root 的轨迹模拟与配速控制");
        slogan.setTextColor(Color.parseColor("#C4EEDA"));
        slogan.setTextSize(12);
        slogan.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(16);
        slogan.setLayoutParams(slp);
        box.addView(slogan);

        // 进度条轨道 + 填充（自定义 View，跨版本稳定）
        FrameLayout barTrack = new FrameLayout(this);
        GradientDrawable trackBg = new GradientDrawable();
        trackBg.setColor(Color.parseColor("#4DFFFFFF"));
        trackBg.setCornerRadius(dp(3));
        barTrack.setBackground(trackBg);
        LinearLayout.LayoutParams bpl = new LinearLayout.LayoutParams(dp(220), dp(6));
        bpl.topMargin = dp(56);
        bpl.gravity = Gravity.CENTER_HORIZONTAL;
        barTrack.setLayoutParams(bpl);
        final View barFill = new View(this);
        GradientDrawable fillBg = new GradientDrawable();
        fillBg.setColor(Color.WHITE);
        fillBg.setCornerRadius(dp(3));
        barFill.setBackground(fillBg);
        FrameLayout.LayoutParams fllp = new FrameLayout.LayoutParams(0, dp(6));
        barFill.setLayoutParams(fllp);
        barTrack.addView(barFill);
        box.addView(barTrack);

        TextView version = new TextView(this);
        version.setText(appVersion() + " · 让每一步都算数");
        version.setTextColor(Color.parseColor("#C8F0DE"));
        version.setTextSize(11);
        version.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        vlp.topMargin = dp(12);
        version.setLayoutParams(vlp);
        box.addView(version);

        root.addView(box);
        root.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { enterApp(); }
        });
        setContentView(root);

        // 入场动画：Logo 淡入放大，文字渐显
        AnimationSet logoAnim = new AnimationSet(true);
        AlphaAnimation fa = new AlphaAnimation(0f, 1f);
        fa.setDuration(600);
        ScaleAnimation sa = new ScaleAnimation(0.86f, 1f, 0.86f, 1f,
                Animation.RELATIVE_TO_SELF, 0.5f, Animation.RELATIVE_TO_SELF, 0.5f);
        sa.setDuration(600);
        logoAnim.addAnimation(fa);
        logoAnim.addAnimation(sa);
        logo.startAnimation(logoAnim);
        AlphaAnimation fade = new AlphaAnimation(0f, 1f);
        fade.setDuration(700);
        fade.setStartOffset(240);
        title.startAnimation(fade);
        en.startAnimation(fade);
        slogan.startAnimation(fade);

        // 进度条动画
        final int barWidth = dp(220);
        new Thread(new Runnable() {
            @Override public void run() {
                for (int i = 0; i <= 100; i += 4) {
                    final int p = i;
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) barFill.getLayoutParams();
                            lp.width = barWidth * p / 100;
                            barFill.setLayoutParams(lp);
                        }
                    });
                    try { Thread.sleep(DELAY_MS / 25); } catch (InterruptedException ignored) { break; }
                }
            }
        }).start();

        handler.postDelayed(new Runnable() {
            @Override public void run() { enterApp(); }
        }, DELAY_MS);
    }

    private void enterApp() {
        try {
            Intent i = new Intent(SplashActivity.this, GuideActivity.class);
            startActivity(i);
            finish();
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out);
        } catch (Throwable t) {
            CrashLog.saveCrash(this, t);
            try {
                Intent i = new Intent(SplashActivity.this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                startActivity(i);
                finish();
            } catch (Throwable ignored) {
                android.widget.Toast.makeText(this,
                        "启动失败，请导出诊断日志后发我 QQ ***REDACTED***",
                        android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private String appVersion() {
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            String v = pi.versionName;
            return (v == null || v.length() == 0) ? "" : "v" + v;
        } catch (Exception e) {
            return "";
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
