package dev.autotether.phone;

import android.companion.AssociationInfo;
import android.companion.CompanionDeviceService;
import android.companion.DevicePresenceEvent;

import java.util.HashMap;
import java.util.Map;

/**
 * The trigger. Android (CompanionDeviceManager) binds this service when the car's Bluetooth connects
 * and unbinds it when it goes; nothing of AutoTether runs otherwise. While bound, CarWatch looks for
 * the car's Wi-Fi. The association also lets the app start its foreground service from the
 * background (REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND).
 */
public final class CarPresenceService extends CompanionDeviceService {
    private static final int BT = 1, BLE = 2, OTHER = 4;
    /** What is connected of each car (association id). */
    private final Map<Integer, Integer> cars = new HashMap<>();

    @Override
    public void onDevicePresenceEvent(DevicePresenceEvent e) {      // Android 16 and later
        int id = e.getAssociationId(), bit;
        boolean on;
        switch (e.getEvent()) {
            case DevicePresenceEvent.EVENT_BT_CONNECTED: bit = BT; on = true; break;
            case DevicePresenceEvent.EVENT_BT_DISCONNECTED: bit = BT; on = false; break;
            case DevicePresenceEvent.EVENT_BLE_APPEARED: bit = BLE; on = true; break;
            case DevicePresenceEvent.EVENT_BLE_DISAPPEARED: bit = BLE; on = false; break;
            case DevicePresenceEvent.EVENT_SELF_MANAGED_APPEARED: bit = OTHER; on = true; break;
            case DevicePresenceEvent.EVENT_SELF_MANAGED_DISAPPEARED: bit = OTHER; on = false; break;
            default: return;
        }
        App.app.log("car presence event " + e.getEvent());
        update(id, bit, on);
    }

    @Override
    public void onDeviceAppeared(AssociationInfo info) {             // Android 13 to 15
        App.app.log("car appeared");
        update(info.getId(), OTHER, true);
    }

    @Override
    public void onDeviceDisappeared(AssociationInfo info) {
        App.app.log("car gone");
        update(info.getId(), OTHER, false);
    }

    private void update(int id, int bit, boolean on) {
        int was = cars.getOrDefault(id, 0), now = on ? was | bit : was & ~bit;
        cars.put(id, now);
        App app = App.app;
        if (now == 0) app.here.remove(id);
        else if (was == 0) { app.here.remove(id); app.here.add(id); }
        app.follow(was == 0 && now != 0);                             // first whose key and Wi-Fi, then look for it
        app.watch.carPresent(!app.here.isEmpty());
    }

    @Override
    public void onCreate() {
        super.onCreate();
        App.app.presenceBound = true;
    }

    @Override
    public void onDestroy() {                                         // Android has unbound it
        App.app.presenceBound = false;
        App.app.here.clear();
        App.app.watch.carPresent(false);                              // also runs the idle check
        super.onDestroy();
    }
}
