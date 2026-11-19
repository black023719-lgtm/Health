package com.mohamed.health;

import android.app.AlarmManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Calendar;

final class Reminders {
    static final String CHANNEL = "meds";
    private static final String PREFS = "health";

    static void ensureChannel(Context c) {
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm == null || nm.getNotificationChannel(CHANNEL) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "تذكير الدواء", NotificationManager.IMPORTANCE_HIGH);
        ch.enableVibration(true);
        nm.createNotificationChannel(ch);
    }

    static void save(Context c, String json) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String old = p.getString("meds", "[]");
        cancelAll(c, old);
        p.edit().putString("meds", json == null ? "[]" : json).apply();
    }

    private static PendingIntent pi(Context c, String id, String name, String dose, String time) {
        Intent i = new Intent(c, ReminderReceiver.class);
        i.putExtra("id", id);
        i.putExtra("name", name);
        i.putExtra("dose", dose);
        i.putExtra("time", time);
        return PendingIntent.getBroadcast(c, id.hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private static void cancelAll(Context c, String json) {
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        try {
            JSONArray a = new JSONArray(json);
            for (int k = 0; k < a.length(); k++) {
                JSONObject m = a.getJSONObject(k);
                am.cancel(pi(c, m.optString("id"), "", "", ""));
            }
        } catch (Exception ignored) { }
    }

    static void scheduleAll(Context c) {
        String json = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("meds", "[]");
        try {
            JSONArray a = new JSONArray(json);
            for (int k = 0; k < a.length(); k++) {
                JSONObject m = a.getJSONObject(k);
                schedule(c, m.optString("id"), m.optString("name"), m.optString("dose"), m.optString("time"));
            }
        } catch (Exception ignored) { }
    }

    static void schedule(Context c, String id, String name, String dose, String time) {
        if (id.isEmpty() || time == null || !time.contains(":")) return;
        AlarmManager am = c.getSystemService(AlarmManager.class);
        if (am == null) return;
        String[] hm = time.split(":");
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, Integer.parseInt(hm[0]));
        cal.set(Calendar.MINUTE, Integer.parseInt(hm[1]));
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        if (cal.getTimeInMillis() <= System.currentTimeMillis() + 1000) cal.add(Calendar.DAY_OF_MONTH, 1);
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.getTimeInMillis(), pi(c, id, name, dose, time));
    }

    private Reminders() { }
}
