package dev.autotether.car;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Settings and status over ADB, for the tests and for a look from a computer. Only a sender that holds DUMP can reach
 * it (the manifest says so): the shell and the system, no ordinary app.
 *
 *   am broadcast -n <package>/dev.autotether.car.DebugReceiver -a autotether.debug.SET
 *       [--ez on true|false] [--es kind system|vpn] [--es code <the 64-hex pairing key>] ("" clears it) [--es pair 123456]
 *       (pairs with the six digits the phone shows, as the screen's "Pair" does) [--ez retry true]
 *       [--ez wireless true|false] [--ez wired true|false] [--es wiredWay phone|private|car]   (setup step 3: the two
 *       boxes and the wired way: join the phone's hotspot, the phone's private hotspot, or turn the head unit's own
 *       hotspot on) [--ez hotspotNow true]
 *       [--ez hotspotOn true|false] [--ez phoneWifiOn true|false]   (0.2.0's switches: wired with that way, or not;
 *       phoneWifiOn was the private hotspot)
 *       [--es legacyWiredWay phone|car]   (tests only: forgets 0.4.0's choice and stores what 0.3.0 stored, to try the
 *       carry-over)
 *       [--es testPhone "10.0.2.2:29180"] [--es testHotspot "10.0.2.15/24"] [--es testLan "10.0.2.15/24"]   (tests only; "" clears them)
 *   am broadcast -n <package>/dev.autotether.car.DebugReceiver -a autotether.debug.STATUS      (the status JSON as the result data)
 */
public final class DebugReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        AppLog.init(context);
        if ("autotether.debug.STATUS".equals(intent.getAction())) {
            setResultCode(1);
            setResultData(LinkService.statusJson(context));
            return;
        }
        Prefs p = new Prefs(context);
        boolean change = false;
        if (intent.hasExtra("kind")) { p.setKind(intent.getStringExtra("kind")); change = true; }
        if (intent.hasExtra("code")) {
            if (!p.setCode(intent.getStringExtra("code"))) AppLog.write("over ADB: key not taken (not a pairing key)");
            change = true;
        }
        if (intent.hasExtra("pair")) LinkService.pair(context, intent.getStringExtra("pair"));
        for (String k : new String[] { "testPhone", "testHotspot", "testLan" }) {
            if (intent.hasExtra(k)) { p.setTest(k, intent.getStringExtra(k)); change = true; }
        }
        if (intent.hasExtra("wireless")) { p.setWireless(intent.getBooleanExtra("wireless", true)); change = true; }
        if (intent.hasExtra("wired")) { p.setWired(intent.getBooleanExtra("wired", false)); change = true; }
        if (intent.hasExtra("wiredWay")) { p.setWiredWay(intent.getStringExtra("wiredWay")); change = true; }
        if (intent.hasExtra("legacyWiredWay")) { p.setLegacyWiredWay(intent.getStringExtra("legacyWiredWay")); change = true; }
        // 0.2.0's switches: on = wired ticked with that way; off = wired not ticked if that was the way
        for (String k : new String[] { "phoneWifiOn", "hotspotOn" }) {
            if (!intent.hasExtra(k)) continue;
            String way = k.equals("hotspotOn") ? Ways.CAR : Ways.PRIVATE;
            if (intent.getBooleanExtra(k, false)) { p.setWired(true); p.setWiredWay(way); }
            else if (way.equals(p.wiredWay())) p.setWired(false);
            change = true;
        }
        if (intent.hasExtra("on")) { p.setOn(intent.getBooleanExtra("on", false)); change = true; }
        if (change) {
            AppLog.write("settings changed over ADB");
            if (p.on() || LinkService.isRunning()) LinkService.start(context, LinkService.ACTION_SETTINGS);
        }
        if (intent.getBooleanExtra("retry", false)) LinkService.start(context, LinkService.ACTION_RETRY);
        if (intent.getBooleanExtra("hotspotNow", false)) LinkService.start(context, LinkService.ACTION_HOTSPOT);
        setResultCode(1);
        setResultData("ok");
    }
}
