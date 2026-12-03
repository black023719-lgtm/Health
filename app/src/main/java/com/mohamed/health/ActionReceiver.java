package com.mohamed.health;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public class ActionReceiver extends BroadcastReceiver {
    static final String TAKE = "com.mohamed.health.TAKE";
    static final String SNOOZE = "com.mohamed.health.SNOOZE";
    static final String SKIP = "com.mohamed.health.SKIP";
    static final String CLOSED = "com.mohamed.health.CLOSED";

    @Override
    public void onReceive(Context c, Intent in) {
        handle(c, in.getAction(), in.getStringExtra("slot"), in.getStringExtra("ids"));
    }

    static void handle(Context c, String a, String slotId, String ids) {
        if (CLOSED.equals(a)) { Reminders.restoreAlarmVolume(c); return; }
        if (slotId == null || ids == null || ids.isEmpty()) return;
        String[] arr = ids.split(",");
        Reminders.dismiss(c, slotId);
        if (TAKE.equals(a)) {
            Reminders.cancelSnooze(c, slotId);
            Reminders.addDone(c, arr);
            Reminders.logEvent(c, "take", arr, 0);
        } else if (SKIP.equals(a)) {
            Reminders.cancelSnooze(c, slotId);
            Reminders.addDone(c, arr);
            Reminders.logEvent(c, "skip", arr, 0);
        } else if (SNOOZE.equals(a)) {
            long until = System.currentTimeMillis() + Reminders.snoozeMin(c) * 60_000L;
            Reminders.snooze(c, slotId, until, ids);
            Reminders.logEvent(c, "snooze", arr, until);
        }
    }
}
