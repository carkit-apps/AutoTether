package dev.autotether.phone;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The screen's look, built from framework views only (no AndroidX, no layouts): the palette from res/values(-night)/
 * colors.xml, rounded cards, pill buttons, radio cards, step headers, check lines. Views are made once; the screen's
 * one-second refresh only changes texts and visibility, and only when they differ (set, show).
 */
final class Ui {
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    final Context c;
    private final float density;
    /** Text and touch-target scale: 1 on a phone, more on a head unit (read at arm's length, touched while parked). */
    final float scale;
    final int bg, surface, surfaceAlt, outline, on, onVar, primary, onPrimary, primarySoft,
            good, goodSoft, warn, warnSoft, bad, badSoft, idle, idleSoft;

    Ui(Context c) { this(c, 1f); }

    Ui(Context c, float scale) {
        this.c = c;
        this.scale = scale;
        density = c.getResources().getDisplayMetrics().density;
        bg = c.getColor(R.color.bg); surface = c.getColor(R.color.surface); surfaceAlt = c.getColor(R.color.surface_alt);
        outline = c.getColor(R.color.outline); on = c.getColor(R.color.on_surface); onVar = c.getColor(R.color.on_surface_var);
        primary = c.getColor(R.color.primary); onPrimary = c.getColor(R.color.on_primary); primarySoft = c.getColor(R.color.primary_soft);
        good = c.getColor(R.color.good); goodSoft = c.getColor(R.color.good_soft);
        warn = c.getColor(R.color.warn); warnSoft = c.getColor(R.color.warn_soft);
        bad = c.getColor(R.color.bad); badSoft = c.getColor(R.color.bad_soft);
        idle = c.getColor(R.color.idle); idleSoft = c.getColor(R.color.idle_soft);
    }

    int dp(float v) { return Math.round(v * density); }

    // ------------------------------------------------------------------ drawables

    GradientDrawable round(int fill, float radiusDp, int stroke, float strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(Math.max(1, dp(strokeDp)), stroke);
        return g;
    }

