package com.mohamed.health;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.PersistableBundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/** Android side of Lara: storage, the agent host, scheduled check-ins and notifications. */
final class Lara {
    private Lara() { }

    static final String CHANNEL = "lara1";
    static final String[] KINDS = {"morning", "check", "evening"};

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("lara", Context.MODE_PRIVATE); }

    // ------------------------------------------------------------ storage

    static synchronized JSONObject data(Context c) {
        try { return new JSONObject(prefs(c).getString("data", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    static synchronized void saveData(Context c, JSONObject d) { prefs(c).edit().putString("data", d.toString()).apply(); }

    static JSONObject settings(Context c) {
        JSONObject s = data(c).optJSONObject("settings");
        if (s == null) s = new JSONObject();
        try {
            if (!s.has("morning")) s.put("morning", "08:00");
            if (!s.has("evening")) s.put("evening", "21:00");
            if (!s.has("check")) s.put("check", "14:00");
            if (!s.has("on")) s.put("on", true);
        } catch (Exception ignored) { }
        return s;
    }

    static String apiKey(Context c) { return prefs(c).getString("key", ""); }

    static void setApiKey(Context c, String k) { prefs(c).edit().putString("key", k == null ? "" : k.trim()).apply(); }

    static void syncState(Context c, String json) { prefs(c).edit().putString("state", json).apply(); }

    /** Vital readings Lara added while the screen was closed; the web app pulls and saves them. */
    static synchronized String pullEvents(Context c) {
        String s = prefs(c).getString("events", "[]");
        prefs(c).edit().putString("events", "[]").apply();
        return s;
    }

    static synchronized void queueEvent(Context c, JSONObject e) {
        try {
            JSONArray a = new JSONArray(prefs(c).getString("events", "[]"));
            a.put(e);
            prefs(c).edit().putString("events", a.toString()).apply();
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------ the agent

    static LaraCore core(Context ctx) {
        final Context c = ctx.getApplicationContext();
        return new LaraCore(new LaraCore.Host() {
            public String apiKey() { return Lara.apiKey(c); }
            public JSONObject appState() {
                try { return new JSONObject(prefs(c).getString("state", "{}")); } catch (Exception e) { return new JSONObject(); }
            }
            public JSONObject data() { return Lara.data(c); }
            public void saveData(JSONObject d) { Lara.saveData(c, d); }
            public void markTaken(String[] ids) {
                Reminders.logEvent(c, "take", ids, 0);
                Reminders.addDone(c, ids);
            }
            public void addVital(String type, String value) {
                try { queueEvent(c, new JSONObject().put("k", "vital").put("type", type).put("value", value).put("ts", System.currentTimeMillis())); } catch (Exception ignored) { }
            }
            public LocalDate today() { return LocalDate.now(); }
            public String nowHM() { return LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")); }
        });
    }

    // ------------------------------------------------------------ schedule

    static void scheduleAll(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        JSONObject s = settings(c);
        boolean on = s.optBoolean("on", true) && !apiKey(c).isEmpty();
        for (String k : KINDS) {
            PendingIntent pi = alarmPi(c, k);
            am.cancel(pi);
            if (!on) continue;
            long when = nextAt(s.optString(k, "08:00"));
            // Inexact but battery friendly; Android delivers within a few minutes.
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
        }
    }

    private static long nextAt(String hm) {
        LocalTime t;
        try { t = LocalTime.parse(hm.length() == 4 ? "0" + hm : hm); } catch (Exception e) { t = LocalTime.of(8, 0); }
        LocalDateTime at = LocalDate.now().atTime(t);
        if (!at.isAfter(LocalDateTime.now())) at = at.plusDays(1);
        return at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static PendingIntent alarmPi(Context c, String kind) {
        Intent i = new Intent(c, LaraReceiver.class).putExtra("kind", kind);
        return PendingIntent.getBroadcast(c, ("lara-" + kind).hashCode(), i, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Hand the work to JobScheduler: it waits for a network and allows minutes of runtime. */
    static void enqueue(Context c, String kind) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        PersistableBundle b = new PersistableBundle();
        b.putString("kind", kind);
        JobInfo job = new JobInfo.Builder(("lara-job-" + kind).hashCode(), new ComponentName(c, LaraJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setOverrideDeadline(30 * 60 * 1000L)
                .setExtras(b)
                .build();
        js.schedule(job);
    }

    // ------------------------------------------------------------ notification

    static void notify(Context c, String text) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "لارا", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription(Reminders.tr(c, "رسائل لارا: ملخص الصبح والمساء والتذكيرات", "Messages de Lara", "Messages from Lara"));
            nm.createNotificationChannel(ch);
        }
        Intent open = new Intent(c, MainActivity.class).putExtra("lara", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 4242, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(0xFF00A86B)
                .setContentTitle("لارا")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try { nm.notify(4242, n); } catch (SecurityException ignored) { }
    }
}
