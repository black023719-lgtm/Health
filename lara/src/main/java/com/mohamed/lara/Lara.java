package com.mohamed.lara;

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
import android.os.Build;
import android.os.PersistableBundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Lara's Android side: storage, the agent host, check-ins, dose reminders and notifications.
 *
 * Storage (SharedPreferences "lara"):
 *   key   - Claude API key (never leaves the phone except to api.anthropic.com)
 *   data  - Lara's own data: tasks, days (habits + done task ids), chat, memory, settings
 *   state - health data in the same shape as the Health app, so the two can be linked later:
 *           {profile:{name}, meds:[{id,name,amount,unit,time,created}], taken:{day:{id:ts}},
 *            skip:{day:{id:ts}}, vitals:[{type,value,ts}]}
 */
final class Lara {
    private Lara() { }

    static final String CH_LARA = "lara", CH_MEDS = "meds";
    static final String[] KINDS = {"morning", "check", "evening"};

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("lara", Context.MODE_PRIVATE); }

    // ------------------------------------------------------------ storage

    private static JSONObject read(Context c, String k) {
        try { return new JSONObject(prefs(c).getString(k, "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    static synchronized JSONObject data(Context c) { return read(c, "data"); }

    static synchronized void saveData(Context c, JSONObject d) { prefs(c).edit().putString("data", d.toString()).apply(); }

    static synchronized JSONObject state(Context c) { return read(c, "state"); }

    static synchronized void saveState(Context c, JSONObject s) { prefs(c).edit().putString("state", s.toString()).apply(); }

    static String apiKey(Context c) { return prefs(c).getString("key", ""); }

    static void setApiKey(Context c, String k) { prefs(c).edit().putString("key", k == null ? "" : k.trim()).apply(); }

    static JSONObject settings(Context c) {
        JSONObject s = data(c).optJSONObject("settings");
        if (s == null) s = new JSONObject();
        try {
            if (!s.has("morning")) s.put("morning", "08:00");
            if (!s.has("check")) s.put("check", "14:00");
            if (!s.has("evening")) s.put("evening", "21:00");
            if (!s.has("on")) s.put("on", true);
        } catch (Exception ignored) { }
        return s;
    }

    static String today() { return LocalDate.now().toString(); }

    static JSONObject child(JSONObject o, String k) throws Exception {
        JSONObject x = o.optJSONObject(k);
        if (x == null) { x = new JSONObject(); o.put(k, x); }
        return x;
    }

    static JSONArray list(JSONObject o, String k) throws Exception {
        JSONArray x = o.optJSONArray(k);
        if (x == null) { x = new JSONArray(); o.put(k, x); }
        return x;
    }

    /** Mark (or unmark) today's dose of a medicine as taken. */
    static synchronized void setTaken(Context c, String id, boolean taken) {
        try {
            JSONObject s = state(c), day = child(child(s, "taken"), today());
            if (taken) day.put(id, System.currentTimeMillis()); else day.remove(id);
            saveState(c, s);
        } catch (Exception ignored) { }
    }

    static JSONObject findMed(JSONObject s, String id) {
        JSONArray m = s.optJSONArray("meds");
        if (m != null) for (int i = 0; i < m.length(); i++) {
            JSONObject x = m.optJSONObject(i);
            if (x != null && id.equals(x.optString("id"))) return x;
        }
        return null;
    }

    // ------------------------------------------------------------ the agent

    static LaraCore core(Context ctx) {
        final Context c = ctx.getApplicationContext();
        return new LaraCore(new LaraCore.Host() {
            public String apiKey() { return Lara.apiKey(c); }
            public JSONObject appState() { return Lara.state(c); }
            public JSONObject data() { return Lara.data(c); }
            public void saveData(JSONObject d) { Lara.saveData(c, d); }
            public void markTaken(String[] ids) { for (String id : ids) setTaken(c, id, true); }
            public void addVital(String type, String value) {
                synchronized (Lara.class) {
                    try {
                        JSONObject s = state(c);
                        list(s, "vitals").put(new JSONObject().put("type", type).put("value", value).put("ts", System.currentTimeMillis()));
                        saveState(c, s);
                    } catch (Exception ignored) { }
                }
            }
            public String addMed(String name, String amount, String unit, String time) {
                String id = "m" + Long.toString(System.currentTimeMillis(), 36);
                synchronized (Lara.class) {
                    try {
                        JSONObject s = state(c);
                        // Created at the start of today so today's dose counts.
                        long created = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli();
                        list(s, "meds").put(new JSONObject().put("id", id).put("name", name).put("amount", amount)
                                .put("unit", unit).put("time", time).put("created", created));
                        saveState(c, s);
                    } catch (Exception ignored) { }
                }
                scheduleMeds(c);
                return id;
            }
            public boolean removeMed(String id) {
                boolean ok = false;
                synchronized (Lara.class) {
                    JSONObject s = state(c);
                    JSONArray m = s.optJSONArray("meds");
                    if (m != null) for (int i = m.length() - 1; i >= 0; i--) {
                        JSONObject x = m.optJSONObject(i);
                        if (x != null && id.equals(x.optString("id"))) { m.remove(i); ok = true; }
                    }
                    if (ok) saveState(c, s);
                }
                if (ok) scheduleMeds(c);
                return ok;
            }
            public LocalDate today() { return LocalDate.now(); }
            public String nowHM() { return LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm")); }
        });
    }

    // ------------------------------------------------------------ schedule

    static void scheduleAll(Context c) { scheduleBriefs(c); scheduleMeds(c); }

    static void scheduleBriefs(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        JSONObject s = settings(c);
        boolean on = s.optBoolean("on", true) && !apiKey(c).isEmpty();
        for (String k : KINDS) {
            PendingIntent pi = alarmPi(c, "brief", k);
            am.cancel(pi);
            if (on) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextAt(s.optString(k, "08:00")), pi);
        }
    }

    /** One alarm per medicine at its time; cancels alarms of deleted medicines. */
    static void scheduleMeds(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        String old = prefs(c).getString("medAlarms", "");
        for (String id : old.split(",")) if (!id.isEmpty()) am.cancel(alarmPi(c, "med", id));
        StringBuilder now = new StringBuilder();
        JSONArray meds = state(c).optJSONArray("meds");
        if (meds != null) for (int i = 0; i < meds.length(); i++) {
            JSONObject m = meds.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id");
            long when = nextAt(m.optString("time", "08:00"));
            PendingIntent pi = alarmPi(c, "med", id);
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
            now.append(id).append(',');
        }
        prefs(c).edit().putString("medAlarms", now.toString()).apply();
    }

    private static long nextAt(String hm) {
        LocalTime t;
        try { t = LocalTime.parse(hm.length() == 4 ? "0" + hm : hm); } catch (Exception e) { t = LocalTime.of(8, 0); }
        LocalDateTime at = LocalDate.now().atTime(t);
        if (!at.isAfter(LocalDateTime.now())) at = at.plusDays(1);
        return at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    static PendingIntent alarmPi(Context c, String what, String arg) {
        Intent i = new Intent(c, AlarmReceiver.class).setAction("lara." + what).putExtra("arg", arg);
        return PendingIntent.getBroadcast(c, (what + "-" + arg).hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Hand the check-in to JobScheduler: it waits for a network and allows minutes of runtime. */
    static void enqueueBrief(Context c, String kind) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        if (js == null) return;
        PersistableBundle b = new PersistableBundle();
        b.putString("kind", kind);
        js.schedule(new JobInfo.Builder(("lara-job-" + kind).hashCode(), new ComponentName(c, LaraJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setOverrideDeadline(30 * 60 * 1000L)
                .setExtras(b)
                .build());
    }

    // ------------------------------------------------------------ notifications

    static void channels(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        if (nm.getNotificationChannel(CH_LARA) == null) {
            NotificationChannel ch = new NotificationChannel(CH_LARA, "رسائل لارا", NotificationManager.IMPORTANCE_DEFAULT);
            ch.setDescription("ملخص الصبح والمساء ومتابعة الظهر");
            nm.createNotificationChannel(ch);
        }
        if (nm.getNotificationChannel(CH_MEDS) == null) {
            NotificationChannel ch = new NotificationChannel(CH_MEDS, "مواعيد الأدوية", NotificationManager.IMPORTANCE_HIGH);
            ch.enableVibration(true);
            nm.createNotificationChannel(ch);
        }
    }

    private static PendingIntent openApp(Context c, int req) {
        Intent open = new Intent(c, MainActivity.class).putExtra("chat", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(c, req, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static void notifyLara(Context c, String text) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        channels(c);
        Notification n = new Notification.Builder(c, CH_LARA)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(0xFF0F766E)
                .setContentTitle("لارا")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(openApp(c, 1))
                .setAutoCancel(true)
                .build();
        try { nm.notify(4242, n); } catch (SecurityException ignored) { }
    }

    static int medNotifId(String id) { return 5000 + (id.hashCode() & 0xfff); }

    static void notifyMed(Context c, String id) {
        JSONObject m = findMed(state(c), id);
        if (m == null) return;
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        channels(c);
        String dose = (m.optString("amount") + " " + m.optString("unit")).trim();
        String text = m.optString("name") + (dose.isEmpty() ? "" : " — " + dose);
        PendingIntent take = PendingIntent.getBroadcast(c, ("take-" + id).hashCode(),
                new Intent(c, AlarmReceiver.class).setAction("lara.take").putExtra("arg", id),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, CH_MEDS)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(0xFF0F766E)
                .setContentTitle("وقت الدواء 💊")
                .setContentText(text)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setContentIntent(openApp(c, 2))
                .addAction(new Notification.Action.Builder(null, "أخذته ✅", take).build())
                .setAutoCancel(true)
                .build();
        try { nm.notify(medNotifId(id), n); } catch (SecurityException ignored) { }
    }
}