    GradientDrawable oval(int fill) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        return g;
    }

    /** The content with a ripple on top, clipped to the same rounded shape. */
    Drawable pressable(Drawable content, float radiusDp, int rippleColor) {
        return new RippleDrawable(ColorStateList.valueOf(rippleColor), content, round(Color.WHITE, radiusDp, 0, 0));
    }

    static int alpha(int color, float a) { return (color & 0x00ffffff) | (Math.round(a * 255) << 24); }

    // ------------------------------------------------------------------ layouts

    LinearLayout column() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout row() {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    /** A wrapping row for buttons (they go to the next line when they do not fit). */
    ViewGroup buttons() {
        Flow f = new Flow(c, dp(8));
        f.setPadding(0, dp(12), 0, 0);
        return f;
    }

    /** A card: the surface colour, 24 dp corners, a hairline outline. */
    LinearLayout card() {
        LinearLayout l = column();
        l.setBackground(round(surface, 24, outline, 1));
        l.setPadding(dp(20), dp(18), dp(20), dp(18));
        return l;
    }

    static LinearLayout.LayoutParams matchWrap(int top, int bottom) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        p.bottomMargin = bottom;
        return p;
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    // ------------------------------------------------------------------ text

    TextView text(CharSequence s, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp * scale);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.12f);
        return t;
    }

    TextView title(CharSequence s, float sp) {
        TextView t = text(s, sp, on);
        t.setTypeface(MEDIUM);
        return t;
    }

    TextView body(CharSequence s) { return text(s, 15, on); }

    TextView caption(CharSequence s) { return text(s, 13.5f, onVar); }

    /** A small label such as "Recommended". */
    TextView badge(CharSequence s, int fg, int fill) {
        TextView t = text(s, 11.5f, fg);
        t.setTypeface(MEDIUM);
        t.setLetterSpacing(0.03f);
        t.setBackground(round(fill, 8, 0, 0));
        t.setPadding(dp(8), dp(2), dp(8), dp(3));
        return t;
    }

    /** A section title above the cards. */
    TextView section(CharSequence s) {
        TextView t = text(s, 13, onVar);
        t.setTypeface(MEDIUM);
        t.setLetterSpacing(0.06f);
        t.setAllCaps(true);
        t.setPadding(dp(8), dp(18), dp(8), dp(8));
        return t;
    }

    // ------------------------------------------------------------------ icons

    ImageView icon(int res, int tint, int sizeDp) {
        ImageView v = new ImageView(c);
        v.setImageResource(res);
        v.setImageTintList(ColorStateList.valueOf(tint));
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return v;
    }

    /** An icon in a filled circle. */
    FrameLayout iconCircle(int res, int fill, int tint, int sizeDp, int iconDp) {
        FrameLayout f = new FrameLayout(c);
        f.setBackground(oval(fill));
        ImageView i = icon(res, tint, iconDp);
        f.addView(i, new FrameLayout.LayoutParams(dp(iconDp), dp(iconDp), Gravity.CENTER));
        f.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        return f;
    }

    static void recolor(FrameLayout circle, int res, int fill, int tint) {
        ((GradientDrawable) circle.getBackground()).setColor(fill);
        ImageView i = (ImageView) circle.getChildAt(0);
        if (!Integer.valueOf(res).equals(i.getTag())) { i.setImageResource(res); i.setTag(res); }
        i.setImageTintList(ColorStateList.valueOf(tint));
    }

    // ------------------------------------------------------------------ buttons

    /** The one main action of a place: filled, the accent colour. */
    Button filled(CharSequence s, View.OnClickListener l) { return button(s, l, primary, onPrimary, 0); }

    /** A secondary action: a soft fill of the accent. */
    Button tonal(CharSequence s, View.OnClickListener l) { return button(s, l, primarySoft, primary, 0); }

    /** A quiet action: outlined. */
    Button outlined(CharSequence s, View.OnClickListener l) { return button(s, l, surface, primary, 1); }

    private Button button(CharSequence s, View.OnClickListener l, int fill, int fg, float stroke) {
        Button b = new Button(c);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f * scale);
        b.setTypeface(MEDIUM);
        b.setTextColor(fg);
        b.setStateListAnimator(null);
        b.setMinHeight(dp(44 * scale));
        b.setMinimumHeight(dp(44 * scale));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setPadding(dp(20 * scale), 0, dp(20 * scale), 0);
        b.setBackground(pressable(round(fill, 22, outline, stroke), 22, alpha(fg, 0.18f)));
        b.setOnClickListener(l);
        return b;
    }

    // ------------------------------------------------------------------ helpers for the refresh

    /** Sets the text only when it changed (no relayout every second). */
    static void set(TextView t, CharSequence s) {
        if (!TextUtils.equals(t.getText(), s)) t.setText(s);
    }

    static void show(View v, boolean visible) {
        int want = visible ? View.VISIBLE : View.GONE;
        if (v.getVisibility() != want) v.setVisibility(want);
    }

    // ------------------------------------------------------------------ composite views

    /** One line of a checklist: a check (done), a warning (missing) or a dot (optional, missing), and its text. */
    final class Check {
        final LinearLayout view;
        final ImageView mark;
        final TextView label;

        Check() {
            view = row();
            view.setGravity(Gravity.TOP);
            view.setPadding(0, dp(5), 0, dp(5));
            mark = icon(R.drawable.i_check, good, 18);
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(18), dp(18));
            p.topMargin = dp(1);
            p.setMarginEnd(dp(12));
            view.addView(mark, p);
            label = text("", 14.5f, on);
            view.addView(label, weight(1));
        }

        /** state: 1 done, 0 missing (needed), -1 missing (optional). */
        void set(int state, CharSequence s) {
            int res = state > 0 ? R.drawable.i_check : state == 0 ? R.drawable.i_warning : R.drawable.i_dot;
            int tint = state > 0 ? good : state == 0 ? warn : idle;
            if (!Integer.valueOf(res).equals(mark.getTag())) { mark.setImageResource(res); mark.setTag(res); }
            mark.setImageTintList(ColorStateList.valueOf(tint));
            Ui.set(label, s);
        }
    }

    /**
     * A card that can be chosen: a mark, a title (with an optional badge) and one line under it. One of a group (a radio
     * mark), or, after box(), ticked on its own, any number of a group (a check box).
     */
    final class Choice {
        final LinearLayout view;
        final ImageView mark;
        final TextView title, desc;
        private Boolean checked;
        private boolean box;

        /** A check box instead of a radio mark: ticked and unticked on its own. */
        Choice box() {
            box = true;
            checked = null;
            setChecked(false);
            return this;
        }

        Choice(int iconRes, CharSequence t, CharSequence d, CharSequence badge, View.OnClickListener l) {
            view = row();
            view.setGravity(Gravity.TOP);
            view.setPadding(dp(14), dp(14), dp(16), dp(14));
            view.setClickable(true);
            view.setFocusable(true);
            view.setOnClickListener(l);
            view.setAccessibilityDelegate(new View.AccessibilityDelegate() {      // read out as a radio button or a check box
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(box ? "android.widget.CheckBox" : "android.widget.RadioButton");
                    info.setCheckable(true);
                    info.setChecked(checked != null && checked);
                }
            });
            mark = icon(R.drawable.i_radio_off, onVar, 22);
            LinearLayout.LayoutParams mp = new LinearLayout.LayoutParams(dp(22), dp(22));
            mp.setMarginEnd(dp(12));
            view.addView(mark, mp);
            LinearLayout texts = column();
            LinearLayout head = row();
            head.setGravity(Gravity.CENTER_VERTICAL);
            if (iconRes != 0) {
                ImageView i = icon(iconRes, onVar, 18);
                LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(18), dp(18));
                ip.setMarginEnd(dp(8));
                head.addView(i, ip);
            }
            title = title(t, 15.5f);
            head.addView(title, weight(1));
            if (badge != null) {
                TextView b = badge(badge, good, goodSoft);
                b.setSingleLine(true);
                LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                bp.setMarginStart(dp(8));
                head.addView(b, bp);
            }
            texts.addView(head);
            desc = caption(d);
            desc.setPadding(0, dp(3), 0, 0);
            texts.addView(desc);
            view.addView(texts, weight(1));
            setChecked(false);
        }

        void setChecked(boolean on) {
            if (checked != null && checked == on) return;
            checked = on;
            mark.setImageResource(box ? (on ? R.drawable.i_box_on : R.drawable.i_box_off) : on ? R.drawable.i_radio_on : R.drawable.i_radio_off);
            mark.setImageTintList(ColorStateList.valueOf(on ? primary : onVar));
            view.setBackground(pressable(round(on ? primarySoft : surface, 18, on ? primary : outline, on ? 1.5f : 1), 18, alpha(primary, 0.15f)));
            view.setSelected(on);
        }
    }

    /**
     * A numbered setup step: a badge with its number (green once done, the accent while it is the one to do), a title,
     * a one-line state (with a check once done); the body under it folds away (tap the header) and opens by itself while
     * the step is the one to do.
     */
    final class Step {
        final LinearLayout view, body;
        final FrameLayout badge;
        final TextView number, title, summary;
        final ImageView chevron, tick;
        private final int n;
        private Boolean userOpen;
        private boolean open, done, current, fixed;

        Step(int n, CharSequence t) {
            this.n = n;
            view = card();
            LinearLayout head = row();
            head.setClickable(true);
            head.setOnClickListener(v -> { userOpen = !open; apply(); });
            badge = new FrameLayout(c);
            badge.setBackground(oval(primary));
            number = text(String.valueOf(n), 14, onPrimary);
            number.setTypeface(MEDIUM);
            number.setGravity(Gravity.CENTER);
            badge.addView(number, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            int b = Math.round(30 * Math.max(1f, scale * 0.9f));
            LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(b), dp(b));
            bp.setMarginEnd(dp(14));
            head.addView(badge, bp);
            LinearLayout texts = column();
            title = title(t, 17);
            LinearLayout sumRow = row();
            tick = icon(R.drawable.i_check, good, 16);
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(dp(16 * scale), dp(16 * scale));
            tp.setMarginEnd(dp(4));
            sumRow.addView(tick, tp);
            summary = caption("");
            sumRow.addView(summary, weight(1));
            texts.addView(title);
            texts.addView(sumRow);
            head.addView(texts, weight(1));
            chevron = icon(R.drawable.i_expand, onVar, 24);
            head.addView(chevron);
            view.addView(head);
            body = column();
            body.setPadding(0, dp(10), 0, 0);
            view.addView(body);
        }

        void state(boolean done, boolean current, CharSequence sum) {
            if (this.done != done || this.current != current) userOpen = null;      // a new state: open as the state says
            this.done = done;
            this.current = current;
            Ui.set(summary, sum);
            int fill = done ? good : current ? primary : idleSoft;
            ((GradientDrawable) badge.getBackground()).setColor(fill);
            number.setTextColor(current || done ? onPrimary : onVar);
            show(tick, done);
            apply();
        }

        /** Always open, no folding: for a step whose choice is also the everyday setting. */
        void fixedOpen() {
            fixed = true;
            show(chevron, false);
            ((View) chevron.getParent()).setClickable(false);
            apply();
        }

        private void apply() {
            boolean o = fixed || (userOpen != null ? userOpen : !done);
            open = o;
            show(body, o);
            chevron.setImageResource(o ? R.drawable.i_collapse : R.drawable.i_expand);
        }
    }

    /**
     * A small fold inside a card: a header line (title, one line under it, a chevron) that opens and closes what is
     * under it. Closed at first; open(true) opens it from the code (a choice inside it is the chosen one).
     */
    final class Fold {
        final LinearLayout view, body;
        final TextView title, caption;
        private final ImageView chevron;
        private boolean open;

        Fold(CharSequence t, CharSequence d) {
            view = column();
            LinearLayout head = row();
            head.setClickable(true);
            head.setFocusable(true);
            head.setPadding(dp(8), dp(10), dp(8), dp(10));
            head.setBackground(pressable(round(0x00000000, 14, 0, 0), 14, alpha(primary, 0.15f)));
            head.setOnClickListener(v -> open(!open));
            LinearLayout texts = column();
            title = title(t, 15);
            caption = caption(d);
            texts.addView(title);
            texts.addView(caption);
            head.addView(texts, weight(1));
            chevron = icon(R.drawable.i_expand, onVar, 22);
            head.addView(chevron);
            view.addView(head, matchWrap(0, 0));
            body = column();
            body.setPadding(0, dp(6), 0, 0);
            view.addView(body, matchWrap(0, 0));
            show(body, false);
        }

        boolean isOpen() { return open; }

        void open(boolean o) {
            open = o;
            show(body, o);
            chevron.setImageResource(o ? R.drawable.i_collapse : R.drawable.i_expand);
        }
    }

    /** Lays its children out left to right, starting a new line when one does not fit (for button rows). */
    static final class Flow extends ViewGroup {
        private final int gap;

        Flow(Context c, int gap) { super(c); this.gap = gap; }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            int max = MeasureSpec.getSize(wSpec) - getPaddingLeft() - getPaddingRight();
            int x = 0, y = 0, line = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == GONE) continue;
                ch.measure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                if (x > 0 && x + ch.getMeasuredWidth() > max) { x = 0; y += line + gap; line = 0; }
                x += ch.getMeasuredWidth() + gap;
                line = Math.max(line, ch.getMeasuredHeight());
            }
            int h = line == 0 && y == 0 ? 0 : y + line;
            setMeasuredDimension(MeasureSpec.getSize(wSpec), h == 0 ? 0 : h + getPaddingTop() + getPaddingBottom());
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int max = r - l - getPaddingLeft() - getPaddingRight();
            int x = 0, y = 0, line = 0;
            boolean rtl = getLayoutDirection() == LAYOUT_DIRECTION_RTL;
            for (int i = 0; i < getChildCount(); i++) {
                View ch = getChildAt(i);
                if (ch.getVisibility() == GONE) continue;
                int w = ch.getMeasuredWidth(), h = ch.getMeasuredHeight();
                if (x > 0 && x + w > max) { x = 0; y += line + gap; line = 0; }
                int left = rtl ? getPaddingLeft() + max - x - w : getPaddingLeft() + x;
                ch.layout(left, getPaddingTop() + y, left + w, getPaddingTop() + y + h);
                x += w + gap;
                line = Math.max(line, h);
            }
        }
    }
}
