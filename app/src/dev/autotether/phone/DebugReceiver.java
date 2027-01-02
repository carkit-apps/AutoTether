package dev.autotether.phone;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Tries and status over ADB, for the tests and for a look from a computer. Only a sender that holds DUMP can reach it
 * (the manifest says so): the shell and the system, no ordinary app. No key and no password is ever told or taken.
 *
 *   am broadcast -n dev.autotether.phone/.DebugReceiver -a autotether.debug.TRY       ("Try it now" on the screen)
 *   am broadcast -n dev.autotether.phone/.DebugReceiver -a autotether.debug.STOP      ("Stop trying")
 *   am broadcast -n dev.autotether.phone/.DebugReceiver -a autotether.debug.CHOOSE --es cable auto|own|hotspot|car
 *   am broadcast -n dev.autotether.phone/.DebugReceiver -a autotether.debug.STATUS
 */
public final class DebugReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        App app = App.app;
        String action = String.valueOf(intent.getAction());
        switch (action) {
            case "autotether.debug.TRY": app.log("asked over ADB: try it now"); ProxyService.cable(context, true); break;
            case "autotether.debug.STOP": ProxyService.endCable("stopped over ADB", true); break;
            case "autotether.debug.CHOOSE": app.choose(intent.getStringExtra("cable")); break;
            default: break;
        }
        Cable c = app.service == null ? null : app.service.cable();
        setResultCode(1);
        setResultData("on=" + app.prefs.enabled() + " car=" + app.prefs.assocId() + " cars=" + (app.prefs.otherCars().size() + 1) + " paired=" + (app.prefs.code() != null) + " wireless=" + app.prefs.wireless() + " wired=" + app.prefs.wired()
                + " choice=" + app.prefs.choice() + " carPresent=" + app.carPresent + " onCable=" + app.watch.accessory()
                + " session=" + (c != null && c.plan.session()) + " way=" + (c == null ? null : c.plan.way()) + " state=" + (c == null ? null : c.plan.code())
                + " working=" + (c != null && c.plan.working()));
    }
}
