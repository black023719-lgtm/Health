package com.mohamed.store;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.speech.RecognizerIntent;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity implements AgentCore.Host {
    private static final int REQ_SPEECH = 9;
    private WebView web;
    private SharedPreferences prefs;
    private AgentCore core;
    private volatile CountDownLatch approval;
    private volatile boolean approved;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("store", Context.MODE_PRIVATE);
        core = new AgentCore(this);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("(window.appBack?window.appBack():'exit')", v -> {
            if (v == null || v.contains("exit")) MainActivity.super.onBackPressed();
        });
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_SPEECH || res != RESULT_OK || data == null) return;
        ArrayList<String> r = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
        if (r != null && !r.isEmpty()) js("window.onSpeech&&window.onSpeech(" + JSONObject.quote(r.get(0)) + ")");
    }

    void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }

    private String pref(String k, String def) { String v = prefs.getString(k, ""); return v.isEmpty() ? def : v; }

    // ---- AgentCore.Host ----
    @Override public String apiKey() { return pref("claude", ""); }
    @Override public String agentId() { return pref("agent", AgentCore.DEFAULT_AGENT); }
    @Override public String environmentId() { return pref("env", AgentCore.DEFAULT_ENV); }
    @Override public String sessionId() { return pref("session", ""); }
    @Override public void saveSessionId(String id) { prefs.edit().putString("session", id).apply(); }
    @Override public void agentText(String text) { js("window.onAgent&&window.onAgent(" + JSONObject.quote(text) + ")"); }
    @Override public void note(String text) { js("window.onNote&&window.onNote(" + JSONObject.quote(text) + ")"); }
    @Override public void done() { js("window.onDone&&window.onDone()"); }

    @Override
    public boolean approve(String summary, String details) {
        CountDownLatch l = new CountDownLatch(1);
        approval = l;
        approved = false;
        js("window.askApproval&&window.askApproval(" + JSONObject.quote(summary) + "," + JSONObject.quote(details) + ")");
        try { if (!l.await(15, TimeUnit.MINUTES)) return false; } catch (InterruptedException e) { return false; }
        return approved;
    }

    class Bridge {
        /** Which settings are filled in; never the key itself. */
        @JavascriptInterface public String status() {
            JSONObject o = new JSONObject();
            try {
                o.put("claude", !apiKey().isEmpty());
                o.put("agent", agentId());
                o.put("env", environmentId());
                o.put("session", sessionId());
            } catch (Exception ignored) { }
            return o.toString();
        }

        /** Saves one setting (claude, agent, env); an empty agent or env goes back to the default. */
        @JavascriptInterface public void set(String key, String value) {
            if (!java.util.Arrays.asList("claude", "agent", "env").contains(key)) return;
            prefs.edit().putString(key, value == null ? "" : value.trim()).apply();
            if (!"claude".equals(key)) saveSessionId("");
        }

        @JavascriptInterface public void ask(String text) { new Thread(() -> core.send(text)).start(); }
        @JavascriptInterface public void stop() { new Thread(core::interrupt).start(); }
        @JavascriptInterface public void newChat() { core.newConversation(); }

        /** Loads the conversation; answers window.onHistory(json). */
        @JavascriptInterface public void history() {
            new Thread(() -> {
                js("window.onHistory&&window.onHistory(" + JSONObject.quote(core.history()) + ")");
                core.resume();
            }).start();
        }

        /** Lists vaults; answers window.onVaults(json). */
        @JavascriptInterface public void vaults() {
            new Thread(() -> js("window.onVaults&&window.onVaults(" + JSONObject.quote(core.vaults()) + ")")).start();
        }

        @JavascriptInterface public void answer(boolean yes) {
            approved = yes;
            CountDownLatch l = approval;
            if (l != null) l.countDown();
        }

        @JavascriptInterface public boolean listen() {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ar-SA")
                    .putExtra(RecognizerIntent.EXTRA_PROMPT, "تكلّم مع مدير المتجر");
            if (i.resolveActivity(getPackageManager()) == null) return false;
            runOnUiThread(() -> { try { startActivityForResult(i, REQ_SPEECH); } catch (Exception ignored) { } });
            return true;
        }

        @JavascriptInterface public void copy(String text) {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Store", text));
        }
    }
}
