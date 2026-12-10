package com.runpilot.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

/** 应用内图文教程：内嵌 SVG 插画，WebView 承载，按钮直达系统设置。 */
public class TutorialActivity extends Activity {

    private WebView web;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        // VMOS 窗口合成不吃主题背景，显式设不透明底色避免穿透
        web.setBackgroundColor(android.graphics.Color.parseColor("#F7F8FA"));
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
        web.loadUrl(HotAssets.webUrl(this, "tutorial.html"));
        HotAssets.refreshAsync(this);
    }

    @Override
    public void onBackPressed() {
        finish();
    }

    private class Bridge {
        @JavascriptInterface
        public void openDev() {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void openAppDetails() {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void openDraw() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    startActivity(new Intent(TutorialActivity.this, DrawRouteActivity.class));
                }
            });
        }

        @JavascriptInterface
        public void back() {
            runOnUiThread(new Runnable() {
                @Override public void run() { finish(); }
            });
        }
    }
}
