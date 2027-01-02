package dev.autotether.car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts the service when the head unit has started, and again after the app was updated; only when switched on. */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        AppLog.init(context);
        if (!new Prefs(context).on()) return;
        AppLog.write("woken by " + intent.getAction());
        LinkService.start(context, null);
    }
}
