package com.mohamed.health;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.provider.MediaStore;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

public class MainActivity extends Activity {
    private WebView web;
    private static final int REQ_PHOTO = 7;
    private static final int REQ_SAVE = 8;
    private String pendingSave = null;
    private boolean laraOpen = false;

    void shareReport(String name) {
        try {
            Uri u = ReportProvider.uriFor(name);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(ReportFiles.mime(name));
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.putExtra(Intent.EXTRA_SUBJECT, name);
            i.setClipData(ClipData.newRawUri(name, u));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, Reminders.tr(this, "مشاركة التقرير", "Partager le rapport", "Share report")));
        } catch (Exception e) { notifyJs("share", false); }
    }

    void openReport(String name) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(ReportProvider.uriFor(name), ReportFiles.mime(name));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) { notifyJs("open", false); }
    }

    void saveReport(String name) {
        if (ReportFiles.saveToDownloads(this, name)) { notifyJs("saved", true); return; }
        pendingSave = name;
        try {
            Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(ReportFiles.mime(name));
            i.putExtra(Intent.EXTRA_TITLE, name);
            startActivityForResult(i, REQ_SAVE);
        } catch (Exception e) { notifyJs("saved", false); }
    }

    void notifyJs(String what, boolean ok) {
        runOnUiThread(() -> web.evaluateJavascript("window.onReportFile && window.onReportFile('" + what + "'," + ok + ")", null));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Reminders.ensureChannel(this);
        laraOpen = getIntent() != null && getIntent().getBooleanExtra("lara", false);
        Lara.scheduleAll(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
                Uri u = req.getUrl();
                if ("file".equals(u.getScheme())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) { }
                return true;
            }
        });
        web.addJavascriptInterface(new Bridge(this, this), "Android");
        setContentView(web);
        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && intent.getBooleanExtra("lara", false) && web != null)
            web.evaluateJavascript("window.openLara && window.openLara()", null);
    }

    void laraReply(String text) {
        runOnUiThread(() -> web.evaluateJavascript("window.onLaraReply && window.onLaraReply(" + org.json.JSONObject.quote(text) + ")", null));
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.evaluateJavascript("window.onNativeEvents && window.onNativeEvents()", null);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override
    public void onBackPressed() {
        if (web == null) { super.onBackPressed(); return; }
        web.evaluateJavascript("(window.appBack?window.appBack():'exit')", value -> {
            if (value == null || value.contains("exit")) MainActivity.super.onBackPressed();
        });
    }

    void openPhotoPicker() {
        Intent gallery = new Intent(Intent.ACTION_GET_CONTENT);
        gallery.setType("image/*");
        gallery.addCategory(Intent.CATEGORY_OPENABLE);
        Intent chooser = Intent.createChooser(gallery, Reminders.tr(this, "صورة الدواء", "Photo du médicament", "Medicine photo"));
        chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{new Intent(MediaStore.ACTION_IMAGE_CAPTURE)});
        try {
            startActivityForResult(chooser, REQ_PHOTO);
        } catch (Exception e) {
            try { startActivityForResult(gallery, REQ_PHOTO); } catch (Exception ignored) { }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_SAVE) {
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && pendingSave != null) {
                try {
                    ReportFiles.copy(new java.io.File(ReportFiles.dir(this), pendingSave), getContentResolver().openOutputStream(data.getData()));
                    ok = true;
                } catch (Exception ignored) { }
                notifyJs("saved", ok);
            }
            pendingSave = null;
            return;
        }
        if (requestCode != REQ_PHOTO || resultCode != RESULT_OK || data == null) return;
        Bitmap bmp = null;
        try {
            if (data.getData() != null) {
                Uri uri = data.getData();
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                try (InputStream in = getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, o); }
                int sample = 1;
                while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= 480) sample *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = sample;
                try (InputStream in = getContentResolver().openInputStream(uri)) { bmp = BitmapFactory.decodeStream(in, null, o2); }
            } else if (data.getExtras() != null) {
                Object x = data.getExtras().get("data");
                if (x instanceof Bitmap) bmp = (Bitmap) x;
            }
        } catch (Exception ignored) { }
        if (bmp == null) return;
        int w = bmp.getWidth(), h = bmp.getHeight();
        float sc = Math.min(1f, 480f / Math.max(w, h));
        if (sc < 1f) bmp = Bitmap.createScaledBitmap(bmp, Math.round(w * sc), Math.round(h * sc), true);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 75, bo);
        String url = "data:image/jpeg;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
        web.evaluateJavascript("window.onNativePhoto && window.onNativePhoto('" + url + "')", null);
    }

    static class Bridge {
        private final Context ctx;
        private final MainActivity act;
        Bridge(Context c, MainActivity a) { ctx = c.getApplicationContext(); act = a; }

        @JavascriptInterface
        public void pickPhoto() {
            act.runOnUiThread(act::openPhotoPicker);
        }

        @JavascriptInterface
        public void syncMeds(String json) {
            Reminders.save(ctx, json);
            Reminders.scheduleAll(ctx);
        }

        @JavascriptInterface
        public void setLang(String lang) { Reminders.prefs(ctx).edit().putString("lang", lang).apply(); }

        @JavascriptInterface
        public void setSnoozeMinutes(int min) { Reminders.prefs(ctx).edit().putInt("snoozeMin", Math.max(1, Math.min(120, min))).apply(); }

        @JavascriptInterface
        public void setAlarmMode(boolean on) { Reminders.prefs(ctx).edit().putBoolean("alarmMode", on).apply(); }

        /** "ok", or what still needs the user's permission: "fullscreen", "exact". */
        @JavascriptInterface
        public String alarmReady() {
            if (Build.VERSION.SDK_INT >= 34) {
                android.app.NotificationManager nm = ctx.getSystemService(android.app.NotificationManager.class);
                if (nm != null && !nm.canUseFullScreenIntent()) return "fullscreen";
            }
            if (!Reminders.canExact(ctx)) return "exact";
            return "ok";
        }

        @JavascriptInterface
        public void openAlarmSettings(String which) {
            act.runOnUiThread(() -> {
                Intent i;
                if ("fullscreen".equals(which) && Build.VERSION.SDK_INT >= 34) {
                    i = new Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:" + ctx.getPackageName()));
                } else if ("exact".equals(which) && Build.VERSION.SDK_INT >= 31) {
                    i = new Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + ctx.getPackageName()));
                } else {
                    i = new Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS);
                    i.putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.getPackageName());
                }
                try { act.startActivity(i); } catch (Exception e) {
                    try {
                        Intent d = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.getPackageName()));
                        act.startActivity(d);
                    } catch (Exception ignored) { }
                }
            });
        }

        /** Rings the alarm in 10 seconds so the user can hear and see it. */
        @JavascriptInterface
        public void testAlarm(String json) {
            try {
                org.json.JSONObject s = new org.json.JSONObject(json);
                String id = s.optString("id", "slot-test");
                org.json.JSONArray a = new org.json.JSONArray(Reminders.prefs(ctx).getString("slots", "[]"));
                org.json.JSONArray keep = new org.json.JSONArray();
                for (int k = 0; k < a.length(); k++) if (!id.equals(a.getJSONObject(k).optString("id"))) keep.put(a.getJSONObject(k));
                keep.put(s);
                Reminders.prefs(ctx).edit().putString("slots", keep.toString()).apply();
                Reminders.snooze(ctx, id, System.currentTimeMillis() + 10_000L, null);
            } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public void setDone(String day, String idsJson) { Reminders.setDone(ctx, day, idsJson); }

        @JavascriptInterface
        public void snooze(String slotId, double until, String idsCsv) {
            Reminders.snooze(ctx, slotId, (long) until, idsCsv);
            Reminders.dismiss(ctx, slotId);
        }

        @JavascriptInterface
        public void cancelSnooze(String slotId) { Reminders.cancelSnooze(ctx, slotId); }

        @JavascriptInterface
        public void dismiss(String slotId) { Reminders.dismiss(ctx, slotId); }

        @JavascriptInterface
        public String makePdf(String json) { return ReportFiles.makePdf(ctx, json); }

        @JavascriptInterface
        public String writeFile(String name, String b64) { return ReportFiles.writeBytes(ctx, name, b64); }

        @JavascriptInterface
        public void reportFile(String name, String action) {
            act.runOnUiThread(() -> {
                if ("share".equals(action)) act.shareReport(name);
                else if ("open".equals(action)) act.openReport(name);
                else act.saveReport(name);
            });
        }

        @JavascriptInterface
        public String pullEvents() { return Reminders.pullEvents(ctx); }

        /* ---------------- Lara ---------------- */

        @JavascriptInterface
        public void laraSync(String stateJson) { Lara.syncState(ctx, stateJson); }

        @JavascriptInterface
        public String laraData() { return Lara.data(ctx).toString(); }

        @JavascriptInterface
        public void laraSave(String json) {
            try { Lara.saveData(ctx, new org.json.JSONObject(json)); Lara.scheduleAll(ctx); } catch (Exception ignored) { }
        }

        @JavascriptInterface
        public boolean laraHasKey() { return !Lara.apiKey(ctx).isEmpty(); }

        @JavascriptInterface
        public void laraSetKey(String key) { Lara.setApiKey(ctx, key); Lara.scheduleAll(ctx); }

        @JavascriptInterface
        public void laraAsk(String text) {
            new Thread(() -> act.laraReply(Lara.core(ctx).chat(text))).start();
        }

        /** Runs a check-in now (morning, evening or check) and shows it in the chat. */
        @JavascriptInterface
        public void laraBrief(String kind) {
            new Thread(() -> {
                act.laraReply(Lara.core(ctx).brief(kind, true));
            }).start();
        }

        @JavascriptInterface
        public String laraPull() { return Lara.pullEvents(ctx); }

        /** True once if the app was opened from a Lara notification. */
        @JavascriptInterface
        public boolean laraOpened() { boolean o = act.laraOpen; act.laraOpen = false; return o; }

        @JavascriptInterface
        public void copy(String text) {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Health", text));
        }
    }
}
