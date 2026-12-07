package com.mohamed.lara;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Check-in times, dose times and the "taken" button on dose notifications. */
public class AlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        String a = in.getAction(), arg = in.getStringExtra("arg");
        if (a == null || arg == null) return;
        switch (a) {
            case "lara.brief":
                Lara.enqueueBrief(c, arg);
                Lara.scheduleBriefs(c); // arm tomorrow's
                break;
            case "lara.med":
                Lara.notifyMed(c, arg);
                Lara.scheduleMeds(c);
                break;
            case "lara.take":
                Lara.setTaken(c, arg, true);
                NotificationManager nm = c.getSystemService(NotificationManager.class);
                if (nm != null) nm.cancel(Lara.medNotifId(arg));
                break;
        }
    }
}
