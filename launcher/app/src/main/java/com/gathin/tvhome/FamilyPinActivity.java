package com.gathin.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.util.Log;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * family: the PIN pad. Works with the D-pad (a 3 x 4 grid of buttons) and with number keys, so the TCL remote
 * and the phone remote apps can both enter it.
 *
 * Modes: open an app after the PIN (from a tile), cover an app the gatekeeper caught (Back goes Home), open the
 * parent area, or set a new PIN (entered twice).
 *
 * family: while it is on screen, the PIN pad registers itself with the companion page, so a parent in the room can
 * Allow it from a phone without typing the PIN in front of the children. "Ask a parent" marks it as asked, which
 * also pings the parent on Discord. An Allow opens it as the PIN would, for this visit. The PIN keeps working.
 */
public class FamilyPinActivity extends Activity {
    static final String EXTRA_MODE = "family_mode", EXTRA_PKG = "family_pkg", EXTRA_TARGET = "family_target",
            EXTRA_KEY = "family_key";
    static final int MODE_LAUNCH = 0, MODE_COVER = 1, MODE_PARENT = 2, MODE_SET = 3;

    private FamilyStore store;
    private int mode;
    private String pkg;
    /** "tvinput.<tile>" when this covers an input over its own daily limit; null otherwise. */
    private String key;
    /** The package a resumed cover or launch PIN screen stands for, so the guard doesn't stack another on it. */
    private static volatile String showingFor;

    static boolean showingFor(String p) {
        return p != null && p.equals(showingFor);
    }

    @Override
    protected void onResume() {
        super.onResume();
        showingFor = (mode == MODE_COVER || mode == MODE_LAUNCH) ? pkg : null;
    }

    @Override
    protected void onPause() {
        super.onPause();
        showingFor = null;
    }
    private Intent target;
    private final StringBuilder entry = new StringBuilder();
    /** MODE_SET: the first entry, waiting for the confirmation. */
    private String firstEntry;
    private TextView title, subtitle, reasonLine, dots, message;
    private ImageView icon;
    private GridLayout pad;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static final long ASK_POLL_MS = 2000;
    private final ExecutorService asker = Executors.newSingleThreadExecutor();
    private Button askButton;
    /** The request for this PIN screen while it is registered with the page, or null. */
    private String askId;
    /** The child pressed Ask a parent for askId. */
    private boolean asked;
    /** Why, as the child picked it; null until they ask. */
    private String reason;
    /** What a child can say when asking: short, and none of them a promise the page has to check. */
    static final String[] REASONS = {"My homework is done", "My chores are done", "To watch with a grown-up", "Just asking"};
    private final Runnable pollTask = this::pollAsk;
    /** While this screen is up, the TV asks the server every few seconds, so free time or an unlock started on the
     *  phone a moment ago opens the app without waiting for the gatekeeper's 15-second sync. */
    private static final long RULES_POLL_MS = 3000;
    private final Runnable rulesPoll = new Runnable() {
        @Override
        public void run() {
            FamilyCompanion.sync(FamilyPinActivity.this);
            handler.postDelayed(this, RULES_POLL_MS);
        }
    };
    private final FamilyCompanion.Listener companion = () -> runOnUiThread(this::recheckRules);

