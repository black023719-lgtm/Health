package com.mohamed.health;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Fires at Lara's check-in times; the network work runs in {@link LaraJob}. */
public class LaraReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent in) {
        String kind = in.getStringExtra("kind");
        if (kind != null) Lara.enqueue(c, kind);
        Lara.scheduleAll(c); // arm tomorrow's
    }
}
