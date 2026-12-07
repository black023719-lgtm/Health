package com.mohamed.lara;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import java.util.ArrayList;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

public class MainActivity extends Activity {
    private WebView web;
    private boolean openChat = false;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Lara.channels(this);
        Lara.scheduleAll(this);
        openChat = getIntent() != null && getIntent().getBooleanExtra("chat", false);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setTextZoom(100); // the app has its own text size setting; don't let the system scale double it
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(this), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i != null && i.getBooleanExtra("chat", false)) js("window.openChat&&window.openChat()");
    }

    @Override
    protected void onResume() {
        super.onResume();
        js("window.refresh&&window.refresh()");
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(window.appBack?window.appBack():'exit')", v -> {
            if (v == null || v.contains("exit")) MainActivity.super.onBackPressed();
        });
    }

    private static final int REQ_SPEECH = 9;

    /** Opens the phone's speech recognizer (Arabic); false if the phone has none. */
    boolean listen() {
        org.json.JSONObject d = Lara.data(this);
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, LaraCore.tr(d, "ar-SA", "en-US", "fr-FR"))
                .putExtra(RecognizerIntent.EXTRA_PROMPT, LaraCore.tr(d, "تكلّم مع ميدوزا", "Talk to Medusa", "Parlez à Medusa"));
        if (i.resolveActivity(getPackageManager()) == null) return false;
        runOnUiThread(() -> {
            try { startActivityForResult(i, REQ_SPEECH); } catch (Exception ignored) { }
        });
        return true;
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_SPEECH || res != RESULT_OK || data == null) return;
        ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (r != null && !r.isEmpty()) js("window.onSpeech&&window.onSpeech(" + JSONObject.quote(r.get(0)) + ")");
    }

    void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }

    void reply(String text) { js("window.onReply&&window.onReply(" + JSONObject.quote(text == null ? "" : text) + ")"); }

    class Bridge {
        private final Context ctx;
        Bridge(Context c) { ctx = c.getApplicationContext(); }

        @JavascriptInterface public boolean hasKey() { return !Lara.apiKey(ctx).isEmpty(); }

        @JavascriptInterface public void setKey(String k) { Lara.setApiKey(ctx, k); Lara.scheduleBriefs(ctx); }

        @JavascriptInterface public String data() { return Lara.data(ctx).toString(); }

        @JavascriptInterface public void saveData(String json) {
            try { Lara.saveData(ctx, new JSONObject(json)); Lara.scheduleAll(ctx); } catch (Exception ignored) { }
        }

        /** Status and navigation bar colours to match the app theme, e.g. "#000000". */
        @JavascriptInterface public void setBars(String color) {
            runOnUiThread(() -> {
                try {
                    int col = android.graphics.Color.parseColor(color);
                    getWindow().setStatusBarColor(col);
                    getWindow().setNavigationBarColor(col);
                    boolean light = android.graphics.Color.luminance(col) > 0.5f;
                    int f = light ? (android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR) : 0;
                    getWindow().getDecorView().setSystemUiVisibility(f);
                } catch (Exception ignored) { }
            });
        }

        @JavascriptInterface public void ask(String text) {
            new Thread(() -> reply(Lara.core(ctx).chat(text))).start();
        }

        /** Runs a check-in now (morning, evening or check) and shows it in the chat. */
        @JavascriptInterface public void brief(String kind) {
            new Thread(() -> reply(Lara.core(ctx).brief(kind, true))).start();
        }

        /** True once if the app was opened from a notification. */
        @JavascriptInterface public boolean openedFromNotification() { boolean o = openChat; openChat = false; return o; }

        @JavascriptInterface public boolean listen() { return MainActivity.this.listen(); }

        @JavascriptInterface public void copy(String text) {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Lara", text));
        }

        @JavascriptInterface public void testNotification() {
            Lara.notifyLara(ctx, LaraCore.tr(Lara.data(ctx), "هلا 👋 هذا تنبيه تجريبي من ميدوزا. إذا وصلك فكل شيء تمام.", "Hi 👋 This is a test notification from Medusa. If you got it, everything works.", "Salut 👋 Ceci est une notification test de Medusa. Si vous la voyez, tout fonctionne."));
        }
    }
}
