package com.mohamed.lara;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Daily message times and reminders. */
public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        String a = in.getAction(), arg = in.getStringExtra("arg");
        if (a == null || arg == null) return;
        if ("lara.brief".equals(a)) {
            Lara.enqueueBrief(c, arg);
            Lara.scheduleBriefs(c); // arm tomorrow's
        } else if ("lara.rem".equals(a)) {
            Lara.fireReminder(c, arg);
        }
    }
}
