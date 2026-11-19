package com.mohamed.health;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class ReminderReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        String id = in.getStringExtra("id");
        String name = in.getStringExtra("name");
        String dose = in.getStringExtra("dose");
        String time = in.getStringExtra("time");
        if (id == null) return;
        Reminders.ensureChannel(c);
        Intent open = new Intent(c, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        String body = name + ((dose != null && !dose.isEmpty()) ? " · " + dose : "");
        Notification n = new Notification.Builder(c, Reminders.CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("حان وقت الدواء")
                .setContentText(body)
                .setAutoCancel(true)
                .setContentIntent(tap)
                .build();
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) {
            try { nm.notify(id.hashCode(), n); } catch (SecurityException ignored) { }
        }
        Reminders.schedule(c, id, name, dose, time);
    }
}
