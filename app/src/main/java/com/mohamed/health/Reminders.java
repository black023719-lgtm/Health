package com.mohamed.health;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

final class Reminders {
    static final String CHANNEL = "meds2";
    static final String ALARM_CHANNEL = "meds_alarm1";

    static boolean alarmMode(Context c) { return prefs(c).getBoolean("alarmMode", true); }

    static Uri alarmSound() {
        Uri u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (u == null) u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
        if (u == null) u = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
        return u;
    }

    /** Alarm channel: plays the alarm sound on the alarm volume, loud even when the ringer is low. */
    static void ensureAlarmChannel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(ALARM_CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(ALARM_CHANNEL, tr(c, "منبّه الدواء", "Alarme de médicament", "Medicine alarm"), NotificationManager.IMPORTANCE_HIGH);
        ch.setSound(alarmSound(), new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 800, 400, 800, 400, 800});
        ch.setBypassDnd(true);
        ch.setLockscreenVisibility(android.app.Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(ch);
    }

    /** Raise the alarm volume to at least 85% for the reminder and remember the old level. */
    static void raiseAlarmVolume(Context c) {
        try {
            AudioManager am = c.getSystemService(AudioManager.class);
            if (am == null) return;
            int max = am.getStreamMaxVolume(AudioManager.STREAM_ALARM);
            int cur = am.getStreamVolume(AudioManager.STREAM_ALARM);
            int want = (int) Math.ceil(max * 0.85);
            if (cur < want) {
                if (!prefs(c).contains("prevAlarmVol")) prefs(c).edit().putInt("prevAlarmVol", cur).apply();
                am.setStreamVolume(AudioManager.STREAM_ALARM, want, 0);
            }
        } catch (Exception ignored) { }
    }

