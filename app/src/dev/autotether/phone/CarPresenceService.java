package dev.autotether.phone;

import android.companion.AssociationInfo;
import android.companion.CompanionDeviceService;
import android.companion.DevicePresenceEvent;

/**
 * The trigger. Android (CompanionDeviceManager) binds this service when the car's Bluetooth connects
 * and unbinds it when it goes; nothing of AutoTether runs otherwise. While bound, CarWatch looks for
 * the car's Wi-Fi. The association also lets the app start its foreground service from the
 * background (REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND).
 */
public final class CarPresenceService extends CompanionDeviceService {
    private boolean bt, ble, other;

    @Override
    public void onDevicePresenceEvent(DevicePresenceEvent e) {      // Android 16 and later
        switch (e.getEvent()) {
            case DevicePresenceEvent.EVENT_BT_CONNECTED: bt = true; break;
            case DevicePresenceEvent.EVENT_BT_DISCONNECTED: bt = false; break;
            case DevicePresenceEvent.EVENT_BLE_APPEARED: ble = true; break;
            case DevicePresenceEvent.EVENT_BLE_DISAPPEARED: ble = false; break;
            case DevicePresenceEvent.EVENT_SELF_MANAGED_APPEARED: other = true; break;
            case DevicePresenceEvent.EVENT_SELF_MANAGED_DISAPPEARED: other = false; break;
            default: return;
        }
        App.app.log("car presence event " + e.getEvent());
        update();
    }

    @Override
    public void onDeviceAppeared(AssociationInfo info) {             // Android 13 to 15
        other = true;
        App.app.log("car appeared");
        update();
    }

    @Override
    public void onDeviceDisappeared(AssociationInfo info) {
        other = false;
        App.app.log("car gone");
        update();
    }

    private void update() {
        App.app.watch.carPresent(bt || ble || other);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        App.app.presenceBound = true;
    }

    @Override
    public void onDestroy() {                                         // Android has unbound it
        App.app.presenceBound = false;
        App.app.watch.carPresent(false);                              // also runs the idle check
        super.onDestroy();
    }
}
