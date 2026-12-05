package com.mohamed.health;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class ReminderReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        String slotId = in.getStringExtra("slot");
        if (slotId == null) return;
        boolean isSnooze = in.getBooleanExtra("snooze", false);
        JSONObject slot = Reminders.findSlot(c, slotId);
        if (!isSnooze && slot != null) Reminders.schedule(c, slotId, slot.optString("time"));
        if (slot == null) return;
        show(c, slotId, slot, isSnooze, in.getStringExtra("ids"));
    }

    static Bitmap decode(String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith("data:")) return null;
        try {
            int i = dataUrl.indexOf(',');
            byte[] b = Base64.decode(dataUrl.substring(i + 1), Base64.DEFAULT);
            return BitmapFactory.decodeByteArray(b, 0, b.length);
        } catch (Exception e) { return null; }
    }

    static void show(Context c, String slotId, JSONObject slot, boolean isSnooze, String onlyIdsCsv) {
        Reminders.ensureChannel(c);
        Set<String> done = Reminders.doneToday(c);
        Set<String> only = null;
        if (onlyIdsCsv != null && !onlyIdsCsv.isEmpty()) only = new HashSet<>(Arrays.asList(onlyIdsCsv.split(",")));
        JSONArray meds = slot.optJSONArray("meds");
        if (meds == null) return;
        List<JSONObject> left = new ArrayList<>();
        for (int i = 0; i < meds.length(); i++) {
            JSONObject m = meds.optJSONObject(i);
            if (m == null) continue;
            String id = m.optString("id");
            if (done.contains(id)) continue;
            if (only != null && !only.contains(id)) continue;
            left.add(m);
        }
        if (left.isEmpty()) return;

        StringBuilder ids = new StringBuilder();
        StringBuilder names = new StringBuilder();
        StringBuilder big = new StringBuilder();
        Bitmap photo = null;
        for (JSONObject m : left) {
            if (ids.length() > 0) { ids.append(','); names.append("ar".equals(Reminders.lang(c)) ? "، " : ", "); big.append('\n'); }
            ids.append(m.optString("id"));
            names.append(m.optString("name"));
            big.append("• ").append(m.optString("name"));
            String dose = m.optString("dose");
            if (!dose.isEmpty()) big.append(" — ").append(dose);
            if (photo == null) photo = decode(m.optString("photo"));
        }
        String title = (isSnooze ? Reminders.tr(c, "تذكير مؤجل · ", "Rappel reporté · ", "Snoozed reminder · ") : Reminders.tr(c, "حان وقت الدواء · ", "C’est l’heure du médicament · ", "Time for your medicine · ")) + slot.optString("label");
        String text = left.size() == 1 ? names + (left.get(0).optString("dose").isEmpty() ? "" : " — " + left.get(0).optString("dose")) : names.toString();

        Intent open = new Intent(c, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent tap = PendingIntent.getActivity(c, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        boolean alarm = Reminders.alarmMode(c);
        if (alarm) Reminders.ensureAlarmChannel(c);
        Notification.Builder b = new Notification.Builder(c, alarm ? Reminders.ALARM_CHANNEL : Reminders.CHANNEL)
                .setSmallIcon(R.drawable.ic_stat)
                .setColor(0xFF111111)
                .setContentTitle(title)
                .setContentText(text)
                .setCategory(alarm ? Notification.CATEGORY_ALARM : Notification.CATEGORY_REMINDER)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(tap)
                .addAction(new Notification.Action.Builder(null, Reminders.tr(c, "أخذته", "Pris", "Taken"), act(c, ActionReceiver.TAKE, slotId, ids.toString())).build())
                .addAction(new Notification.Action.Builder(null, Reminders.tr(c, "تأجيل " + Reminders.snoozeMin(c) + " د", "Reporter " + Reminders.snoozeMin(c) + " min", "Snooze " + Reminders.snoozeMin(c) + " min"), act(c, ActionReceiver.SNOOZE, slotId, ids.toString())).build())
                .addAction(new Notification.Action.Builder(null, Reminders.tr(c, "إيقاف التنبيه", "Arrêter", "Stop"), act(c, ActionReceiver.SKIP, slotId, ids.toString())).build());
        if (photo != null) {
            b.setLargeIcon(photo);
            if (left.size() == 1) {
                b.setStyle(new Notification.BigPictureStyle().bigPicture(photo).setSummaryText(text));
            } else {
                b.setStyle(new Notification.BigTextStyle().bigText(big.toString()));
            }
        } else {
            b.setStyle(new Notification.BigTextStyle().bigText(big.toString()));
        }
        if (alarm) {
            Intent full = new Intent(c, AlarmActivity.class);
            full.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
            full.putExtra("slot", slotId);
            full.putExtra("ids", ids.toString());
            full.putExtra("snooze", isSnooze);
            PendingIntent fullPi = PendingIntent.getActivity(c, (slotId + "#full").hashCode(), full,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.setFullScreenIntent(fullPi, true);
            b.setContentIntent(fullPi);
            b.setTimeoutAfter(5 * 60_000L);
            b.setDeleteIntent(act(c, ActionReceiver.CLOSED, slotId, ""));
            Reminders.raiseAlarmVolume(c);
        }
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        if (nm != null) {
            try {
                Notification n = b.build();
                if (alarm) n.flags |= Notification.FLAG_INSISTENT;
                nm.notify(slotId.hashCode(), n);
            } catch (SecurityException ignored) { }
        }
    }

    static PendingIntent act(Context c, String action, String slotId, String ids) {
        Intent i = new Intent(c, ActionReceiver.class);
        i.setAction(action);
        i.putExtra("slot", slotId);
        i.putExtra("ids", ids);
        return PendingIntent.getBroadcast(c, (slotId + action).hashCode(), i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