    static void restoreAlarmVolume(Context c) {
        try {
            if (!prefs(c).contains("prevAlarmVol")) return;
            int prev = prefs(c).getInt("prevAlarmVol", -1);
            prefs(c).edit().remove("prevAlarmVol").apply();
            AudioManager am = c.getSystemService(AudioManager.class);
            if (am != null && prev >= 0) am.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0);
        } catch (Exception ignored) { }
    }

    static boolean canExact(Context c) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return false;
        return Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms();
    }

    /** Exact, Doze-proof scheduling like a clock alarm; falls back to inexact if not allowed. */
    static void setAt(Context c, long when, PendingIntent pi) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        try {
            if (canExact(c)) {
                Intent show = new Intent(c, MainActivity.class);
                PendingIntent sp = PendingIntent.getActivity(c, 1, show, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                am.setAlarmClock(new AlarmManager.AlarmClockInfo(when, sp), pi);
                return;
            }
        } catch (SecurityException ignored) { }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, when, pi);
    }
    static final String PREFS = "health";
    static int snoozeMin(Context c) { return prefs(c).getInt("snoozeMin", 10); }

    static String lang(Context c) { return prefs(c).getString("lang", "ar"); }

    /** [ar, fr, en] */
    static String tr(Context c, String ar, String fr, String en) {
        String l = lang(c);
        return "fr".equals(l) ? fr : ("en".equals(l) ? en : ar);
    }

    static void ensureChannel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, tr(c, "تذكير الدواء", "Rappel de médicament", "Medicine reminder"), NotificationManager.IMPORTANCE_HIGH);
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 300, 150, 300});
        nm.createNotificationChannel(ch);
    }

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE); }

    static String today() { return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date()); }

    static void save(Context c, String json) {
        String old = prefs(c).getString("slots", "[]");
        cancelAll(c, old);
        prefs(c).edit().putString("slots", json == null ? "[]" : json).apply();
    }

    static JSONObject findSlot(Context c, String slotId) {
        try {
            JSONArray a = new JSONArray(prefs(c).getString("slots", "[]"));
            for (int k = 0; k < a.length(); k++) {
                JSONObject s = a.getJSONObject(k);
                if (slotId.equals(s.optString("id"))) return s;
            }
        } catch (Exception ignored) { }
        return null;
    }

    static Set<String> doneToday(Context c) {
        Set<String> out = new HashSet<>();
        try {
            JSONObject o = new JSONObject(prefs(c).getString("done", "{}"));
            if (today().equals(o.optString("day"))) {
                JSONArray ids = o.optJSONArray("ids");
                if (ids != null) for (int i = 0; i < ids.length(); i++) out.add(ids.getString(i));
            }
        } catch (Exception ignored) { }
        return out;
    }

    static void setDone(Context c, String day, String idsJson) {
        try {
            JSONObject o = new JSONObject();
            o.put("day", day);
            o.put("ids", new JSONArray(idsJson));
            prefs(c).edit().putString("done", o.toString()).apply();
        } catch (Exception ignored) { }
    }

    static void addDone(Context c, String[] ids) {
        Set<String> s = doneToday(c);
        for (String id : ids) s.add(id);
        setDone(c, today(), new JSONArray(s).toString());
    }

    static synchronized void logEvent(Context c, String action, String[] ids, long until) {
        try {
            JSONArray a = new JSONArray(prefs(c).getString("events", "[]"));
            JSONObject e = new JSONObject();
            e.put("day", today());
            e.put("a", action);
            e.put("at", System.currentTimeMillis());
            if (until > 0) e.put("until", until);
            e.put("ids", new JSONArray(ids));
            a.put(e);
            prefs(c).edit().putString("events", a.toString()).apply();
        } catch (Exception ignored) { }
    }

    static synchronized String pullEvents(Context c) {
        String s = prefs(c).getString("events", "[]");
        prefs(c).edit().putString("events", "[]").apply();
        return s;
    }

    private static PendingIntent dailyPi(Context c, String slotId) {
        Intent i = new Intent(c, ReminderReceiver.class);
        i.putExtra("slot", slotId);
        return PendingIntent.getBroadcast(c, slotId.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    static PendingIntent snoozePi(Context c, String slotId, String idsCsv) {
        Intent i = new Intent(c, ReminderReceiver.class);
        i.putExtra("slot", slotId);
        i.putExtra("snooze", true);
        if (idsCsv != null) i.putExtra("ids", idsCsv);
        return PendingIntent.getBroadcast(c, (slotId + "#snooze").hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void cancelAll(Context c, String json) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        try {
            JSONArray a = new JSONArray(json);
            for (int k = 0; k < a.length(); k++) {
                String id = a.getJSONObject(k).optString("id");
                am.cancel(dailyPi(c, id));
            }
        } catch (Exception ignored) { }
    }

    static void scheduleAll(Context c) {
        try {
            JSONArray a = new JSONArray(prefs(c).getString("slots", "[]"));
            for (int k = 0; k < a.length(); k++) {
                JSONObject s = a.getJSONObject(k);
                schedule(c, s.optString("id"), s.optString("time"));
            }
        } catch (Exception ignored) { }
    }

    static void schedule(Context c, String slotId, String time) {
        if (slotId == null || slotId.isEmpty() || time == null || !time.contains(":")) return;
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        String[] hm = time.split(":");
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, Integer.parseInt(hm[0]));
        cal.set(Calendar.MINUTE, Integer.parseInt(hm[1]));
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis() + 1000) cal.add(Calendar.DAY_OF_MONTH, 1);
        setAt(c, cal.getTimeInMillis(), dailyPi(c, slotId));
    }

    static void snooze(Context c, String slotId, long until, String idsCsv) {
        setAt(c, until, snoozePi(c, slotId, idsCsv));
    }

    static void cancelSnooze(Context c, String slotId) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am != null) am.cancel(snoozePi(c, slotId, null));
    }

    static void dismiss(Context c, String slotId) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) nm.cancel(slotId.hashCode());
        restoreAlarmVolume(c);
    }

    private Reminders() { }
}
