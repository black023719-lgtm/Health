package com.mohamed.store;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity implements StoreCore.Host {
    private WebView web;
    private SharedPreferences prefs;
    private StoreCore core;
    private volatile CountDownLatch approval;
    private volatile boolean approved;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        prefs = getSharedPreferences("store", Context.MODE_PRIVATE);
        core = new StoreCore(this);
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

    void js(String code) { runOnUiThread(() -> { if (web != null) web.evaluateJavascript(code, null); }); }

    private String pref(String k) { return prefs.getString(k, ""); }

    // ---- StoreCore.Host ----
    @Override public String claudeKey() { return pref("claude"); }
    @Override public String shop() { return pref("shop"); }
    @Override public String shopToken() { return pref("token"); }
    @Override public String clientId() { return pref("cid"); }
    @Override public String clientSecret() { return pref("secret"); }
    @Override public void note(String text) { js("window.onNote&&window.onNote(" + JSONObject.quote(text) + ")"); }

    @Override
    public boolean approve(String summary, String details) {
        CountDownLatch l = new CountDownLatch(1);
        approval = l;
        approved = false;
        js("window.askApproval&&window.askApproval(" + JSONObject.quote(summary) + "," + JSONObject.quote(details) + ")");
        try { if (!l.await(10, TimeUnit.MINUTES)) return false; } catch (InterruptedException e) { return false; }
        return approved;
    }

    class Bridge {
        /** Which settings are filled in, never the values: {"claude":true,"shop":"x.myshopify.com","shopify":true}. */
        @JavascriptInterface public String status() {
            JSONObject o = new JSONObject();
            try {
                o.put("claude", !claudeKey().isEmpty());
                o.put("shop", StoreCore.normShop(shop()));
                o.put("shopify", !shopToken().isEmpty() || (!clientId().isEmpty() && !clientSecret().isEmpty()));
            } catch (Exception ignored) { }
            return o.toString();
        }

        /** Saves one setting (claude, shop, token, cid, secret); empty value clears it. */
        @JavascriptInterface public void set(String key, String value) {
            if (!java.util.Arrays.asList("claude", "shop", "token", "cid", "secret").contains(key)) return;
            prefs.edit().putString(key, value == null ? "" : value.trim()).apply();
        }

        /** Runs a GraphQL query; answers window.onShop(id, ok, text). */
        @JavascriptInterface public void shopify(String id, String query, String variables) {
            new Thread(() -> {
                boolean ok = true;
                String text;
                try {
                    JSONObject v = variables == null || variables.isEmpty() ? null : new JSONObject(variables);
                    text = core.shopify(query, v);
                } catch (Exception e) {
                    ok = false;
                    text = e.getMessage() == null ? "خطأ في الاتصال" : e.getMessage();
                    if (e instanceof java.io.IOException) text = "لا يوجد اتصال بالإنترنت أو المتجر لا يجيب.";
                }
                js("window.onShop&&window.onShop(" + JSONObject.quote(id) + "," + ok + "," + JSONObject.quote(text) + ")");
            }).start();
        }

        @JavascriptInterface public void ask(String text) {
            new Thread(() -> {
                String r = core.chat(text);
                js("window.onReply&&window.onReply(" + JSONObject.quote(r) + ")");
            }).start();
        }

        @JavascriptInterface public void reset() { core.reset(); }

        @JavascriptInterface public void answer(boolean yes) {
            approved = yes;
            CountDownLatch l = approval;
            if (l != null) l.countDown();
        }

        @JavascriptInterface public void copy(String text) {
            android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(android.content.ClipData.newPlainText("Store", text));
        }
    }
}