    static Intent forLaunch(Context ctx, String pkg, Intent target) {
        return new Intent(ctx, FamilyPinActivity.class).putExtra(EXTRA_MODE, MODE_LAUNCH)
                .putExtra(EXTRA_PKG, pkg).putExtra(EXTRA_TARGET, target)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static Intent forCover(Context ctx, String pkg) {
        return forCover(ctx, pkg, null);
    }

    /** A cover for the TV app over an input tile's input whose own limit is used up: key is "tvinput.<tile>", so
     *  the screen names the tile and says why. */
    static Intent forCover(Context ctx, String pkg, String key) {
        return new Intent(ctx, FamilyPinActivity.class).putExtra(EXTRA_MODE, MODE_COVER).putExtra(EXTRA_PKG, pkg)
                .putExtra(EXTRA_KEY, key)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
    }

    static Intent forParent(Context ctx) {
        return new Intent(ctx, FamilyPinActivity.class).putExtra(EXTRA_MODE, MODE_PARENT)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static Intent forSet(Context ctx) {
        return new Intent(ctx, FamilyPinActivity.class).putExtra(EXTRA_MODE, MODE_SET)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = new FamilyStore(this);
        readIntent(getIntent());
        if (!store.hasPin() && mode != MODE_SET) mode = MODE_SET;   // first run: make a PIN before anything opens
        setContentView(buildUi());
        refresh();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        readIntent(intent);
        // A reused screen: Android calls this after onStart, so drop the last visit's request and message and
        // register the new one here.
        endAsk(true);
        message.setText("");
        entry.setLength(0);
        firstEntry = null;
        allowedMinutes = 0;
        refresh();
        if (pad.getChildCount() > 4) pad.getChildAt(4).requestFocus();
        if (canAsk()) register(false);
    }

    @SuppressWarnings("deprecation")
    private void readIntent(Intent i) {
        mode = i.getIntExtra(EXTRA_MODE, MODE_LAUNCH);
        pkg = i.getStringExtra(EXTRA_PKG);
        key = i.getStringExtra(EXTRA_KEY);
        target = i.getParcelableExtra(EXTRA_TARGET);
    }

    // UI ------------------------------------------------------------------------------------------------------

    private View buildUi() {
        float d = getResources().getDisplayMetrics().density;
        // Two columns, so the app's picture and the reason fit beside the pad in the TV's 540 dp of height.
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER);
        root.setBackground(backdrop());
        LinearLayout left = new LinearLayout(this), right = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setGravity(Gravity.CENTER);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.CENTER);
        icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);

        title = text(30, true);
        subtitle = text(20, false);
        subtitle.setAlpha(0.75f);
        subtitle.setMaxWidth(Math.round(460 * d));
        title.setMaxWidth(Math.round(460 * d));
        reasonLine = text(20, true);
        reasonLine.setMaxWidth(Math.round(460 * d));
        dots = text(34, true);
        dots.setLetterSpacing(0.4f);
        message = text(18, false);
        message.setTextColor(0xFFFFB4A8);

