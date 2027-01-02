package dev.autotether.car;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.VpnService;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONObject;

import java.util.List;

/**
 * The one screen, built in code (the look is in Ui, the same as the phone app's): a status card with the on/off switch,
 * then three numbered steps (the pairing with the phone; VPN or system proxy and what that mode needs; wireless and/or wired
 * Android Auto, two boxes, and for wired whose hotspot is used, the same four choices as on the phone), then "Advanced"
 * (the log), folded away. During a cable session the status card says what the phone and the car do, in the same words as
 * the phone's screen (Words), with one button when it is this car's turn. Wide screens (a car's
 * screen in landscape) get two columns: the status card and Advanced on the left, the three steps on the right. What a
 * mode or way needs appears only while it is the chosen one; switched off, only the header, "Off" and the switch show.
 */
public final class MainActivity extends Activity {
    private static final int VPN_REQUEST = 1, LOCATION_REQUEST = 2;
    private final Handler h = new Handler(Looper.getMainLooper());
    private Prefs prefs;
    private Ui ui;

    private LinearLayout hero, stats;
    private FrameLayout heroIcon;
    private TextView heroTitle, heroText, statOpen, statDown, statUp;
    private Switch swOn;
    private Button lookAgain, heroButton;
    private String heroAction;

    private LinearLayout page, setup, advCard;
    private int pageWide, pageOff;

    private Ui.Step stepCode, stepMode, stepLink;
    private EditText code;
    private boolean codeWasShown;
    private TextView pairNote, pairStatus, repairNote;
    private Button pairButton;
    private LinearLayout phoneList;
    private TextView pairMore;
    private String phonesShown = "";
    private Ui.Choice cVpn, cSystem, lWireless, lWired, lAuto, lOwn, lPhone, lCar;
    private LinearLayout vpnBox, systemBox, wiredBox, carBox;
    private TextView vpnNote, command, hotspotNote, hotspotCommand;
    private Button allowVpn, hotspotAllow, ordinaryAllow;

    private LinearLayout advBody;
    private ImageView advChevron;
    private TextView log;
    private boolean refreshing;
    private final Runnable tick = new Runnable() {
        @Override public void run() { refresh(); h.postDelayed(this, 1000); }
    };

    private boolean builtWide;
    private int builtNight;

