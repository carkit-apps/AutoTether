package dev.autotether.phone;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.companion.AssociationInfo;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.companion.ObservingDevicePresenceRequest;
import android.content.Intent;
import android.content.IntentSender;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.format.DateFormat;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The one screen, built in code (no layouts; the look is in Ui): a status card at the top, then the setup as three
 * numbered steps (the car and the pairing with the car app; the permissions; wireless and/or wired Android Auto, two boxes, and
 * for wired, who opens the hotspot), each showing whether it is done and its one next action, then "Advanced" (debug log,
 * session numbers, the log), folded away. Options appear only where they apply. During a cable session the status card says
 * what the phone and the car do, in the same words as the car's screen (Words), with one button when it is this
 * phone's turn.
 */
public final class MainActivity extends Activity {
    private static final int REQ_PERMS = 1, REQ_BG = 2, REQ_ASSOC = 3;
    private static final String LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK";   // Android 17
    private static final String NEARBY_WIFI = Manifest.permission.NEARBY_WIFI_DEVICES;     // the phone's own hotspot

    private App app;
    private CompanionDeviceManager cdm;
    private Ui ui;

    // the status card
    private LinearLayout hero, stats;
    private FrameLayout heroIcon;
    private Button heroButton;
    private TextView heroTitle, heroText, statUp, statDown, statOpen;
    private Switch enabled;
    // step 1
    private Ui.Step stepPair;
    private Ui.Check carLine, codeLine;
    private Button chooseCar, newCode;
    private LinearLayout cars;
    private String carsShown = "";
    // step 2
    private Ui.Step stepPerm;
    private Ui.Check pBt, pNote, pLocal, pWifi, pLoc, pBgLoc;
    private Button grant;
    // step 3
    private Ui.Step stepConn;
    private Ui.Choice cWireless, cWired, cAuto, cOwn, cMine, cCar;
    private LinearLayout wirelessBox, wiredBox, mineBox, carBox;
    private TextView wifi, mineText, carText, usbText;
    private Button forgetWifi, allowTile, enterMine, tryNow, stopTry;
    // advanced
    private LinearLayout advBody;
    private ImageView advChevron;
    private Switch debug;
    private TextView session, carBt, log;

    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); app.main.postDelayed(this, 1000); }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        app = (App) getApplication();
        cdm = getSystemService(CompanionDeviceManager.class);
        ui = new Ui(this);

        LinearLayout col = ui.column();
        int pad = ui.dp(16);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(col);
        col.setPadding(pad, pad, pad, pad);
        scroll.setOnApplyWindowInsetsListener((v, in) -> {      // edge to edge: the cards stay clear of the bars
            Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        getWindow().setDecorFitsSystemWindows(false);
        setContentView(scroll);

        header(col);
        hero(col);
        col.addView(ui.section(getString(R.string.h_setup)), Ui.matchWrap(0, 0));
        stepPair(col);
        stepPerm(col);
        stepConn(col);
        advanced(col);
    }

    // ------------------------------------------------------------------ building the screen (once)

    private void header(LinearLayout col) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(4), ui.dp(6), ui.dp(4), ui.dp(16));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher);
        row.addView(logo, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
        LinearLayout t = ui.column();
        t.setPadding(ui.dp(12), 0, 0, 0);
        TextView name = ui.title(getString(R.string.app_name), 24);
        name.setLetterSpacing(-0.01f);
        t.addView(name);
        t.addView(ui.caption(getString(R.string.tagline)));
        row.addView(t, Ui.weight(1));
        col.addView(row);
    }

    private void hero(LinearLayout col) {
        hero = ui.column();
        hero.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), ui.dp(8));
        LinearLayout top = ui.row();
        top.setGravity(Gravity.TOP);
        heroIcon = ui.iconCircle(R.drawable.i_power, ui.idle, ui.onPrimary, 52, 28);
        top.addView(heroIcon);
        LinearLayout texts = ui.column();
        texts.setPadding(ui.dp(16), ui.dp(2), 0, 0);
        heroTitle = ui.title("", 22);
        heroText = ui.text("", 14.5f, ui.onVar);
        heroText.setPadding(0, ui.dp(4), 0, 0);
        texts.addView(heroTitle);
        texts.addView(heroText);
        top.addView(texts, Ui.weight(1));
        hero.addView(top);

        ViewGroup hb = ui.buttons();
        heroButton = ui.filled("", v -> { if (heroAction != null) act(heroAction); });
        hb.addView(heroButton);
        hero.addView(hb);

        stats = ui.row();
        stats.setPadding(0, ui.dp(16), 0, 0);
        statUp = stat(stats, R.drawable.i_up, getString(R.string.stat_up));
        statDown = stat(stats, R.drawable.i_down, getString(R.string.stat_down));
        statOpen = stat(stats, R.drawable.i_link, getString(R.string.stat_open));
        hero.addView(stats);

        View line = new View(this);
        line.setBackgroundColor(Ui.alpha(ui.on, 0.08f));
        hero.addView(line, Ui.matchWrap(ui.dp(16), 0));
        line.getLayoutParams().height = Math.max(1, ui.dp(1));
        enabled = new Switch(this);
        enabled.setText(R.string.enabled);
        enabled.setTextSize(16);
        enabled.setTypeface(Ui.MEDIUM);
        enabled.setTextColor(ui.on);
        enabled.setMinHeight(ui.dp(56));
        enabled.setOnCheckedChangeListener((v, on) -> { if (on != app.prefs.enabled()) setEnabled(on); });
        hero.addView(enabled, Ui.matchWrap(0, 0));
        col.addView(hero, Ui.matchWrap(0, 0));
    }

    private TextView stat(LinearLayout parent, int icon, String label) {
        LinearLayout box = ui.column();
        box.setBackground(ui.round(Ui.alpha(ui.surface, 0.7f), 16, 0, 0));
        box.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        LinearLayout head = ui.row();
        head.addView(ui.icon(icon, ui.onVar, 14));
        TextView l = ui.text(label, 12, ui.onVar);
        l.setPadding(ui.dp(4), 0, 0, 0);
        head.addView(l);
        box.addView(head);
        TextView v = ui.title("", 17);
        box.addView(v);
        LinearLayout.LayoutParams p = Ui.weight(1);
        if (parent.getChildCount() > 0) p.setMarginStart(ui.dp(8));
        parent.addView(box, p);
        return v;
    }

    private void stepPair(LinearLayout col) {
        stepPair = ui.new Step(1, getString(R.string.step_pair));
        stepPair.body.addView(ui.caption(getString(R.string.step_pair_d)), Ui.matchWrap(0, ui.dp(6)));
        carLine = ui.new Check();
        codeLine = ui.new Check();
        stepPair.body.addView(carLine.view);
        stepPair.body.addView(codeLine.view);
        cars = ui.column();
        stepPair.body.addView(cars);
        ViewGroup btns = ui.buttons();
        chooseCar = ui.filled(getString(R.string.choose_car), v -> chooseCar());
        newCode = ui.filled(getString(R.string.new_code), v -> newCode());
        btns.addView(chooseCar);
        btns.addView(newCode);
        stepPair.body.addView(btns);
        col.addView(stepPair.view, Ui.matchWrap(0, ui.dp(12)));
    }

    private void stepPerm(LinearLayout col) {
        stepPerm = ui.new Step(2, getString(R.string.step_perm));
        stepPerm.body.addView(ui.caption(getString(R.string.step_perm_d)), Ui.matchWrap(0, ui.dp(6)));
        pBt = check(stepPerm.body);
        pNote = check(stepPerm.body);
        pLocal = check(stepPerm.body);
        pWifi = check(stepPerm.body);
        pLoc = check(stepPerm.body);
        pBgLoc = check(stepPerm.body);
        ViewGroup btns = ui.buttons();
        grant = ui.filled(getString(R.string.grant), v -> askPermissions());
        btns.addView(grant);
        stepPerm.body.addView(btns);
        col.addView(stepPerm.view, Ui.matchWrap(0, ui.dp(12)));
    }

    private Ui.Check check(LinearLayout parent) {
        Ui.Check c = ui.new Check();
        parent.addView(c.view);
        return c;
    }

    private void stepConn(LinearLayout col) {
        stepConn = ui.new Step(3, getString(R.string.step_conn));
        stepConn.fixedOpen();                 // the choice is also the everyday setting
        LinearLayout body = stepConn.body;
        body.addView(ui.caption(getString(R.string.conn_hint)), Ui.matchWrap(0, ui.dp(6)));
        cWireless = ui.new Choice(R.drawable.i_wifi, getString(R.string.conn_wireless), getString(R.string.conn_wireless_d), getString(R.string.recommended), v -> setWireless(!app.prefs.wireless())).box();
        body.addView(cWireless.view, Ui.matchWrap(ui.dp(4), ui.dp(8)));
        wirelessBox = ui.column();
        wirelessBox.setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(8));
        TextView h = ui.title(getString(R.string.h_wifi), 14.5f);
        wirelessBox.addView(h);
        wifi = ui.caption("");
        wirelessBox.addView(wifi);
        ViewGroup wb = ui.buttons();
        wb.addView(ui.tonal(getString(R.string.learn_wifi), v -> learnWifi()));
        forgetWifi = ui.outlined(getString(R.string.forget_wifi), v -> { app.prefs.carWifi(null, null); refresh(); });
        wb.addView(forgetWifi);
        wirelessBox.addView(wb);
        body.addView(wirelessBox, Ui.matchWrap(0, ui.dp(8)));

        cWired = ui.new Choice(R.drawable.i_usb, getString(R.string.conn_wired), getString(R.string.conn_wired_d), null, v -> setWired(!app.prefs.wired())).box();
        body.addView(cWired.view, Ui.matchWrap(0, ui.dp(8)));

        wiredBox = ui.column();
        wiredBox.setPadding(ui.dp(4), ui.dp(4), 0, 0);
        wiredBox.addView(ui.section(getString(R.string.h_wired_how)));
        cAuto = choice(R.drawable.i_link, Words.AUTO, getString(R.string.recommended));
        cOwn = choice(R.drawable.i_key, Words.OWN, null);
        cMine = choice(R.drawable.i_hotspot, Words.HOTSPOT, null);
        mineBox = modeBox(wiredBox);
        mineText = ui.caption("");
        mineBox.addView(mineText);
        ViewGroup pb = ui.buttons();
        enterMine = ui.filled("", v -> enterHotspot(true));
        pb.addView(enterMine);
        pb.addView(ui.outlined(getString(R.string.hs_open_settings), v -> act(Words.B_HOTSPOT)));
        allowTile = ui.outlined(getString(R.string.hs_allow_tile), v -> allowTile());
        pb.addView(allowTile);
        mineBox.addView(pb);
        cCar = choice(R.drawable.i_car, Words.CARS, null);
        carBox = modeBox(wiredBox);
        carText = ui.caption("");
        carBox.addView(carText);
        ViewGroup cb = ui.buttons();
        cb.addView(ui.outlined(getString(R.string.set_hotspot), v -> enterHotspot(false)));
        carBox.addView(cb);

        usbText = ui.caption("");
        usbText.setPadding(ui.dp(4), ui.dp(4), 0, 0);
        wiredBox.addView(usbText);
        ViewGroup tb = ui.buttons();
        tryNow = ui.tonal(getString(R.string.try_now), v -> tryNow());
        stopTry = ui.tonal(getString(R.string.try_stop), v -> { ProxyService.endCable("stopped on the screen", true); refresh(); });
        tb.addView(tryNow);
        tb.addView(stopTry);
        wiredBox.addView(tb);
        body.addView(wiredBox);
        col.addView(stepConn.view, Ui.matchWrap(0, ui.dp(12)));
    }

    /** One of the four choices for the cable (the words are the car's as well). */
    private Ui.Choice choice(int icon, String c, String badge) {
        Ui.Choice x = ui.new Choice(icon, Words.choiceTitle(c), Words.choiceText(c), badge, v -> choose(c));
        wiredBox.addView(x.view, Ui.matchWrap(0, ui.dp(8)));
        return x;
    }

    /** The details of one wired way, shown under its card only while it is the chosen one. */
    private LinearLayout modeBox(LinearLayout parent) {
        LinearLayout b = ui.column();
        b.setBackground(ui.round(ui.surfaceAlt, 16, 0, 0));
        b.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(14));
        parent.addView(b, Ui.matchWrap(0, ui.dp(10)));
        return b;
    }

    private void advanced(LinearLayout col) {
        LinearLayout card = ui.card();
        LinearLayout head = ui.row();
        head.setClickable(true);
        head.addView(ui.iconCircle(R.drawable.i_tune, ui.idleSoft, ui.onVar, 30, 18));
        LinearLayout t = ui.column();
        t.setPadding(ui.dp(14), 0, 0, 0);
        t.addView(ui.title(getString(R.string.h_advanced), 17));
        t.addView(ui.caption(getString(R.string.advanced_d)));
        head.addView(t, Ui.weight(1));
        advChevron = ui.icon(R.drawable.i_expand, ui.onVar, 24);
        head.addView(advChevron);
        card.addView(head);
        advBody = ui.column();
        advBody.setPadding(0, ui.dp(10), 0, 0);
        advBody.setVisibility(View.GONE);
        head.setOnClickListener(v -> {
            boolean open = advBody.getVisibility() != View.VISIBLE;
            Ui.show(advBody, open);
            advChevron.setImageResource(open ? R.drawable.i_collapse : R.drawable.i_expand);
            if (open) refresh();
        });

        debug = new Switch(this);
        debug.setText(R.string.debug);
        debug.setTextSize(15);
        debug.setTextColor(ui.on);
        debug.setMinHeight(ui.dp(48));
        debug.setOnCheckedChangeListener((v, on) -> {
            app.prefs.debug(on);
            ProxyService s = ProxyService.current();
            if (s != null) s.setDebug(on);
        });
        advBody.addView(debug, Ui.matchWrap(0, 0));
        advBody.addView(ui.title(getString(R.string.h_session), 14.5f), Ui.matchWrap(ui.dp(8), 0));
        session = ui.caption("");
        advBody.addView(session);
        carBt = ui.caption("");
        advBody.addView(carBt, Ui.matchWrap(ui.dp(4), 0));
        advBody.addView(ui.title(getString(R.string.h_log), 14.5f), Ui.matchWrap(ui.dp(12), ui.dp(6)));
        log = ui.text("", 11.5f, ui.onVar);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        log.setBackground(ui.round(ui.surfaceAlt, 12, 0, 0));
        log.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        advBody.addView(log, Ui.matchWrap(0, 0));
        ViewGroup ab = ui.buttons();
        ab.addView(ui.outlined(getString(R.string.hs_app_info), v -> appInfo()));
        advBody.addView(ab);
        String ver = "?";
        try { PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0); ver = pi.versionName; } catch (PackageManager.NameNotFoundException ignored) { }
        TextView vt = ui.text(getString(R.string.version, ver), 12, ui.onVar);
        advBody.addView(vt, Ui.matchWrap(ui.dp(14), 0));
        card.addView(advBody);
        col.addView(card, Ui.matchWrap(ui.dp(4), ui.dp(8)));
    }

    @Override
    protected void onStart() {
        super.onStart();
        app.uiVisible++;
        app.idleCheck();
        app.pairs.update();
        app.call.update();
        adoptAssociation();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ProxyService s = ProxyService.current();
        if (s != null && s.cable() != null) s.cable().plan.changed();      // back from a settings screen, perhaps
        app.main.post(tick);
    }

    @Override
    protected void onPause() {
        app.main.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onStop() {
        app.uiVisible--;
        app.idleCheck();
        app.pairs.update();
        app.call.update();
        super.onStop();
    }

    // ------------------------------------------------------------------ status (every second while the screen is in front)

    /** What the status card's button does now (a Words action), or null. */
    private String heroAction;

    private void refresh() {
        Prefs p = app.prefs;
        ProxyService s = ProxyService.current();
        AssociationInfo a = association();
        Cable cable = s == null ? null : s.cable();
        String choice = p.choice();
        boolean wireless = p.wireless(), wired = p.wired(), mine = Words.HOTSPOT.equals(choice), carMode = Words.CARS.equals(choice);
        boolean needWifi = wired && (Words.AUTO.equals(choice) || Words.OWN.equals(choice));      // the phone's hotspot for the car
        boolean wantLoc = wireless || !wired;           // the car's Wi-Fi by name: wireless only (assumed while nothing is ticked)

        // step 1: the car and the code
        String carName = a == null ? null : p.carBtName() != null ? p.carBtName()
                : a.getDisplayName() != null ? a.getDisplayName().toString() : getString(R.string.car_unnamed);
        boolean haveCode = p.code() != null;
        carLine.set(a != null ? 1 : 0, a == null ? getString(R.string.pair_car_none) : getString(R.string.pair_car_is, carName));
        String open = app.auth.pairDigits();
        if (open != null) codeLine.set(0, getString(R.string.pair_code_open, open.substring(0, 3) + " " + open.substring(3)));
        else if (haveCode) codeLine.set(1, getString(R.string.pair_code_is, DateFormat.getMediumDateFormat(this).format(p.codeTime()) + " " + DateFormat.getTimeFormat(this).format(p.codeTime())));
        else codeLine.set(0, getString(p.repair() ? R.string.pair_code_repair : R.string.pair_code_none));
        boolean pairDone = a != null && haveCode;
        Ui.set(chooseCar, getString(a == null ? R.string.choose_car : haveCode ? R.string.add_car : R.string.choose_other_car));
        carRows(carName);
        restyle(chooseCar, a == null);
        restyle(newCode, a != null && !haveCode);
        Ui.set(newCode, getString(haveCode ? R.string.pair_again : R.string.new_code));
        pairRefresh();

        // step 2: what the chosen way needs (and what it can use)
        boolean bt = granted(Manifest.permission.BLUETOOTH_CONNECT), note = granted(Manifest.permission.POST_NOTIFICATIONS),
                local = Build.VERSION.SDK_INT < 37 || granted(LOCAL_NETWORK), nearby = granted(NEARBY_WIFI),
                loc = granted(Manifest.permission.ACCESS_FINE_LOCATION), bgLoc = granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION);
        pBt.set(bt ? 1 : 0, getString(R.string.p_bt));
        pNote.set(note ? 1 : 0, getString(R.string.p_note));
        pLocal.set(local ? 1 : 0, getString(R.string.p_local));
        Ui.show(pLocal.view, Build.VERSION.SDK_INT >= 37);
        pWifi.set(nearby ? 1 : 0, getString(R.string.p_wifi));
        Ui.show(pWifi.view, needWifi);
        pLoc.set(loc ? 1 : -1, getString(R.string.p_loc));
        pBgLoc.set(bgLoc ? 1 : -1, getString(R.string.p_bgloc));
        Ui.show(pLoc.view, wantLoc);
        Ui.show(pBgLoc.view, wantLoc);
        int missing = (bt ? 0 : 1) + (note ? 0 : 1) + (local ? 0 : 1) + (nearby || !needWifi ? 0 : 1);
        boolean permDone = missing == 0;
        Ui.show(grant, !permDone || (wantLoc && (!loc || !bgLoc)));
        restyle(grant, !permDone);

        // step 3: wireless and/or wired, and the wired way
        boolean connDone = Wired.connDone(wireless, wired);
        cWireless.setChecked(wireless);
        cWired.setChecked(wired);
        Ui.show(wirelessBox, wireless);
        Ui.set(wifi, p.carSsid() == null ? getString(R.string.wifi_none) : getString(R.string.wifi_is, p.carSsid(), p.carBssid() == null ? "-" : p.carBssid()));
        Ui.show(forgetWifi, p.carSsid() != null);
        Ui.show(wiredBox, wired);
        cAuto.setChecked(Words.AUTO.equals(choice));
        cOwn.setChecked(Words.OWN.equals(choice));
        cMine.setChecked(mine);
        cCar.setChecked(carMode);
        Ui.show(mineBox, mine);
        Ui.show(carBox, carMode);
        if (mine) {
            String[] h = p.myHotspot();
            boolean tileOn = HotspotTileService.enabled(this);
            Ui.set(mineText, (h == null ? getString(R.string.mine_none) : getString(R.string.mine_is, h[0]))
                    + "\n" + getString(app.hotspot.up() ? R.string.hs_now_on : tileOn ? R.string.hs_now_off_tile : R.string.hs_now_off));
            Ui.set(enterMine, getString(h == null ? R.string.mine_enter : R.string.mine_change));
            restyle(enterMine, h == null);
            Ui.show(allowTile, !tileOn);
        } else if (carMode) {
            String[] h = p.carHotspot();
            Ui.set(carText, h == null ? getString(R.string.cars_none) : getString(R.string.cars_is, h[0]));
        }
        boolean trying = cable != null && cable.plan.forced();
        Ui.show(tryNow, p.enabled() && !trying);
        Ui.show(stopTry, trying);
        Ui.show(usbText, wired && app.carPresent);
        if (wired && app.carPresent) Ui.set(usbText, getString(app.watch.accessory() ? R.string.wired_usb_yes : R.string.wired_usb_no));

        int done = (pairDone ? 1 : 0) + (permDone ? 1 : 0) + (connDone ? 1 : 0);
        int current = !pairDone ? 1 : !permDone ? 2 : !connDone ? 3 : 0;
        stepPair.state(pairDone, current == 1, pairDone ? getString(R.string.sum_pair_done, carName) : getString(R.string.sum_pair_todo));
        stepPerm.state(permDone, current == 2, permDone ? getString(R.string.sum_perm_done) : getString(R.string.sum_perm_todo, missing));
        String way = Words.choiceTitle(choice).toLowerCase(Locale.getDefault());
        stepConn.state(connDone, current == 3, !connDone ? getString(R.string.sum_conn_todo) : !wired ? getString(R.string.sum_conn_wireless)
                : getString(wireless ? R.string.sum_conn_both : R.string.sum_conn_wired, way));

        // the status card
        enabled.setChecked(p.enabled());
        int tone, icon;
        String title, text;
        boolean serving = s != null && s.server() != null;
        String code = cable == null ? null : cable.code();
        heroAction = null;
        if (!p.enabled()) { tone = 0; icon = R.drawable.i_power; title = getString(R.string.hero_off); text = getString(R.string.hero_off_s); }
        else if (code != null) {
            Words.W w = Words.of(code);
            tone = w.kind == Words.GOOD ? 3 : w.kind == Words.PROBLEM ? 1 : 2;
            icon = w.kind == Words.GOOD ? R.drawable.i_share : w.kind == Words.PROBLEM ? R.drawable.i_info : R.drawable.i_link;
            title = w.title;
            text = w.lines();
            if (w.here(true)) { heroAction = w.action; Ui.set(heroButton, w.button); }
        }
        else if (serving) { tone = 3; icon = R.drawable.i_share; title = getString(R.string.hero_sharing); text = getString(R.string.st_serving, s.listenText(), s.carText(), s.upstreamText()); }
        else if (s != null) { tone = 2; icon = R.drawable.i_link; title = getString(R.string.hero_connecting); text = getString(R.string.starting); }
        else if (current != 0) {
            tone = 1; icon = R.drawable.i_info; title = getString(R.string.hero_setup);
            String next = (current == 1 ? stepPair : current == 2 ? stepPerm : stepConn).title.getText().toString();
            text = getString(R.string.hero_setup_s, done, 3, next.toLowerCase(Locale.getDefault()).replace("?", ""));
        }
        else if (app.carPresent) {
            tone = 2; icon = R.drawable.i_car; title = getString(R.string.hero_car);
            text = getString(!wireless ? R.string.st_car_cable : wired ? R.string.st_car_either : R.string.st_car_here);
        }
        else { tone = 2; icon = R.drawable.i_wait; title = getString(R.string.hero_ready); text = getString(R.string.st_waiting); }
        int fill = tone == 0 ? ui.idle : tone == 1 ? ui.warn : tone == 2 ? ui.primary : ui.good;
        int soft = tone == 0 ? ui.idleSoft : tone == 1 ? ui.warnSoft : tone == 2 ? ui.primarySoft : ui.goodSoft;
        if (!Integer.valueOf(soft).equals(hero.getTag())) { hero.setBackground(ui.round(soft, 28, 0, 0)); hero.setTag(soft); }
        Ui.recolor(heroIcon, icon, fill, ui.onPrimary);
        Ui.set(heroTitle, title);
        Ui.set(heroText, text);
        Ui.show(heroButton, heroAction != null);
        Ui.show((View) heroButton.getParent(), heroAction != null);
        Ui.show(stats, serving);
        if (serving) {
            ProxyServer x = s.server();
            Ui.set(statUp, bytes(x.bytesUp.get()));
            Ui.set(statDown, bytes(x.bytesDown.get()));
            Ui.set(statOpen, String.valueOf(x.active.get()));
        }

        // advanced (only while open)
        if (advBody.getVisibility() == View.VISIBLE) {
            debug.setChecked(p.debug());
            StringBuilder ss = new StringBuilder();
            if (serving) {
                ProxyServer x = s.server();
                ss.append(getString(R.string.sess_now, bytes(x.bytesUp.get()), bytes(x.bytesDown.get()), x.active.get(), x.connectionsTotal.get(), x.refused.get()));
            }
            if (p.lastSession() != null) ss.append(ss.length() > 0 ? "\n" : "").append(getString(R.string.sess_last, p.lastSession()));
            if (p.lastProblem() != null) ss.append(ss.length() > 0 ? "\n" : "").append(getString(R.string.sess_problem, p.lastProblem()));
            Ui.set(session, ss.length() == 0 ? getString(R.string.sess_none) : ss);
            Ui.show(carBt, a != null);
            if (a != null) Ui.set(carBt, getString(R.string.car_bt, carName, String.valueOf(a.getDeviceMacAddress())));
            Ui.set(log, app.logText(40));
        }
    }

    /** The step's next action is filled; once done, the same button turns quiet (tonal). */
    private void restyle(Button b, boolean main) {
        if (Boolean.valueOf(main).equals(b.getTag())) return;
        b.setTag(main);
        int fill = main ? ui.primary : ui.primarySoft, fg = main ? ui.onPrimary : ui.primary;
        b.setTextColor(fg);
        b.setBackground(ui.pressable(ui.round(fill, 22, 0, 0), 22, Ui.alpha(fg, 0.18f)));
    }

    private boolean granted(String perm) { return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED; }

    static String bytes(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(Locale.ROOT, "%.1f KB", b / 1024.0);
        if (b < 1024L * 1024 * 1024) return String.format(Locale.ROOT, "%.1f MB", b / (1024.0 * 1024));
        return String.format(Locale.ROOT, "%.2f GB", b / (1024.0 * 1024 * 1024));
    }

    private void appInfo() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
    }

    // ------------------------------------------------------------------ step 3: the choices

    /** Wireless Android Auto ticked or not (setup step 3; wired may be ticked as well). */
    private void setWireless(boolean on) {
        app.prefs.wireless(on);
        app.log(on ? "wireless Android Auto: ticked" : "wireless Android Auto: not ticked");
        app.watch.settingsChanged();
        refresh();
    }

    /** Wired Android Auto ticked or not (setup step 3; wireless may be ticked as well). */
    private void setWired(boolean on) {
        app.prefs.wired(on);
        app.log(on ? "wired Android Auto: ticked" : "wired Android Auto: not ticked");
        app.watch.settingsChanged();
        HotspotTileService.check();
        refresh();
    }

    // ------------------------------------------------------------------ on / off

    private void setEnabled(boolean on) {
        app.prefs.enabled(on);
        app.log(on ? "switched on" : "switched off");
        observe(on);
        if (on) {
            if (app.carPresent) app.watch.carPresent(true);
        } else {
            app.watch.stop();
            stopService(new Intent(this, ProxyService.class));
        }
        HotspotTileService.check();
        refresh();
    }

    // ------------------------------------------------------------------ the car (Bluetooth, via the companion device manager)

    private AssociationInfo association() {
        return association(app.prefs.assocId());
    }

    private AssociationInfo association(int id) {
        for (AssociationInfo a : cdm.getMyAssociations()) if (a.getId() == id) return a;
        return null;
    }

    /** With several cars: each of them, the one in use first, with "Forget". Built again only when something in it changed. */
    private void carRows(String inUse) {
        List<Map<String, String>> others = app.prefs.otherCars();
        StringBuilder sig = new StringBuilder();
        if (!others.isEmpty()) sig.append(app.prefs.assocId()).append(inUse).append(app.prefs.code() != null).append(app.here).append(app.prefs.othersText());
        if (sig.toString().equals(carsShown)) return;
        carsShown = sig.toString();
        cars.removeAllViews();
        if (others.isEmpty()) return;
        cars.addView(ui.title(getString(R.string.h_cars), 14.5f), Ui.matchWrap(ui.dp(12), 0));
        cars.addView(ui.caption(getString(R.string.cars_hint)), Ui.matchWrap(0, ui.dp(2)));
        carRow(app.prefs.assocId(), inUse == null ? getString(R.string.car_unnamed) : inUse, app.prefs.code() != null, true);
        for (Map<String, String> c : others) carRow(CarBook.id(c), c.get("carBtName") != null ? c.get("carBtName") : getString(R.string.car_unnamed), c.get("key") != null, false);
    }

    private void carRow(int id, String name, boolean paired, boolean inUse) {
        LinearLayout row = ui.row();
        row.setBackground(ui.round(ui.surfaceAlt, 16, 0, 0));
        row.setPadding(ui.dp(14), ui.dp(8), ui.dp(8), ui.dp(8));
        LinearLayout t = ui.column();
        t.addView(ui.title(name, 15));
        String state = getString(paired ? R.string.car_paired : R.string.car_not_paired);
        t.addView(ui.caption(app.here.contains(id) ? getString(R.string.car_here, state) : inUse ? getString(R.string.car_shown, state) : state));
        row.addView(t, Ui.weight(1));
        row.addView(ui.outlined(getString(R.string.forget_car), v -> forgetCar(id, name)));
        if (!inUse) {
            row.setContentDescription(getString(R.string.car_show, name));
            row.setOnClickListener(v -> {
                if (app.service != null) { Toast.makeText(this, R.string.car_busy, Toast.LENGTH_LONG).show(); return; }
                app.auth.closePairing();
                app.useCar(id);
                refresh();
            });
        }
        cars.addView(row, Ui.matchWrap(ui.dp(6), 0));
    }

    private void forgetCar(int id, String name) {
        new AlertDialog.Builder(this).setTitle(getString(R.string.forget_car_q, name)).setMessage(R.string.forget_car_d)
                .setPositiveButton(R.string.forget_car_yes, (d, w) -> {
                    boolean inUse = id == app.prefs.assocId();
                    if (inUse && app.service != null) stopService(new Intent(this, ProxyService.class));
                    if (inUse) app.auth.closePairing();
                    drop(id);
                    app.prefs.forgetCar(id);
                    app.log("a car was forgotten: " + name);
                    if (inUse) app.carChanged();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null).show();
    }

    /** An association that is not needed any more. */
    private void drop(int id) {
        observe(id, false);
        app.here.remove(id);
        try { cdm.disassociate(id); } catch (RuntimeException ignored) { }
    }

    /** An association made outside the screen (another install, the test's adb command) is taken over. */
    private void adoptAssociation() {
        List<AssociationInfo> mine = new ArrayList<>(cdm.getMyAssociations());
        if (association() != null) {
            CarBook others = new CarBook(app.prefs.othersText());
            for (AssociationInfo a : mine) {
                if (a.getId() == app.prefs.assocId() || others.find(a.getId()) != null) continue;
                app.prefs.addCar(a.getId(), String.valueOf(a.getDeviceMacAddress()));
                app.log("another car: association " + a.getId());
                if (app.prefs.enabled()) observe(a.getId(), true);
            }
            return;
        }
        mine.removeIf(x -> new CarBook(app.prefs.othersText()).find(x.getId()) != null);
        if (mine.isEmpty()) return;
        AssociationInfo a = mine.get(mine.size() - 1);
        app.prefs.car(a.getId(), String.valueOf(a.getDeviceMacAddress()), null);
        app.log("using association " + a.getId());
        if (app.prefs.enabled()) observe(true);
    }

    private void chooseCar() {
        if (!granted(Manifest.permission.BLUETOOTH_CONNECT)) {
            requestPermissions(new String[] {Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERMS);
            return;
        }
        BluetoothAdapter ad = getSystemService(BluetoothManager.class).getAdapter();
        Set<BluetoothDevice> bonded = ad == null ? null : ad.getBondedDevices();
        if (bonded == null || bonded.isEmpty()) {
            new AlertDialog.Builder(this).setMessage(R.string.no_bonded).setPositiveButton(android.R.string.ok, null).show();
            return;
        }
        final List<BluetoothDevice> list = new ArrayList<>(bonded);
        String[] names = new String[list.size()];
        for (int i = 0; i < names.length; i++) names[i] = list.get(i).getName() + "\n" + list.get(i).getAddress();
        new AlertDialog.Builder(this).setTitle(R.string.choose_car).setItems(names, (d, i) -> associate(list.get(i))).show();
    }

    private void associate(BluetoothDevice d) {
        String name = d.getName();
        AssociationRequest req = new AssociationRequest.Builder()
                .addDeviceFilter(new BluetoothDeviceFilter.Builder().setAddress(d.getAddress()).build())
                .setSingleDevice(true)
                .build();
        cdm.associate(req, getMainExecutor(), new CompanionDeviceManager.Callback() {
            @Override public void onAssociationPending(IntentSender s) { launch(s); }
            @Override public void onDeviceFound(IntentSender s) { launch(s); }
            @Override public void onAssociationCreated(AssociationInfo info) {
                app.auth.closePairing();
                int old = app.prefs.chooseCar(info.getId(), d.getAddress(), name);
                if (old != -1) drop(old);
                app.carChanged();
                app.log("car chosen: " + name);
                if (app.prefs.enabled()) observe(true);
                refresh();
            }
            @Override public void onFailure(CharSequence error) {
                Toast.makeText(MainActivity.this, String.valueOf(error), Toast.LENGTH_LONG).show();
            }
        });
    }

    private void launch(IntentSender s) {
        try { startIntentSenderForResult(s, REQ_ASSOC, null, 0, 0, 0); } catch (IntentSender.SendIntentException e) { app.log("association: " + e); }
    }

    /** Asks Android to bind CarPresenceService whenever a car's Bluetooth is connected (or stop doing so). */
    private void observe(boolean on) {
        observe(app.prefs.assocId(), on);
        for (Map<String, String> c : app.prefs.otherCars()) observe(CarBook.id(c), on);
    }

    private void observe(int id, boolean on) {
        AssociationInfo a = association(id);
        if (a == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 36) {
                ObservingDevicePresenceRequest r = new ObservingDevicePresenceRequest.Builder().setAssociationId(a.getId()).build();
                if (on) cdm.startObservingDevicePresence(r); else cdm.stopObservingDevicePresence(r);
            } else {
                String mac = String.valueOf(a.getDeviceMacAddress());
                if (on) cdm.startObservingDevicePresence(mac); else cdm.stopObservingDevicePresence(mac);
            }
            app.log((on ? "watching" : "not watching") + " for the car's Bluetooth");
        } catch (Exception e) {
            app.log("presence: " + e);
        }
    }

    // ------------------------------------------------------------------ the car's Wi-Fi

    private void learnWifi() {
        if (!granted(Manifest.permission.ACCESS_FINE_LOCATION)) {
            requestPermissions(new String[] {Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_PERMS);
            return;
        }
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        Map<Network, CarWatch.Seen> seen = new LinkedHashMap<>();
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
            @Override public void onCapabilitiesChanged(Network n, NetworkCapabilities caps) { seen.put(n, CarWatch.read(caps)); }
            @Override public void onLost(Network n) { seen.remove(n); }
        };
        cm.registerNetworkCallback(CarWatch.wifiRequest(), cb, app.main);
        app.main.postDelayed(() -> {
            try { cm.unregisterNetworkCallback(cb); } catch (IllegalArgumentException ignored) {}
            final List<CarWatch.Seen> list = new ArrayList<>();
            for (CarWatch.Seen s : seen.values()) if (s.ssid != null) list.add(s);
            if (list.isEmpty()) {
                new AlertDialog.Builder(this).setMessage(seen.isEmpty() ? R.string.learn_none : R.string.learn_unreadable)
                        .setPositiveButton(android.R.string.ok, null).show();
                return;
            }
            String[] items = new String[list.size()];
            for (int i = 0; i < items.length; i++) {
                CarWatch.Seen s = list.get(i);
                items[i] = s.ssid + "\n" + (s.bssid == null ? "-" : s.bssid) + "  " + getString(s.validated ? R.string.has_internet : R.string.no_internet);
            }
            new AlertDialog.Builder(this).setTitle(R.string.learn_wifi).setItems(items, (d, i) -> {
                CarWatch.Seen s = list.get(i);
                new AlertDialog.Builder(this).setMessage(getString(R.string.learn_confirm, s.ssid))
                        .setPositiveButton(android.R.string.ok, (d2, w) -> { app.prefs.carWifi(s.ssid, s.bssid); app.log("car Wi-Fi learnt"); refresh(); })
                        .setNegativeButton(android.R.string.cancel, null).show();
            }).show();
        }, 1500);
    }

    // ------------------------------------------------------------------ Android Auto on the cable

    /** Name and password of the phone's ordinary hotspot (mine) or of the car's: Android shows neither to an app. */
    private void enterHotspot(boolean mine) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(ui.caption(getString(mine ? R.string.mine_why : R.string.cars_why)), Ui.matchWrap(0, dp(8)));
        String[] was = mine ? app.prefs.myHotspot() : app.prefs.carHotspot();
        EditText name = new EditText(this), pass = new EditText(this);
        name.setHint(R.string.hotspot_name);
        name.setSingleLine(true);
        pass.setHint(R.string.hotspot_pass);
        pass.setSingleLine(true);
        pass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        if (was != null) { name.setText(was[0]); pass.setText(was[1]); }
        box.addView(name);
        box.addView(pass);
        AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle(mine ? R.string.mine_title : R.string.set_hotspot).setView(box)
                .setPositiveButton(R.string.save, null).setNegativeButton(android.R.string.cancel, null);
        if (mine) b.setNeutralButton(R.string.mine_look, null);
        else if (was != null) b.setNeutralButton(R.string.forget_wifi, (d, w) -> { app.prefs.carHotspot(null, null); cableChanged(); });
        AlertDialog d = b.show();
        if (mine) d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> act(Words.B_HOTSPOT));     // (the dialog stays, to come back to)
        d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String ssid = Wired.ssid(name.getText().toString()), pw = Wired.password(pass.getText().toString());
            if (ssid == null) { name.setError(getString(R.string.hotspot_bad_name)); return; }
            if (pw == null) { pass.setError(getString(R.string.hotspot_bad_pass)); return; }
            if (mine) app.prefs.myHotspot(ssid, pw); else app.prefs.carHotspot(ssid, pw);
            app.log((mine ? "the phone's" : "the car's") + " hotspot entered (" + (pw.isEmpty() ? "open" : "with a password") + ")");
            d.dismiss();
            cableChanged();
        });
    }

    private void cableChanged() {
        ProxyService s = ProxyService.current();
        if (s != null && s.cable() != null) s.cable().plan.again();
        refresh();
    }

    /** One of the four choices; a session under way changes over, and the car's screen follows. */
    private void choose(String c) {
        if (c.equals(app.prefs.choice())) return;
        app.choose(c);
        refresh();
        if (Words.HOTSPOT.equals(c) && app.prefs.myHotspot() == null) enterHotspot(true);
    }

    private void tryNow() {
        if (association() == null && app.prefs.testChannel() == null) { chooseCar(); return; }
        if (app.prefs.code() == null) { newCode(); return; }
        ProxyService.cable(this, true);
        refresh();
    }

    /** The one button of a problem (Words). */
    private void act(String action) {
        switch (action) {
            case Words.B_TRY: { ProxyService s = ProxyService.current(); if (s != null && s.cable() != null) s.cable().plan.again(); break; }
            case Words.B_PAIR: newCode(); break;
            case Words.B_GRANT: askPermissions(); break;
            case Words.B_ENTER: enterHotspot(true); break;
            case Words.B_HOTSPOT: startActivity(PhoneHotspot.settingsIntent(this)); break;
            case Words.B_SAVER: open(new Intent("android.settings.DATA_SAVER_SETTINGS")); break;
            case Words.B_DATA: open(new Intent(Settings.ACTION_DATA_ROAMING_SETTINGS)); break;
            default: break;
        }
        refresh();
    }

    private void open(Intent i) {
        try { startActivity(i); } catch (RuntimeException e) { startActivity(new Intent(Settings.ACTION_WIRELESS_SETTINGS)); }
    }

    /** The accessibility service: Google Play's prominent disclosure first, then Android's accessibility settings. */
    private void allowTile() {
        new AlertDialog.Builder(this).setTitle(R.string.hs_disclosure_title).setMessage(R.string.hs_disclosure)
                .setPositiveButton(R.string.hs_agree, (d, w) -> {
                    app.log("tile switch: the user agreed; opening the accessibility settings");
                    startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
                })
                .setNeutralButton(R.string.hs_app_info, (d, w) ->
                        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null))))
                .setNegativeButton(R.string.hs_decline, null).show();
    }

    // ------------------------------------------------------------------ pairing

    private AlertDialog pairDialog;
    private TextView pairDigits, pairState, pairTime;

    /**
     * Pairing with AutoTether on the car: six digits shown here, typed on the car, used once (5 minutes, 3 tries) to
     * agree on a long key (Auth, Pake). The dialog follows what happens, every second.
     */
    private void newCode() {
        // Android 17: without "local network" the car cannot reach the phone on a shared Wi-Fi (the window opens anyway)
        if (Build.VERSION.SDK_INT >= 37 && !granted(LOCAL_NETWORK)) requestPermissions(new String[] {LOCAL_NETWORK}, REQ_PERMS);
        app.auth.openPairing(new SecureRandom());
        app.log("pairing opened: 6 digits shown for AutoTether on the car");
        app.call.update();
        LinearLayout v = ui.column();
        v.setPadding(dp(24), dp(8), dp(24), 0);
        TextView how = ui.text(getString(R.string.code_how), 15, ui.on);
        v.addView(how);
        pairDigits = ui.title("", 44);
        pairDigits.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        pairDigits.setLetterSpacing(0.12f);
        pairDigits.setGravity(android.view.Gravity.CENTER);
        pairDigits.setTextIsSelectable(true);
        pairDigits.setBackground(ui.round(ui.primarySoft, 18, 0, 0));
        pairDigits.setPadding(dp(12), dp(14), dp(12), dp(14));
        v.addView(pairDigits, Ui.matchWrap(dp(16), dp(12)));
        pairState = ui.text("", 15, ui.on);
        pairState.setTypeface(Ui.MEDIUM);
        v.addView(pairState);
        pairTime = ui.caption("");
        v.addView(pairTime, Ui.matchWrap(dp(4), 0));
        v.addView(ui.caption(getString(R.string.code_why)), Ui.matchWrap(dp(12), 0));
        pairDialog = new AlertDialog.Builder(this).setTitle(R.string.code_title).setView(v)
                .setPositiveButton(R.string.code_close, null)
                .setNeutralButton(R.string.code_new, null)
                .setNegativeButton(R.string.code_stop, (d, w) -> { app.auth.closePairing(); app.log("pairing stopped on the screen"); })
                .setOnDismissListener(d -> { pairDialog = null; app.call.update(); refresh(); })
                .show();
        pairDialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(b -> { app.auth.openPairing(new SecureRandom()); pairRefresh(); });
        pairRefresh();
        refresh();
    }

    /** The pairing dialog, as things are now (every second while it shows). */
    private void pairRefresh() {
        if (pairDialog == null) return;
        String d = app.auth.pairDigits(), last = app.auth.pairLast();
        boolean open = d != null || "running".equals(last);
        if (d == null) d = "------";
        Ui.set(pairDigits, open ? d.substring(0, 3) + " " + d.substring(3) : "––– –––");
        pairDigits.setAlpha(open ? 1f : 0.35f);
        String state;
        if ("paired".equals(last)) state = getString(R.string.code_done);
        else if ("running".equals(last)) state = getString(R.string.code_running);
        else if (!open && "expired".equals(last)) state = getString(R.string.code_expired);
        else if (!open) state = getString(R.string.code_used_up);
        else if ("wrong".equals(last)) state = getString(R.string.code_wrong, app.auth.pairTriesLeft());
        else {
            String where = app.pairs.where();
            state = app.call.pairingLine() ? getString(R.string.code_link_bt) : where.isEmpty() ? getString(R.string.code_link_down) : getString(R.string.code_link_up, where);
        }
        Ui.set(pairState, state);
        pairState.setTextColor("paired".equals(last) ? ui.good : "running".equals(last) || (open && !"wrong".equals(last)) ? ui.on : ui.warn);
        long left = Math.max(0, app.auth.pairUntil() - System.currentTimeMillis()) / 1000;
        Ui.set(pairTime, open ? getString(R.string.code_left, (int) (left / 60), (int) (left % 60), app.auth.pairTriesLeft()) : "");
        Ui.show(pairTime, open);
        Ui.show(pairDialog.getButton(AlertDialog.BUTTON_NEGATIVE), open);
        Ui.show(pairDialog.getButton(AlertDialog.BUTTON_NEUTRAL), !"paired".equals(last));
    }

    // ------------------------------------------------------------------ permissions

    /** Asks for what the chosen way needs (and, for wireless, the optional location), then "all the time"; then App info. */
    private void askPermissions() {
        Prefs p = app.prefs;
        boolean wireless = p.wireless(), wired = p.wired(), own = wired && (Words.AUTO.equals(p.choice()) || Words.OWN.equals(p.choice()));
        boolean wantLoc = wireless || !wired;
        List<String> want = new ArrayList<>();
        List<String> ask = new ArrayList<>();
        ask.add(Manifest.permission.BLUETOOTH_CONNECT);
        ask.add(Manifest.permission.POST_NOTIFICATIONS);
        if (wantLoc) { ask.add(Manifest.permission.ACCESS_FINE_LOCATION); ask.add(Manifest.permission.ACCESS_COARSE_LOCATION); }
        if (own) ask.add(NEARBY_WIFI);
        if (Build.VERSION.SDK_INT >= 37) ask.add(LOCAL_NETWORK);
        for (String x : ask) if (!granted(x)) want.add(x);
        if (!want.isEmpty()) { requestPermissions(want.toArray(new String[0]), REQ_PERMS); return; }
        if (wantLoc && !granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)) {
            new AlertDialog.Builder(this).setMessage(R.string.bg_explain)
                    .setPositiveButton(android.R.string.ok, (d, w) -> requestPermissions(new String[] {Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG))
                    .setNegativeButton(android.R.string.cancel, null).show();
            return;
        }
        appInfo();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        ProxyService s = ProxyService.current();
        if (s != null && s.cable() != null) s.cable().plan.changed();
        refresh();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        refresh();
    }

    // ------------------------------------------------------------------ helpers

    private int dp(int v) { return ui.dp(v); }
}