        pad = new GridLayout(this);
        pad.setColumnCount(3);
        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "⌫", "0", "OK"};
        int size = Math.round(56 * d), gap = Math.round(6 * d);   // fits with Ask a parent in 540 dp
        for (String k : keys) {
            Button b = new Button(this);
            b.setText(k);
            b.setTextSize(24);
            // The focused key turns white, so its digit turns dark; white on white hid the 5 (owner, 2026-12-04).
            b.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}}, new int[]{0xFF101418, Color.WHITE}));
            b.setAllCaps(false);
            b.setBackground(keyBackground(d));
            b.setFocusable(true);
            b.setOnClickListener(v -> press(k));
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = size;
            lp.height = size;
            lp.setMargins(gap, gap, gap, gap);
            pad.addView(b, lp);
        }

        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(Math.round(192 * d), Math.round(108 * d));
        iconLp.bottomMargin = Math.round(16 * d);
        left.addView(icon, iconLp);
        left.addView(title, wrap());
        left.addView(subtitle, wrap());
        LinearLayout.LayoutParams reasonLp = wrap();
        reasonLp.topMargin = Math.round(10 * d);
        left.addView(reasonLine, reasonLp);
        right.addView(dots, wrap());
        right.addView(message, wrap());
        LinearLayout.LayoutParams padLp = wrap();
        padLp.topMargin = Math.round(4 * d);
        right.addView(pad, padLp);
        askButton = new Button(this);
        askButton.setText(R.string.family_pin_ask_parent);
        askButton.setTextSize(18);
        askButton.setTextColor(Color.WHITE);
        askButton.setAllCaps(false);
        askButton.setBackground(pillBackground(d));
        askButton.setPadding(Math.round(28 * d), 0, Math.round(28 * d), 0);
        askButton.setOnClickListener(v -> startAsk());
        LinearLayout.LayoutParams askLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                Math.round(48 * d));
        askLp.topMargin = Math.round(10 * d);
        right.addView(askButton, askLp);
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(Math.round(480 * d),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        leftLp.rightMargin = Math.round(48 * d);
        root.addView(left, leftLp);
        root.addView(right, wrap());
        pad.getChildAt(4).requestFocus();   // start on 5, the middle of the pad
        return root;
    }

    /** Home's wallpaper, dimmed, so the cover reads as part of the launcher; plain dark without one. */
    private android.graphics.drawable.Drawable backdrop() {
        return backdrop(this, 0xD9101418);
    }

    /** Home's wallpaper under a dark layer of this colour; the colour alone, nearly opaque, without one. */
    static android.graphics.drawable.Drawable backdrop(Context ctx, int dimColor) {
        android.graphics.drawable.ColorDrawable dim = new android.graphics.drawable.ColorDrawable(dimColor);
        try {
            java.io.File dir = Config.dir(ctx);
            java.io.File f = dir == null ? null : new java.io.File(dir, Config.WALLPAPER_NAME);
            if (f != null && f.isFile()) {
                android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
                o.inSampleSize = 4;   // blurred by the dim anyway; a quarter keeps it to a few hundred KB
                android.graphics.Bitmap b = android.graphics.BitmapFactory.decodeFile(f.getPath(), o);
                if (b != null) {
                    return new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                            new android.graphics.drawable.BitmapDrawable(ctx.getResources(), b), dim});
                }
            }
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w("FamilyPin", "no backdrop: " + e);
        }
        return new android.graphics.drawable.ColorDrawable(0xF2101418);
    }

    /** The app's banner (TV apps have one) or its icon; null for our own screens and inputs. */
    private android.graphics.drawable.Drawable picture() {
        if (pkg == null || getPackageName().equals(pkg) || key != null) return null;
        try {
            PackageManager pm = getPackageManager();
            android.graphics.drawable.Drawable b = pm.getApplicationBanner(pkg);
            return b != null ? b : pm.getApplicationIcon(pkg);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    private TextView text(int sp, boolean bold) {
        TextView t = new TextView(this);
        t.setTextColor(Color.WHITE);
        t.setTextSize(sp);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static StateListDrawable keyBackground(float d) {
        GradientDrawable normal = new GradientDrawable();
        normal.setShape(GradientDrawable.OVAL);
        normal.setColor(0x33FFFFFF);
        GradientDrawable focused = new GradientDrawable();
        focused.setShape(GradientDrawable.OVAL);
        focused.setColor(0xFFFFFFFF);
        focused.setStroke(Math.round(3 * d), 0xFF6EC1FF);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }

    private static StateListDrawable pillBackground(float d) {
        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(26 * d);
        normal.setColor(0x33FFFFFF);
        GradientDrawable focused = new GradientDrawable();
        focused.setCornerRadius(26 * d);
        focused.setColor(0xFF2C6BE0);
        focused.setStroke(Math.round(3 * d), 0xFF6EC1FF);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }

    private boolean canAsk() {
        return mode != MODE_SET && FamilyCompanion.paired(this);
    }

    private String askLabel() {
        return mode == MODE_PARENT ? "Parent settings" : String.valueOf(subtitle.getText());
    }

    // The PIN request on the companion page --------------------------------------------------------------------

    @Override
    protected void onStart() {
        super.onStart();
        if (askId == null && canAsk()) register(false);
        FamilyCompanion.addListener(companion);
        handler.removeCallbacks(rulesPoll);
        handler.post(rulesPoll);
    }

    /**
     * The rules changed while this screen was up (free time started on the phone, an app set to always open): if
     * the app no longer needs the PIN, open it, as the PIN would have. Not for the Parent area, setting a PIN, our
     * own settings, or the TV app, whose inputs have locks of their own.
     */
    private void recheckRules() {
        if (isFinishing() || (mode != MODE_LAUNCH && mode != MODE_COVER)) return;
        if (pkg == null || getPackageName().equals(pkg) || FamilyTileActivity.TV_APP.equals(pkg)) return;
        if (FamilyGate.needsPin(this, pkg)) return;
        endAsk(true);
        if (mode == MODE_COVER) reopen();
        if (mode == MODE_LAUNCH && target != null) {
            try {
                startActivity(target);
            } catch (RuntimeException e) {
                message.setText(getString(R.string.family_pin_cant_open, appLabel(pkg)));
                return;
            }
        }
        finish();
    }

    /** Registers this screen (or a new request after a No), asked or not, and polls while it is open. */
    private void register(boolean ask) {
        if (askId == null) askId = UUID.randomUUID().toString();
        String id = askId, label = askLabel(), target = mode == MODE_PARENT ? getPackageName() : pkg;
        if (target == null) target = getPackageName();
        String forPkg = target;
        if (ask) {
            asked = true;
            askButton.setText(R.string.family_pin_asking);
        }
        asker.execute(() -> {
            int code = FamilyCompanion.ask(this, id, forPkg, label, ask, reason);
            runOnUiThread(() -> {
                if (!id.equals(askId)) return;
                if (code == 200) {
                    if (ask) {
                        askButton.setText(R.string.family_pin_waiting);
                        message.setText(R.string.family_pin_asked);
                    }
                    handler.removeCallbacks(pollTask);
                    handler.postDelayed(pollTask, ASK_POLL_MS);
                } else {
                    endAsk(false);
                    if (ask) message.setText(R.string.family_pin_cant_reach);
                }
            });
        });
    }

    /** Ask a parent: the child says why first, from a short list, so the phone shows more than the app's name. */
    /** A picture for each reason, in REASONS' order. */
    private static final String[] REASON_ICONS = {"\uD83D\uDCDA", "\uD83E\uDDF9", "\uD83D\uDC6A", "\uD83D\uDE4B"};

    /** Why the child asks: four big cards in a row, in the PIN screen's colours. Back closes it without asking. */
    private void startAsk() {
        if (!canAsk() || asked) return;
        float d = getResources().getDisplayMetrics().density;
        android.app.Dialog dlg = new android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackground(backdrop(this, 0xF2101418));   // the PIN screen must not show through
        TextView q = text(30, true);
        q.setText(R.string.family_pin_why_asking);
        box.addView(q, wrap());
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = wrap();
        rowLp.topMargin = Math.round(28 * d);
        box.addView(row, rowLp);
        for (int i = 0; i < REASONS.length; i++) {
            final String r = REASONS[i];
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setGravity(Gravity.CENTER);
            card.setFocusable(true);
            card.setClickable(true);
            card.setBackground(cardBackground(d));
            int pad = Math.round(12 * d);
            card.setPadding(pad, pad, pad, pad);
            TextView icon = text(48, false);
            icon.setText(REASON_ICONS[i]);
            TextView label = text(19, true);
            label.setText(r);
            label.setDuplicateParentStateEnabled(true);
            label.setTextColor(new android.content.res.ColorStateList(
                    new int[][]{{android.R.attr.state_focused}, {}}, new int[]{0xFF101418, Color.WHITE}));
            card.addView(icon, wrap());
            LinearLayout.LayoutParams labelLp = wrap();
            labelLp.topMargin = Math.round(10 * d);
            card.addView(label, labelLp);
            card.setOnClickListener(v -> {
                dlg.dismiss();
                reason = r;
                if (canAsk() && !asked) register(true);
            });
            LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(Math.round(190 * d), Math.round(170 * d));
            cardLp.setMargins(Math.round(10 * d), 0, Math.round(10 * d), 0);
            row.addView(card, cardLp);
        }
        TextView back = text(16, false);
        back.setAlpha(0.6f);
        back.setText(R.string.family_pin_back);
        LinearLayout.LayoutParams backLp = wrap();
        backLp.topMargin = Math.round(24 * d);
        box.addView(back, backLp);
        dlg.setContentView(box);
        dlg.show();
        row.getChildAt(0).requestFocus();
    }

    private static StateListDrawable cardBackground(float d) {
        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(20 * d);
        normal.setColor(0x26FFFFFF);
        GradientDrawable focused = new GradientDrawable();
        focused.setCornerRadius(20 * d);
        focused.setColor(0xFFFFFFFF);
        focused.setStroke(Math.round(4 * d), 0xFF6EC1FF);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }

    private void pollAsk() {
        String id = askId;
        if (id == null) return;
        asker.execute(() -> {
            org.json.JSONObject answer = FamilyCompanion.askState(this, id);
            String state = answer == null ? null : answer.optString("state", null);
            int minutes = answer == null ? 0 : answer.optInt("minutes", 0);
            runOnUiThread(() -> {
                if (!id.equals(askId)) return;
                if ("allowed".equals(state)) {
                    endAsk(false);
                    allowedMinutes = minutes;
                    onUnlocked();
                } else if ("denied".equals(state)) {
                    endAsk(false);
                    message.setText(R.string.family_pin_denied);
                } else if ("expired".equals(state) || "used".equals(state)) {
                    // The server lost it (a restart, a long network gap): register again, keeping any ask.
                    boolean was = asked;
                    askId = null;
                    asked = false;
                    register(was);
                } else {
                    handler.postDelayed(pollTask, ASK_POLL_MS);   // pending, or the network blinked
                }
            });
        });
    }

    /** Forgets the request; with cancel, also tells the page so it stops offering Allow. */
    private void endAsk(boolean cancel) {
        String id = askId;
        askId = null;
        asked = false;
        handler.removeCallbacks(pollTask);
        if (cancel && id != null) asker.execute(() -> FamilyCompanion.cancelAsk(this, id));
        if (askButton != null) askButton.setText(R.string.family_pin_ask_parent);
    }

    /** True when why() last gave "Opens without the PIN ...", the blue line. */
    private boolean whyOpens;

    /** Bedtime, a used-up daily limit or when the app opens, under its name; empty for the ordinary lock. */
    private String why() {
        // A fresh store: the screen outlives a change of who is watching, and each child has their own rules.
        FamilyStore st = new FamilyStore(this);
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(st.zone());
        FamilyPolicy.Opens o = st.policy().opens(key != null ? key : pkg, now);
        whyOpens = false;
        if (o == null) return "";
        switch (o.why) {
            case "locked": return getString(R.string.family_pin_why_locked);
            case "bedtime": return o.at == null ? getString(R.string.family_pin_why_bedtime)
                    // "until 7:00 AM", not "until at 7:00 AM", when it ends today
                    : getString(R.string.family_pin_why_bedtime_until, whenDays(o.at, now) == 0
                        ? java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US).format(o.at)
                        : when(o.at, now));
            case "limit": return getString(R.string.family_pin_why_limit);
            default:
                whyOpens = o.at != null;
                return o.at == null ? "" : getString(R.string.family_pin_why_opens, when(o.at, now));
        }
    }

    /** Days from now to at: 0 today, 1 tomorrow, more for a named day. */
    static long whenDays(java.time.LocalDateTime at, java.time.ZonedDateTime now) {
        return java.time.temporal.ChronoUnit.DAYS.between(now.toLocalDate(), at.toLocalDate());
    }

    /** "at 3:00 PM", "tomorrow at 7:00 AM", "Monday at 3:00 PM": for a child waiting. */
    private String when(java.time.LocalDateTime at, java.time.ZonedDateTime now) {
        String time = java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US).format(at);
        long days = whenDays(at, now);
        if (days == 0) return getString(R.string.family_when_today, time);
        if (days == 1) return getString(R.string.family_when_tomorrow, time);
        return getString(R.string.family_when_day,
                at.getDayOfWeek().getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.getDefault()), time);
    }

    private void refresh() {
        long lock = store.lockoutLeft();
        switch (mode) {
            case MODE_SET:
                boolean welcome = !store.hasPin();   // the first run: say what this is before asking for a PIN
                title.setText(firstEntry == null ? getString(welcome ? R.string.family_pin_welcome_title : R.string.family_pin_new_title)
                        : getString(R.string.family_pin_again_title));
                subtitle.setText(firstEntry != null ? ""
                        : welcome ? getString(R.string.family_pin_welcome_subtitle, FamilyPin.MIN_LENGTH, FamilyPin.MAX_LENGTH)
                        : getString(R.string.family_pin_new_subtitle, FamilyPin.MIN_LENGTH, FamilyPin.MAX_LENGTH));
                break;
            case MODE_PARENT:
                title.setText(R.string.family_pin_parent_title);
                subtitle.setText(R.string.family_pin_parent_subtitle);
                break;
            default:
                title.setText(R.string.family_pin_enter_title);
                subtitle.setText(getPackageName().equals(pkg) ? getString(R.string.family_pin_launcher_settings)
                        : key != null && key.startsWith(FamilyPolicy.INPUT_KEY)
                        ? FamilyTileActivity.label(this, key.substring(FamilyPolicy.INPUT_KEY.length())) : appLabel(pkg));
        }
        String w = mode == MODE_LAUNCH || mode == MODE_COVER ? why() : "";
        reasonLine.setText(w);
        reasonLine.setVisibility(w.isEmpty() ? View.GONE : View.VISIBLE);
        // Amber for a rule that says no right now; blue for a time the app opens by itself.
        reasonLine.setTextColor(whyOpens ? 0xFF9AD0FF : 0xFFFFD27A);
        android.graphics.drawable.Drawable pic = mode == MODE_LAUNCH || mode == MODE_COVER ? picture() : null;
        icon.setImageDrawable(pic);
        icon.setVisibility(pic == null ? View.GONE : View.VISIBLE);
        askButton.setVisibility(canAsk() ? View.VISIBLE : View.GONE);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < entry.length(); i++) s.append('●');
        int expected = mode == MODE_SET ? 0 : store.pinLength();
        for (int i = entry.length(); i < expected; i++) s.append('○');
        dots.setText(s.length() == 0 ? " " : s);
        if (lock > 0 && mode != MODE_SET) {
            int wait = (int) ((lock + 999) / 1000);
            message.setText(getResources().getQuantityString(R.plurals.family_pin_too_many, wait, wait));
            setPadEnabled(false);
            handler.postDelayed(this::refresh, 1000);
        } else {
            if (!pad.isEnabled()) message.setText("");
            setPadEnabled(true);
        }
    }

    private void setPadEnabled(boolean on) {
        pad.setEnabled(on);
        for (int i = 0; i < pad.getChildCount(); i++) pad.getChildAt(i).setEnabled(on);
    }

    private String appLabel(String p) {
        if (p == null) return "";
        try {
            PackageManager pm = getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(p, 0)));
        } catch (PackageManager.NameNotFoundException e) {
            return p;
        }
    }

    // Input ---------------------------------------------------------------------------------------------------

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
            press(String.valueOf(keyCode - KeyEvent.KEYCODE_0));
            return true;
        }
        if (keyCode >= KeyEvent.KEYCODE_NUMPAD_0 && keyCode <= KeyEvent.KEYCODE_NUMPAD_9) {
            press(String.valueOf(keyCode - KeyEvent.KEYCODE_NUMPAD_0));
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_DEL) {
            press("⌫");
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            press("OK");
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (entry.length() > 0) {
            entry.setLength(0);
            refresh();
            return;
        }
        if (mode == MODE_COVER) goHome();
        finish();
    }

    private void press(String k) {
        if (store.lockoutLeft() > 0 && mode != MODE_SET) return;
        // The last digit is in and being checked: extra presses would make a five-digit "wrong" PIN.
        if (mode != MODE_SET && entry.length() >= store.pinLength() && !"⌫".equals(k)) return;
        message.setText("");
        if ("⌫".equals(k)) {
            if (entry.length() > 0) entry.setLength(entry.length() - 1);
        } else if ("OK".equals(k)) {
            submit();
            return;
        } else if (entry.length() < FamilyPin.MAX_LENGTH) {
            entry.append(k);
            if (mode != MODE_SET && entry.length() == store.pinLength()) {
                refresh();
                handler.postDelayed(this::submit, 150);   // let the last dot show before it is checked
                return;
            }
        }
        refresh();
    }

    private void submit() {
        String pin = entry.toString();
        entry.setLength(0);
        if (mode == MODE_SET) {
            if (firstEntry == null) {
                if (!FamilyPin.validFormat(pin)) {
                    message.setText(getString(R.string.family_pin_use_digits, FamilyPin.MIN_LENGTH, FamilyPin.MAX_LENGTH));
                } else {
                    firstEntry = pin;
                }
            } else if (firstEntry.equals(pin)) {
                store.setPin(pin);
                FamilyGate.revokeAll();
                finish();
                return;
            } else {
                firstEntry = null;
                message.setText(R.string.family_pin_mismatch);
            }
            refresh();
            return;
        }
        if (!store.check(pin)) {
            long left = store.lockoutLeft();
            if (left == 0) message.setText(R.string.family_pin_wrong);
            else FamilyCompanion.event(this, "lockout", askLabel(), (int) Math.max(1, (left + 59_999) / 60_000));
            refresh();
            return;
        }
        if (mode == MODE_PARENT) FamilyCompanion.event(this, "parent", null, null);
        else if (mode != MODE_SET) FamilyCompanion.event(this, "unlock", askLabel(), null);
        onUnlocked();
    }

    /** A parent's Allow from the page for this many minutes; 0 for the PIN or an Allow for the visit. */
    private int allowedMinutes;

    private void grant(String p) {
        if (allowedMinutes > 0) FamilyGate.grantFor(p, allowedMinutes * 60_000L);
        else FamilyGate.grant(p);
    }

    private void onUnlocked() {
        switch (mode) {
            case MODE_PARENT:
                FamilyParentActivity.openSession();
                startActivity(new Intent(this, FamilyParentActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                break;
            case MODE_COVER:
                if (getPackageName().equals(pkg)) FamilyParentActivity.openSession();   // launcher settings
                else if (pkg != null) {
                    grant(pkg);
                    reopen();
                }
                break;
            default:
                if (pkg != null) grant(pkg);
                if (target != null) {
                    try {
                        startActivity(target);
                    } catch (RuntimeException e) {
                        message.setText(getString(R.string.family_pin_cant_open, appLabel(pkg)));
                        return;
                    }
                }
        }
        finish();
    }

    /**
     * Brings the covered app back in front. Finishing alone isn't enough: many apps close
     * their own screen as soon as the cover hides it, and the TV then falls back to Home after a correct PIN. Its
     * launch intent resumes the app's task when it is still there and starts it when it isn't. Not for the TV app,
     * whose launch intent can switch the input.
     */
    private void reopen() {
        if (!FamilyPolicy.reopensAfterPin(pkg, getPackageName(), FamilyTileActivity.TV_APP)) return;
        Intent open = OpenOnStart.intent(getPackageManager(), pkg);
        if (open == null) return;
        try {
            startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w("FamilyPin", "can't reopen " + pkg, e);
        }
    }

    private void goHome() {
        // Our own Home, not the system's: until Phase 6 the system's Home is still Google TV.
        startActivity(new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }

    @Override
    protected void onStop() {
        // Left the PIN screen: an Allow arriving now must not open the app over whatever is on screen.
        if (askId != null) endAsk(true);
        message.setText("");   // a reused screen must not show the last visit's answer
        handler.removeCallbacks(rulesPoll);
        FamilyCompanion.removeListener(companion);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        asker.shutdown();   // lets a queued cancel reach the page
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