    /**
     * A large screen at a low density (a 2560 x 1600 car screen at 160 dpi) is drawn at a higher density (Scale), so
     * text, touch targets, both columns and dialogs come out at the size they have on the screens the layout is made
     * for. Everything of this activity's (its views, its dialogs) goes through these resources.
     */
    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        DisplayMetrics m = base.getResources().getDisplayMetrics();
        Configuration now = base.getResources().getConfiguration();
        layoutScale = Scale.factor(m.widthPixels, m.heightPixels, m.density);
        if (layoutScale <= 1f) return;
        Configuration o = new Configuration();
        o.densityDpi = Math.round(now.densityDpi * layoutScale);
        float d = o.densityDpi / (float) DisplayMetrics.DENSITY_DEFAULT;
        o.screenWidthDp = Math.round(m.widthPixels / d);
        o.screenHeightDp = Math.round(m.heightPixels / d);
        o.smallestScreenWidthDp = Math.min(o.screenWidthDp, o.screenHeightDp);
        applyOverrideConfiguration(o);
    }

    private float layoutScale = 1f;

    /** The manifest keeps the activity on configuration changes (the head unit
     *  changes uiMode often); the screen is built again only when the colours
     *  (night mode) or the one/two column layout would differ. */
    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        boolean wide = getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density >= 1000;
        if ((c.uiMode & Configuration.UI_MODE_NIGHT_MASK) != builtNight || wide != builtWide) recreate();
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        AppLog.init(this);
        prefs = new Prefs(this);
        ui = new Ui(this, 1.25f);

        float widthDp = getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density;
        boolean wide = widthDp >= 1000;
        builtWide = wide;
        builtNight = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout outer = new LinearLayout(this);
        outer.setGravity(Gravity.CENTER_HORIZONTAL);
        // The page takes the focus first, so that the digits field (step 1) only has it, and the keyboard only shows,
        // when tapped; and gets it back when the field folds away.
        outer.setFocusableInTouchMode(true);
        outer.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
        scroll.addView(outer);
        page = wide ? ui.row() : ui.column();
        page.setGravity(Gravity.TOP);
        // (at the bottom more: some cars draw their own bar over the app's window without telling it, the EX5 160 px)
        page.setPadding(ui.dp(28), ui.dp(24), ui.dp(28), ui.dp(24 + 96));
        int screen = getResources().getDisplayMetrics().widthPixels;
        pageWide = Math.min(ui.dp(wide ? 1600 : 960), screen);
        pageOff = Math.min(ui.dp(wide ? 820 : 960), screen);
        outer.addView(page, new LinearLayout.LayoutParams(pageWide, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Wide (a car's screen in landscape): the status and Advanced on the left, the three steps together on the right.
        LinearLayout left = ui.column();
        setup = ui.column();
        if (wide) {
            page.addView(left, Ui.weight(1));
            LinearLayout.LayoutParams rp = Ui.weight(1.15f);
            rp.setMarginStart(ui.dp(24));
            page.addView(setup, rp);
        } else {
            page.addView(left, Ui.matchWrap(0, 0));
            left.addView(setup, Ui.matchWrap(0, 0));
        }

        header(left);
        hero(left);
        TextView h = ui.section(getString(R.string.h_setup));
        if (wide) h.setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(10));
        setup.addView(h);
        stepCode(setup);
        stepMode(setup);
        stepLink(setup);
        advanced(wide ? left : setup);
        setContentView(scroll);
        outer.requestFocus();
    }

    // ------------------------------------------------------------------ building the screen (once)

    private void header(LinearLayout col) {
        LinearLayout row = ui.row();
        row.setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(18));
        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.ic_launcher);
        row.addView(logo, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));
        LinearLayout t = ui.column();
        t.setPadding(ui.dp(14), 0, 0, 0);
        t.addView(ui.title(getString(R.string.app_name), 26));
        t.addView(ui.caption(getString(R.string.tagline)));
        row.addView(t, Ui.weight(1));
        col.addView(row);
    }

    private void hero(LinearLayout col) {
        hero = ui.column();
        hero.setPadding(ui.dp(24), ui.dp(24), ui.dp(24), ui.dp(12));
        LinearLayout top = ui.row();
        top.setGravity(Gravity.TOP);
        heroIcon = ui.iconCircle(R.drawable.i_power, ui.idle, ui.onPrimary, 64, 34);
        top.addView(heroIcon);
        LinearLayout texts = ui.column();
        texts.setPadding(ui.dp(18), 0, 0, 0);
        heroTitle = ui.title("", 24);
        heroText = ui.text("", 15, ui.onVar);
        heroText.setPadding(0, ui.dp(4), 0, 0);
        texts.addView(heroTitle);
        texts.addView(heroText);
        top.addView(texts, Ui.weight(1));
        hero.addView(top);
        stats = ui.row();
        stats.setPadding(0, ui.dp(18), 0, 0);
        statOpen = stat(stats, R.drawable.i_link, getString(R.string.stat_open));
        statDown = stat(stats, R.drawable.i_down, getString(R.string.stat_down));
        statUp = stat(stats, R.drawable.i_up, getString(R.string.stat_up));
        hero.addView(stats);
        ViewGroup b = ui.buttons();
        lookAgain = ui.tonal(getString(R.string.look_again), v -> LinkService.start(this, LinkService.ACTION_RETRY));
        b.addView(lookAgain);
        heroButton = ui.filled("", v -> { if (heroAction != null) act(heroAction); });
        b.addView(heroButton);
        hero.addView(b);
        View line = new View(this);
        line.setBackgroundColor(Ui.alpha(ui.on, 0.08f));
        LinearLayout.LayoutParams lp = Ui.matchWrap(ui.dp(16), 0);
        lp.height = Math.max(1, ui.dp(1));
        hero.addView(line, lp);
        swOn = new Switch(this);
        swOn.setText(getString(R.string.switch_on));
        swOn.setTextSize(19);
        swOn.setTypeface(Ui.MEDIUM);
        swOn.setTextColor(ui.on);
        swOn.setMinHeight(ui.dp(72));
        swOn.setOnCheckedChangeListener((v, on) -> { if (refreshing) return; prefs.setOn(on); changed(); });
        hero.addView(swOn, Ui.matchWrap(0, 0));
        col.addView(hero, Ui.matchWrap(0, 0));
    }

    private TextView stat(LinearLayout parent, int icon, String label) {
        LinearLayout box = ui.column();
        box.setBackground(ui.round(Ui.alpha(ui.surface, 0.7f), 16, 0, 0));
        box.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        LinearLayout head = ui.row();
        head.addView(ui.icon(icon, ui.onVar, 16));
        TextView l = ui.text(label, 12, ui.onVar);
        l.setPadding(ui.dp(4), 0, 0, 0);
        head.addView(l);
        box.addView(head);
        TextView v = ui.title("", 18);
        box.addView(v);
        LinearLayout.LayoutParams p = Ui.weight(1);
        if (parent.getChildCount() > 0) p.setMarginStart(ui.dp(10));
        parent.addView(box, p);
        return v;
    }

    private void stepCode(LinearLayout col) {
        stepCode = ui.new Step(1, getString(R.string.step_code));
        repairNote = ui.text(getString(R.string.code_repair_note), 15, ui.warn);
        repairNote.setTypeface(Ui.MEDIUM);
        stepCode.body.addView(repairNote, Ui.matchWrap(0, ui.dp(10)));
        phoneList = ui.column();
        stepCode.body.addView(phoneList, Ui.matchWrap(0, 0));
        pairMore = ui.title(getString(R.string.pair_more), 15);
        stepCode.body.addView(pairMore, Ui.matchWrap(ui.dp(6), ui.dp(6)));
        code = new EditText(this);
        code.setHint(getString(R.string.code_hint));
        code.setGravity(Gravity.CENTER);
        digitsLook(false);
        code.addTextChangedListener(new android.text.TextWatcher() {     // the hint plain, the digits large and spaced
            @Override public void beforeTextChanged(CharSequence t, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence t, int a, int b, int c) { }
            @Override public void afterTextChanged(android.text.Editable e) { digitsLook(e.length() > 0); }
        });
        code.setTextColor(ui.on);
        code.setHintTextColor(Ui.alpha(ui.onVar, 0.6f));
        code.setSingleLine(true);
        code.setFilters(new android.text.InputFilter[] { new android.text.InputFilter.LengthFilter(Pake.DIGITS) });
        code.setBackground(ui.round(ui.surfaceAlt, 14, ui.outline, 1));
        code.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        code.setInputType(InputType.TYPE_CLASS_NUMBER);
        code.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        code.setOnEditorActionListener((v, id, e) -> { pairNow(); return true; });
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ui.dp(300), ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.topMargin = ui.dp(4);
        stepCode.body.addView(code, cp);
        ViewGroup b = ui.buttons();
        pairButton = ui.filled(getString(R.string.save), v -> pairNow());
        b.addView(pairButton);
        stepCode.body.addView(b);
        pairStatus = ui.title("", 15);
        pairStatus.setPadding(0, ui.dp(12), 0, 0);
        stepCode.body.addView(pairStatus, Ui.matchWrap(0, 0));
        pairNote = ui.caption(getString(R.string.code_note));
        stepCode.body.addView(pairNote, Ui.matchWrap(ui.dp(12), 0));
        col.addView(stepCode.view, Ui.matchWrap(0, ui.dp(14)));
    }

    private void stepMode(LinearLayout col) {
        stepMode = ui.new Step(2, getString(R.string.step_mode));      // folds away once done, like step 1 (tap to open)
        cVpn = ui.new Choice(R.drawable.i_shield, getString(R.string.mode_vpn), getString(R.string.mode_vpn_d), getString(R.string.recommended), v -> setKind(LinkRules.VPN));
        stepMode.body.addView(cVpn.view, Ui.matchWrap(ui.dp(4), ui.dp(10)));
        vpnBox = box(stepMode.body);
        vpnNote = ui.caption("");
        vpnBox.addView(vpnNote);
        ViewGroup vb = ui.buttons();
        allowVpn = ui.filled(getString(R.string.allow_vpn), v -> askVpn());
        vb.addView(allowVpn);
        vpnBox.addView(vb);
        cSystem = ui.new Choice(R.drawable.i_tune, getString(R.string.mode_system), getString(R.string.mode_system_d), null, v -> setKind(LinkRules.SYSTEM));
        stepMode.body.addView(cSystem.view, Ui.matchWrap(0, ui.dp(10)));
        systemBox = box(stepMode.body);
        TextView sn = ui.caption("");
        sn.setTag("note");
        systemBox.addView(sn);
        command = mono();
        systemBox.addView(command, Ui.matchWrap(ui.dp(8), 0));
        col.addView(stepMode.view, Ui.matchWrap(0, ui.dp(14)));
    }

    private void stepLink(LinearLayout col) {
        stepLink = ui.new Step(3, getString(R.string.step_link));
        stepLink.fixedOpen();
        stepLink.body.addView(ui.caption(getString(R.string.link_hint)), Ui.matchWrap(0, ui.dp(8)));
        lWireless = ui.new Choice(R.drawable.i_wifi, getString(R.string.link_wireless), getString(R.string.link_wireless_d), getString(R.string.recommended),
                v -> { prefs.setWireless(!prefs.wireless()); AppLog.write("wireless Android Auto: " + (prefs.wireless() ? "ticked" : "not ticked")); changed(); }).box();
        stepLink.body.addView(lWireless.view, Ui.matchWrap(ui.dp(4), ui.dp(10)));
        lWired = ui.new Choice(R.drawable.i_usb, getString(R.string.link_wired), getString(R.string.link_wired_d), null,
                v -> { prefs.setWired(!prefs.wired()); AppLog.write("wired Android Auto: " + (prefs.wired() ? "ticked" : "not ticked")); changed(); }).box();
        stepLink.body.addView(lWired.view, Ui.matchWrap(0, ui.dp(4)));
        // whose hotspot, under the wired box (indented: it belongs to it): the same four choices as on the phone
        wiredBox = ui.column();
        wiredBox.setPadding(ui.dp(28), 0, 0, 0);
        TextView wh = ui.section(getString(R.string.h_wired_way));
        wh.setPadding(ui.dp(8), ui.dp(10), ui.dp(8), ui.dp(4));
        wiredBox.addView(wh);
        TextView wn = ui.caption(getString(R.string.wired_way_note));
        wn.setPadding(ui.dp(8), 0, ui.dp(8), ui.dp(10));
        wiredBox.addView(wn);
        lAuto = choice(R.drawable.i_link, Words.AUTO, getString(R.string.recommended));
        lOwn = choice(R.drawable.i_key, Words.OWN, null);
        lPhone = choice(R.drawable.i_hotspot, Words.HOTSPOT, null);
        lCar = choice(R.drawable.i_car, Words.CARS, null);
        carBox = box(wiredBox);
        hotspotNote = ui.caption("");
        carBox.addView(hotspotNote);
        ViewGroup hb = ui.buttons();
        hotspotAllow = ui.filled(getString(R.string.hotspot_allow), v -> allowLocation());
        hb.addView(hotspotAllow);
        ordinaryAllow = ui.outlined(getString(R.string.ordinary_allow), v -> allowWriteSettings());
        hb.addView(ordinaryAllow);
        carBox.addView(hb);
        hotspotCommand = mono();
        carBox.addView(hotspotCommand, Ui.matchWrap(ui.dp(8), 0));
        stepLink.body.addView(wiredBox, Ui.matchWrap(0, 0));
        col.addView(stepLink.view, Ui.matchWrap(0, ui.dp(14)));
    }

    private Ui.Choice choice(int icon, String c, String badge) {
        Ui.Choice x = ui.new Choice(icon, Words.choiceTitle(c), Words.choiceText(c), badge, v -> { if (!c.equals(prefs.choice())) { LinkService.choose(this, c); refresh(); } });
        wiredBox.addView(x.view, Ui.matchWrap(0, ui.dp(10)));
        return x;
    }

    private LinearLayout box(LinearLayout parent) {
        LinearLayout b = ui.column();
        b.setBackground(ui.round(ui.surfaceAlt, 16, 0, 0));
        b.setPadding(ui.dp(18), ui.dp(14), ui.dp(18), ui.dp(16));
        parent.addView(b, Ui.matchWrap(0, ui.dp(12)));
        return b;
    }

    private TextView mono() {
        TextView t = ui.text("", 14, ui.on);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextIsSelectable(true);
        t.setBackground(ui.round(ui.surface, 10, ui.outline, 1));
        t.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        return t;
    }

    private void advanced(LinearLayout col) {
        LinearLayout card = ui.card();
        LinearLayout head = ui.row();
        head.setClickable(true);
        head.addView(ui.iconCircle(R.drawable.i_tune, ui.idleSoft, ui.onVar, 36, 20));
        LinearLayout t = ui.column();
        t.setPadding(ui.dp(16), 0, 0, 0);
        t.addView(ui.title(getString(R.string.h_advanced), 17));
        t.addView(ui.caption(getString(R.string.advanced_d)));
        head.addView(t, Ui.weight(1));
        advChevron = ui.icon(R.drawable.i_expand, ui.onVar, 28);
        head.addView(advChevron);
        card.addView(head);
        advBody = ui.column();
        advBody.setPadding(0, ui.dp(12), 0, 0);
        advBody.setVisibility(View.GONE);
        head.setOnClickListener(v -> {
            boolean open = advBody.getVisibility() != View.VISIBLE;
            Ui.show(advBody, open);
            advChevron.setImageResource(open ? R.drawable.i_collapse : R.drawable.i_expand);
            if (open) refresh();
        });
        log = ui.text("", 12, ui.onVar);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextIsSelectable(true);
        log.setBackground(ui.round(ui.surfaceAlt, 12, 0, 0));
        log.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        advBody.addView(log, Ui.matchWrap(0, 0));
        String ver = "?";
        try { PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0); ver = pi.versionName; } catch (PackageManager.NameNotFoundException ignored) { }
        advBody.addView(ui.text(getString(R.string.version, ver), 12, ui.onVar), Ui.matchWrap(ui.dp(14), 0));
        card.addView(advBody);
        advCard = card;
        col.addView(card, Ui.matchWrap(ui.dp(14), ui.dp(8)));
    }

    // ------------------------------------------------------------------ lifecycle and actions

    @Override protected void onResume() {
        super.onResume();
        if (prefs.on()) LinkService.start(this, LinkService.ACTION_SETTINGS);     // a grant given meanwhile is seen
        h.post(tick);
    }

    @Override protected void onPause() {
        h.removeCallbacks(tick);
        super.onPause();
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request == VPN_REQUEST) {
            AppLog.write(result == RESULT_OK ? "the VPN was allowed" : "the VPN was not allowed");
            changed();
        }
    }

    private void setKind(String kind) {
        if (kind.equals(prefs.kind())) return;
        prefs.setKind(kind);
        changed();
    }

    /** The one button of a problem (Words). */
    private void act(String action) {
        switch (action) {
            case Words.B_TRY: LinkService.start(this, LinkService.ACTION_AGAIN); break;
            case Words.B_VPN: askVpn(); break;
            case Words.B_WIFI: wifiSettings(); break;
            case Words.B_AP: allowLocation(); break;
            default: break;
        }
    }

    /** What Android asks of an app before it may open a hotspot: the location permission, also in the background, and location on. */
    private void allowLocation() {
        if (!CarHotspot.locationAllowed(this)) {
            java.util.List<String> ask = new java.util.ArrayList<>();
            ask.add(android.Manifest.permission.ACCESS_FINE_LOCATION);
            ask.add(android.Manifest.permission.ACCESS_COARSE_LOCATION);
            if (android.os.Build.VERSION.SDK_INT >= 29) ask.add(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION);
            requestPermissions(ask.toArray(new String[0]), LOCATION_REQUEST);
        } else if (!CarHotspot.locationOn(this)) {
            try { startActivity(new Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)); }
            catch (RuntimeException e) { AppLog.write("Android's location settings could not be opened (" + e.getClass().getSimpleName() + ")"); }
        }
        changed();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (request == LOCATION_REQUEST && CarHotspot.locationAllowed(this) && !CarHotspot.locationOn(this)) allowLocation(); else changed();
    }

    private void wifiSettings() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
        } catch (RuntimeException e) {
            AppLog.write("Android's Wi-Fi settings could not be opened (" + e.getClass().getSimpleName() + ")");
        }
    }

    private void allowWriteSettings() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:" + getPackageName())));
        } catch (RuntimeException e) {
            AppLog.write("Android's \"Modify system settings\" screen could not be opened (" + e.getClass().getSimpleName() + "): use the ADB command");
        }
    }

    private void askVpn() {
        Intent i = VpnService.prepare(this);
        if (i == null) { changed(); return; }
        try { startActivityForResult(i, VPN_REQUEST); } catch (RuntimeException e) { AppLog.write("Android's VPN dialog could not be opened: " + e); }
    }

    private Boolean digitsShown;

    private void digitsLook(boolean digits) {
        if (digitsShown != null && digitsShown == digits) return;
        digitsShown = digits;
        code.setTypeface(digits ? Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) : Typeface.DEFAULT);
        code.setTextSize(digits ? 30 * ui.scale : 18 * ui.scale);
        code.setLetterSpacing(digits ? 0.25f : 0f);
    }

    /** Pairs with the phone: the six digits it shows, used once (LinkService.pair, Pake). */
    private void pairNow() {
        String d = code.getText().toString().trim();
        if (!Pake.isDigits(d)) { code.setError(getString(R.string.code_bad)); return; }
        code.setError(null);
        code.setText("");
        InputMethodManager im = getSystemService(InputMethodManager.class);
        if (im != null) im.hideSoftInputFromWindow(code.getWindowToken(), 0);
        code.clearFocus();
        if (!prefs.on()) { prefs.setOn(true); changed(); }
        LinkService.pair(this, d);
        refresh();
    }

    private void forget(PhoneBook.Entry e, String name) {
        new android.app.AlertDialog.Builder(this).setTitle(getString(R.string.forget_q, name)).setMessage(R.string.forget_d)
                .setPositiveButton(R.string.forget_yes, (dlg, w) -> { prefs.forgetPhone(e.key); AppLog.write("a phone's pairing was forgotten (on the screen)"); changed(); })
                .setNegativeButton(R.string.cancel, null).show();
    }

    /** The paired phones, each with its name (once known), since when, and "Forget". Built again only when something in it changed. */
    private void phones(List<PhoneBook.Entry> all) {
        String inUse = LinkService.inUse();
        StringBuilder now = new StringBuilder();
        for (PhoneBook.Entry e : all) now.append(e.key).append(e.name).append(e.key.equals(inUse)).append('|');
        if (now.toString().equals(phonesShown)) return;
        phonesShown = now.toString();
        phoneList.removeAllViews();
        for (int i = 0; i < all.size(); i++) {
            final PhoneBook.Entry e = all.get(i);
            final String name = phoneName(all, i);
            LinearLayout row = ui.row();
            row.setBackground(ui.round(ui.surfaceAlt, 14, 0, 0));
            row.setPadding(ui.dp(16), ui.dp(8), ui.dp(8), ui.dp(8));
            LinearLayout texts = ui.column();
            texts.addView(ui.title(name, 16));
            String day = e.pairedAt > 0 ? getString(R.string.phone_since, android.text.format.DateFormat.getMediumDateFormat(this).format(e.pairedAt)) : getString(R.string.phone_paired);
            TextView d = ui.caption(e.key.equals(inUse) ? getString(R.string.phone_in_use) : day);
            if (e.key.equals(inUse)) d.setTextColor(ui.good);
            texts.addView(d);
            row.addView(texts, Ui.weight(1));
            row.addView(ui.outlined(getString(R.string.forget), v -> forget(e, name)));
            phoneList.addView(row, Ui.matchWrap(0, ui.dp(8)));
        }
    }

    private String phoneName(List<PhoneBook.Entry> all, int i) {
        String n = all.get(i).name;
        return !n.isEmpty() ? n : all.size() == 1 ? getString(R.string.phone_one) : getString(R.string.phone_nr, i + 1);
    }

    private void changed() {
        if (prefs.on() || LinkService.isRunning()) LinkService.start(this, LinkService.ACTION_SETTINGS);
        refresh();
    }

    // ------------------------------------------------------------------ status (every second while in front)

    private void refresh() {
        boolean typing = code.isShown();
        if (codeWasShown && !typing) {      // step 1 folded (paired, or tapped shut): no keyboard left over the screen
            InputMethodManager im = getSystemService(InputMethodManager.class);
            if (im != null) im.hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
            code.clearFocus();
        }
        codeWasShown = typing;
        JSONObject s;
        try { s = new JSONObject(LinkService.statusJson(this)); } catch (Exception e) { s = new JSONObject(); }
        refreshing = true;
        boolean on = prefs.on();
        swOn.setChecked(on);
        refreshing = false;
        // off: only the header, "Off" and the switch (on a wide screen the page narrows to the one column)
        Ui.show(setup, on);
        Ui.show(advCard, on);
        int w = on ? pageWide : pageOff;
        if (page.getLayoutParams().width != w) { page.getLayoutParams().width = w; page.requestLayout(); }
        boolean vpn = LinkRules.VPN.equals(prefs.kind());
        boolean wireless = prefs.wireless(), wired = prefs.wired();
        String choice = prefs.choice();

        // step 1
        List<PhoneBook.Entry> paired = prefs.phones();
        boolean haveCode = !paired.isEmpty();
        boolean codeOk = haveCode;
        StringBuilder names = new StringBuilder();
        for (int i = 0; i < paired.size(); i++) names.append(i == 0 ? "" : ", ").append(phoneName(paired, i));
        String pairedText = paired.size() == 1 && paired.get(0).name.isEmpty() ? getString(R.string.code_saved) : getString(R.string.code_saved_names, names);
        phones(paired);
        Ui.show(pairMore, haveCode);
        stepCode.state(codeOk, !codeOk, haveCode ? pairedText : prefs.repair() ? getString(R.string.code_repair) : getString(R.string.code_none));
        Ui.show(repairNote, !haveCode && prefs.repair());
        String ps = LinkService.pairState();
        int pr = LinkService.P_LOOKING.equals(ps) ? R.string.pair_looking : LinkService.P_PAIRING.equals(ps) ? R.string.pair_pairing
                : LinkService.P_PAIRED.equals(ps) ? R.string.pair_done : LinkService.P_WRONG.equals(ps) ? R.string.pair_wrong
                : LinkService.P_NONE.equals(ps) ? R.string.pair_none : LinkService.P_OLDER.equals(ps) ? R.string.pair_older
                : LinkService.P_NO_LINK.equals(ps) ? R.string.pair_no_link : 0;
        Ui.set(pairStatus, pr == 0 ? "" : getString(pr));
        Ui.show(pairStatus, pr != 0);
        pairStatus.setTextColor(LinkService.P_PAIRED.equals(ps) ? ui.good : LinkService.P_LOOKING.equals(ps) || LinkService.P_PAIRING.equals(ps) ? ui.on : ui.warn);

        // step 2
        boolean vpnOk = LinkService.vpnAllowed(this), grantOk = LinkService.mayWriteSettings(this);
        cVpn.setChecked(vpn);
        cSystem.setChecked(!vpn);
        Ui.show(vpnBox, vpn);
        Ui.show(systemBox, !vpn);
        Ui.set(vpnNote, getString(vpnOk ? R.string.vpn_allowed : R.string.vpn_needs_consent));
        Ui.show(allowVpn, !vpnOk);
        Ui.set((TextView) systemBox.findViewWithTag("note"), getString(grantOk ? R.string.grant_given : R.string.grant_missing));
        Ui.set(command, "adb shell pm grant --user " + (Process.myUid() / 100000) + " " + getPackageName() + " android.permission.WRITE_SECURE_SETTINGS");
        Ui.show(command, !grantOk);
        boolean modeOk = vpn ? vpnOk : grantOk;
        stepMode.state(modeOk, codeOk && !modeOk, getString(vpn ? (vpnOk ? R.string.sum_vpn_ok : R.string.sum_vpn_todo) : (grantOk ? R.string.sum_system_ok : R.string.sum_system_todo)));

        // step 3
        lWireless.setChecked(wireless);
        lWired.setChecked(wired);
        Ui.show(wiredBox, wired);
        lAuto.setChecked(Words.AUTO.equals(choice));
        lOwn.setChecked(Words.OWN.equals(choice));
        lPhone.setChecked(Words.HOTSPOT.equals(choice));
        boolean carWay = Words.CARS.equals(choice);
        lCar.setChecked(carWay);
        Ui.show(carBox, carWay);
        boolean mayOpen = CarHotspot.locationAllowed(this) && CarHotspot.locationOn(this), mayTether = Tether.allowed(this);
        Ui.set(hotspotNote, getString(mayOpen || mayTether ? R.string.hotspot_allowed : R.string.hotspot_not_allowed));
        Ui.show(hotspotAllow, !mayOpen);
        Ui.show(ordinaryAllow, !mayTether);
        Ui.set(hotspotCommand, "adb shell appops set --user " + (Process.myUid() / 100000) + " " + getPackageName() + " WRITE_SETTINGS allow");
        Ui.show(hotspotCommand, false);
        boolean linkOk = (wireless || wired) && (!wired || !carWay || mayOpen || mayTether);
        String wayText = Words.choiceTitle(choice).toLowerCase(java.util.Locale.getDefault());
        stepLink.state(linkOk, codeOk && modeOk && !linkOk, !wireless && !wired ? getString(R.string.sum_link_none)
                : !wired ? getString(R.string.sum_link_wireless) : getString(wireless ? R.string.sum_link_both : R.string.sum_link_wired, wayText));

        // the status card
        String st = on ? s.optString("state", LinkRules.NO_HOTSPOT) : LinkRules.OFF;
        boolean setupDone = codeOk && modeOk && linkOk;
        int tone, icon;
        String title = stateText(st);
        StringBuilder d = new StringBuilder();
        String say = on ? s.optString("say", "") : "";
        heroAction = null;
        if (!say.isEmpty()) {
            Words.W say1 = Words.of(say);
            tone = say1.kind == Words.GOOD ? 3 : say1.kind == Words.PROBLEM ? 1 : 2;
            icon = say1.kind == Words.GOOD ? R.drawable.i_share : say1.kind == Words.PROBLEM ? R.drawable.i_info : R.drawable.i_link;
            title = say1.title;
            d.append(say1.lines());
            if (say1.here(false)) { heroAction = say1.action; Ui.set(heroButton, say1.button); }
        }
        else if (!on) { tone = 0; icon = R.drawable.i_power; d.append(getString(R.string.state_off_s)); }
        else if (LinkRules.CONNECTED.equals(st)) { tone = 3; icon = R.drawable.i_share; }
        else if (LinkRules.SHARED.equals(st)) { tone = 3; icon = R.drawable.i_hotspot; d.append(getString(R.string.shared_s)); }
        else if (!setupDone || LinkRules.NO_CODE.equals(st) || LinkRules.NEEDS_GRANT.equals(st) || LinkRules.NEEDS_CONSENT.equals(st)) {
            tone = 1; icon = R.drawable.i_info;
            String next = (!codeOk ? stepCode : !modeOk ? stepMode : stepLink).title.getText().toString();
            d.append(getString(R.string.hero_setup_s, title, next.toLowerCase(java.util.Locale.getDefault())));
            title = getString(R.string.hero_setup);
        }
        else if (LinkRules.NO_HOTSPOT.equals(st)) { tone = 2; icon = R.drawable.i_wait; }
        else { tone = 2; icon = R.drawable.i_link; }
        String phone = s.optString("phone", "");
        if (on && say.isEmpty() && tone >= 2 && !LinkRules.SHARED.equals(st)) {
            String kind = s.optString("linkKind", "");
            d.append("phone-hotspot".equals(kind) ? getString(R.string.link_wifi) : "own-hotspot".equals(kind) ? getString(R.string.hotspot_up)
                    : getString(R.string.hotspot_down));
            if (!phone.isEmpty()) {
                d.append("\n").append(getString(R.string.phone_at, s.optString("phoneName", "").isEmpty() ? phone : s.optString("phoneName", "")));
                if (s.has("phoneInternet") && !s.isNull("phoneInternet")) d.append(s.optBoolean("phoneInternet") ? getString(R.string.phone_internet) : getString(R.string.phone_no_internet));
            }
            String err = s.optString("lastError", "");
            if (!err.isEmpty() && !LinkRules.CONNECTED.equals(st)) d.append("\n").append(getString(R.string.last_problem, err));
        }
        int fill = tone == 0 ? ui.idle : tone == 1 ? ui.warn : tone == 2 ? ui.primary : ui.good;
        int soft = tone == 0 ? ui.idleSoft : tone == 1 ? ui.warnSoft : tone == 2 ? ui.primarySoft : ui.goodSoft;
        if (!Integer.valueOf(soft).equals(hero.getTag())) { hero.setBackground(ui.round(soft, 28, 0, 0)); hero.setTag(soft); }
        Ui.recolor(heroIcon, icon, fill, ui.onPrimary);
        Ui.set(heroTitle, title);
        Ui.set(heroText, d.toString());
        JSONObject v = s.optJSONObject("vpn");
        boolean numbers = on && vpn && v != null && v.optBoolean("up");
        Ui.show(stats, numbers);
        if (numbers) {
            Ui.set(statOpen, String.valueOf(v.optInt("connections")));
            Ui.set(statDown, kb(v.optLong("bytesDown")));
            Ui.set(statUp, kb(v.optLong("bytesUp")));
        }
        Ui.show(heroButton, heroAction != null);
        Ui.show(lookAgain, on && say.isEmpty() && setupDone && !LinkRules.CONNECTED.equals(st) && !LinkRules.SHARED.equals(st));

        if (advBody.getVisibility() == View.VISIBLE) {
            List<String> lines = AppLog.recent();
            StringBuilder l = new StringBuilder();
            for (int i = lines.size() - 1; i >= 0 && i >= lines.size() - 25; i--) l.append(lines.get(i)).append('\n');
            Ui.set(log, l.toString());
        }
    }

    static String kb(long b) {
        if (b < 1024 * 1024) return (b / 1024) + " KB";
        return String.format(java.util.Locale.ROOT, "%.1f MB", b / (1024.0 * 1024));
    }

    private String stateText(String st) {
        switch (st) {
            case LinkRules.OFF: return getString(R.string.state_off);
            case LinkRules.NO_CODE: return getString(R.string.state_no_code);
            case LinkRules.NEEDS_GRANT: return getString(R.string.state_needs_grant);
            case LinkRules.NEEDS_CONSENT: return getString(R.string.state_needs_consent);
            case LinkRules.NO_HOTSPOT: return getString(R.string.state_waiting);
            case LinkRules.LOOKING: return getString(R.string.state_looking);
            case LinkRules.FOUND: case LinkRules.LOGGED_IN: return getString(R.string.state_logging_in);
            case LinkRules.CONNECTED: return getString(R.string.state_connected);
            case LinkRules.SHARED: return getString(R.string.state_shared);
            default: return st;
        }
    }
}
