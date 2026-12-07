package com.mohamed.lara;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.PersistableBundle;
import android.provider.AlarmClock;
import android.provider.CalendarContract;

import org.json.JSONArray;
import org.json.JSONObject;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;

/**
 * Lara's Android side: storage, phone actions, reminders, daily messages and notifications.
 * SharedPreferences "lara": key (Claude API key, stays on the phone), data (see LaraCore).
 */
final class Lara {
    private Lara() { }

    static final String CH_LARA = "lara", CH_REM = "reminders";
    static final String[] KINDS = {"morning", "evening"};

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("lara", Context.MODE_PRIVATE); }

    // ------------------------------------------------------------ storage

    static synchronized JSONObject data(Context c) {
        try { return new JSONObject(prefs(c).getString("data", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    static synchronized void saveData(Context c, JSONObject d) { prefs(c).edit().putString("data", d.toString()).apply(); }

    static String apiKey(Context c) { return prefs(c).getString("key", ""); }

    static void setApiKey(Context c, String k) { prefs(c).edit().putString("key", k == null ? "" : k.trim()).apply(); }

    static JSONObject settings(Context c) { return LaraCore.settings(data(c)); }

    // ------------------------------------------------------------ the agent

    static LaraCore core(Context ctx) {
        final Context c = ctx.getApplicationContext();
        return new LaraCore(new LaraCore.Host() {
            public String apiKey() { return Lara.apiKey(c); }
            public JSONObject data() { return Lara.data(c); }
            public void saveData(JSONObject d) { Lara.saveData(c, d); }
            public void remindersChanged() { scheduleReminders(c); }
            public String phoneAction(String action, JSONObject a) { return Lara.phoneAction(c, action, a); }
            public LocalDateTime now() { return LocalDateTime.now(); }
        });
    }

    // ------------------------------------------------------------ phone actions

    static String phoneAction(Context c, String action, JSONObject a) {
        Intent i;
        try {
            switch (action) {
                case "open_url": {
                    String u = a.optString("url").trim();
                    if (!u.matches("(?i)^[a-z][a-z0-9+.-]*:.*")) u = "https://" + u;
                    i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
                    break;
                }
                case "open_app": {
                    i = findApp(c, a.optString("app"));
                    if (i == null) return "error: no app named " + a.optString("app") + " on this phone";
                    break;
                }
                case "call":
                    i = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(a.optString("number"))));
                    break;
                case "sms":
                    i = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(a.optString("number"))))
                            .putExtra("sms_body", a.optString("text"));
                    break;
                case "email":
                    i = new Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:"))
                            .putExtra(Intent.EXTRA_EMAIL, new String[]{a.optString("to")})
                            .putExtra(Intent.EXTRA_SUBJECT, a.optString("subject"))
                            .putExtra(Intent.EXTRA_TEXT, a.optString("body"));
                    break;
                case "alarm": {
                    LocalTime t = LocalTime.parse(pad(a.optString("time")));
                    i = new Intent(AlarmClock.ACTION_SET_ALARM)
                            .putExtra(AlarmClock.EXTRA_HOUR, t.getHour())
                            .putExtra(AlarmClock.EXTRA_MINUTES, t.getMinute())
                            .putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label", "Medusa"));
                    break;
                }
                case "timer":
                    i = new Intent(AlarmClock.ACTION_SET_TIMER)
                            .putExtra(AlarmClock.EXTRA_LENGTH, a.optInt("seconds", 60))
                            .putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label", "Medusa"))
                            .putExtra(AlarmClock.EXTRA_SKIP_UI, false);
                    break;
                case "maps":
                    i = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode(a.optString("query"))));
                    break;
                case "calendar": {
                    LocalDateTime s = LocalDateTime.parse(a.optString("start").substring(0, 16));
                    LocalDateTime e = a.optString("end").length() >= 16 ? LocalDateTime.parse(a.optString("end").substring(0, 16)) : s.plusHours(1);
                    i = new Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
                            .putExtra(CalendarContract.Events.TITLE, a.optString("title"))
                            .putExtra(CalendarContract.Events.EVENT_LOCATION, a.optString("place"))
                            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, ms(s))
                            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, ms(e));
                    break;
                }
                case "share":
                    i = Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, a.optString("text")), "Share");
                    break;
                default:
                    return "error: unknown action " + action;
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            c.startActivity(i);
            return "opened " + action + " on the phone; the user confirms there";
        } catch (ActivityNotFoundException e) {
            return "error: no app on this phone can do " + action;
        } catch (Exception e) {
            return "error: " + e.getMessage();
        }
    }

    private static Intent findApp(Context c, String name) {
        String q = name.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return null;
        PackageManager pm = c.getPackageManager();
        List<ResolveInfo> apps = pm.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0);
        ResolveInfo best = null;
        for (ResolveInfo r : apps) {
            String label = String.valueOf(r.loadLabel(pm)).toLowerCase(Locale.ROOT);
            if (label.equals(q)) { best = r; break; }
            if (best == null && (label.contains(q) || r.activityInfo.packageName.toLowerCase(Locale.ROOT).contains(q))) best = r;
        }
        return best == null ? null : pm.getLaunchIntentForPackage(best.activityInfo.packageName);
    }

    private static String pad(String hm) { return hm.length() == 4 ? "0" + hm : hm; }

    private static long ms(LocalDateTime t) { return t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli(); }

    // ------------------------------------------------------------ schedule

    static void scheduleAll(Context c) { scheduleBriefs(c); scheduleReminders(c); }

    static void scheduleBriefs(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        JSONObject s = settings(c);
        boolean key = !apiKey(c).isEmpty();
        for (String k : KINDS) {
            PendingIntent pi = alarmPi(c, "brief", k);
            am.cancel(pi);
            boolean on = s.optBoolean(k + "On", "morning".equals(k));
            if (key && on) am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,
                    nextAt(s.optString(k, "morning".equals(k) ? "08:00" : "21:00")), pi);
        }
    }

    /** One alarm per reminder; cancels the alarms of deleted ones. */
    static void scheduleReminders(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        for (String id : prefs(c).getString("remAlarms", "").split(",")) if (!id.isEmpty()) am.cancel(alarmPi(c, "rem", id));
        StringBuilder armed = new StringBuilder();
        JSONArray rs = data(c).optJSONArray("reminders");
        if (rs != null) for (int i = 0; i < rs.length(); i++) {
            JSONObject r = rs.optJSONObject(i);
            if (r == null) continue;
            LocalDateTime at = nextOccurrence(r);
            if (at == null) continue;
            PendingIntent pi = alarmPi(c, "rem", r.optString("id"));
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms())
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms(at), pi);
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, ms(at), pi);
            armed.append(r.optString("id")).append(',');
        }
        prefs(c).edit().putString("remAlarms", armed.toString()).apply();
    }

    /** When a reminder fires next, or null if it is a one-off already in the past. */
    static LocalDateTime nextOccurrence(JSONObject r) {
        LocalDateTime at;
        try { at = LocalDateTime.parse(r.optString("at")); } catch (Exception e) { return null; }
        String rep = r.optString("repeat", "none");
        LocalDateTime now = LocalDateTime.now();
        if ("none".equals(rep)) return at.isAfter(now.minusMinutes(1)) ? at : null;
        while (!at.isAfter(now)) at = "weekly".equals(rep) ? at.plusWeeks(1) : at.plusDays(1);
        return at;
    }

    /** A reminder went off: notify, write it into the chat, then drop or roll it forward. */
    static void fireReminder(Context c, String id) {
        String text;
        synchronized (Lara.class) {
            JSONObject d = data(c);
            JSONArray rs = LaraCore.arr(d, "reminders");
            JSONObject r = LaraCore.findById(rs, id);
            if (r == null) return;
            text = r.optString("text");
            if ("none".equals(r.optString("repeat", "none"))) LaraCore.removeById(rs, id);
            else {
                LocalDateTime next = LocalDateTime.parse(r.optString("at"));
                while (!next.isAfter(LocalDateTime.now())) next = "weekly".equals(r.optString("repeat")) ? next.plusWeeks(1) : next.plusDays(1);
                LaraCore.put(r, "at", next.format(LaraCore.HM));
            }
            JSONObject chat = LaraCore.currentChat(d);
            JSONObject m = new JSONObject();
            LaraCore.put(m, "r", "a"); LaraCore.put(m, "t", LaraCore.tr(d, "⏰ تذكير: ", "⏰ Reminder: ", "⏰ Rappel : ") + text); LaraCore.put(m, "ts", System.currentTimeMillis());
            LaraCore.arr(chat, "msgs").put(m);
            saveData(c, d);
        }
        notify(c, CH_REM, LaraCore.tr(data(c), "⏰ تذكير من ميدوزا", "⏰ Reminder from Medusa", "⏰ Rappel de Medusa"), text, 6000 + (id.hashCode() & 0xfff));
        scheduleReminders(c);
    }

    private static long nextAt(String hm) {
        LocalTime t;
        try { t = LocalTime.parse(pad(hm)); } catch (Exception e) { t = LocalTime.of(8, 0); }
        LocalDateTime at = LocalDate.now().atTime(t);
        if (!at.isAfter(LocalDateTime.now())) at = at.plusDays(1);
        return ms(at);
    }

    static PendingIntent alarmPi(Context c, String what, String arg) {
        Intent i = new Intent(c, AlarmReceiver.class).setAction("lara." + what).putExtra("arg", arg);
        return PendingIntent.getBroadcast(c, (what + "-" + arg).hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    /** Hand the daily message to JobScheduler: it waits for a network and allows minutes of runtime. */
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
        // Re-creating an existing channel only updates its name and description (for the app language).
        JSONObject d = data(c);
        NotificationChannel ch = new NotificationChannel(CH_LARA, LaraCore.tr(d, "رسائل ميدوزا", "Medusa messages", "Messages de Medusa"), NotificationManager.IMPORTANCE_DEFAULT);
        ch.setDescription(LaraCore.tr(d, "رسالة الصبح والمساء", "Morning and evening messages", "Messages du matin et du soir"));
        nm.createNotificationChannel(ch);
        NotificationChannel rem = new NotificationChannel(CH_REM, LaraCore.tr(d, "التذكيرات", "Reminders", "Rappels"), NotificationManager.IMPORTANCE_HIGH);
        rem.enableVibration(true);
        nm.createNotificationChannel(rem);
    }

    static void notify(Context c, String channel, String title, String text, int id) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null) return;
        channels(c);
        Intent open = new Intent(c, MainActivity.class).putExtra("chat", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(c, 1, open, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(c, channel)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(0xFF0891B2)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try { nm.notify(id, n); } catch (SecurityException ignored) { }
    }

    static void notifyLara(Context c, String text) { notify(c, CH_LARA, LaraCore.tr(data(c), "ميدوزا", "Medusa", "Medusa"), text, 4242); }
}
