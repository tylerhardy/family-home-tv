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
    private TextView title, subtitle, dots, message;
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
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xF2101418);

        title = text(30, true);
        subtitle = text(20, false);
        subtitle.setAlpha(0.75f);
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

        root.addView(title, wrap());
        root.addView(subtitle, wrap());
        LinearLayout.LayoutParams dotsLp = wrap();
        dotsLp.topMargin = Math.round(8 * d);
        root.addView(dots, dotsLp);
        root.addView(message, wrap());
        LinearLayout.LayoutParams padLp = wrap();
        padLp.topMargin = Math.round(4 * d);
        root.addView(pad, padLp);
        askButton = new Button(this);
        askButton.setText("Ask a parent");
        askButton.setTextSize(18);
        askButton.setTextColor(Color.WHITE);
        askButton.setAllCaps(false);
        askButton.setBackground(pillBackground(d));
        askButton.setPadding(Math.round(28 * d), 0, Math.round(28 * d), 0);
        askButton.setOnClickListener(v -> startAsk());
        LinearLayout.LayoutParams askLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                Math.round(48 * d));
        askLp.topMargin = Math.round(10 * d);
        root.addView(askButton, askLp);
        pad.getChildAt(4).requestFocus();   // start on 5, the middle of the pad
        return root;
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
                message.setText("Can't open " + appLabel(pkg));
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
            askButton.setText("Asking…");
        }
        asker.execute(() -> {
            int code = FamilyCompanion.ask(this, id, forPkg, label, ask, reason);
            runOnUiThread(() -> {
                if (!id.equals(askId)) return;
                if (code == 200) {
                    if (ask) {
                        askButton.setText("Waiting for a parent…");
                        message.setText("Asked on the parent's phone. The PIN still works.");
                    }
                    handler.removeCallbacks(pollTask);
                    handler.postDelayed(pollTask, ASK_POLL_MS);
                } else {
                    endAsk(false);
                    if (ask) message.setText("Can't reach the parent's phone. Use the PIN.");
                }
            });
        });
    }

    /** Ask a parent: the child says why first, from a short list, so the phone shows more than the app's name. */
    private void startAsk() {
        if (!canAsk() || asked) return;
        new android.app.AlertDialog.Builder(this)
                .setTitle("Why are you asking?")
                .setItems(REASONS, (dlg, which) -> {
                    reason = REASONS[which];
                    if (canAsk() && !asked) register(true);
                })
                .show();
    }

    private void pollAsk() {
        String id = askId;
        if (id == null) return;
        asker.execute(() -> {
            String state = FamilyCompanion.askState(this, id);
            runOnUiThread(() -> {
                if (!id.equals(askId)) return;
                if ("allowed".equals(state)) {
                    endAsk(false);
                    onUnlocked();
                } else if ("denied".equals(state)) {
                    endAsk(false);
                    message.setText("A parent said not now.");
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
        if (askButton != null) askButton.setText("Ask a parent");
    }

    /** Bedtime or a used-up daily limit, after the app's name; empty for the ordinary lock. */
    private String why() {
        // A fresh store: the screen outlives a change of who is watching, and each child has their own rules.
        String r = new FamilyStore(this).policy().reason(key != null ? key : pkg, java.time.ZonedDateTime.now());
        if ("bedtime".equals(r)) return " · Bedtime";
        if ("limit".equals(r)) return " · Time's up for today";
        return "";
    }

    private void refresh() {
        long lock = store.lockoutLeft();
        switch (mode) {
            case MODE_SET:
                title.setText(firstEntry == null ? "Choose a new PIN" : "Enter the new PIN again");
                subtitle.setText(firstEntry == null ? FamilyPin.MIN_LENGTH + " to " + FamilyPin.MAX_LENGTH + " digits, then OK" : "");
                break;
            case MODE_PARENT:
                title.setText("Parent PIN");
                subtitle.setText("Settings, apps and inputs");
                break;
            default:
                title.setText("Enter PIN");
                subtitle.setText(getPackageName().equals(pkg) ? "Launcher settings"
                        : (key != null && key.startsWith(FamilyPolicy.INPUT_KEY)
                        ? FamilyTileActivity.label(this, key.substring(FamilyPolicy.INPUT_KEY.length())) : appLabel(pkg)) + why());
        }
        askButton.setVisibility(canAsk() ? View.VISIBLE : View.GONE);
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < entry.length(); i++) s.append('●');
        int expected = mode == MODE_SET ? 0 : store.pinLength();
        for (int i = entry.length(); i < expected; i++) s.append('○');
        dots.setText(s.length() == 0 ? " " : s);
        if (lock > 0 && mode != MODE_SET) {
            message.setText("Too many tries. Wait " + ((lock + 999) / 1000) + " seconds.");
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
                    message.setText("Use " + FamilyPin.MIN_LENGTH + " to " + FamilyPin.MAX_LENGTH + " digits.");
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
                message.setText("The two PINs did not match. Start again.");
            }
            refresh();
            return;
        }
        if (!store.check(pin)) {
            long left = store.lockoutLeft();
            if (left == 0) message.setText("Wrong PIN");
            else FamilyCompanion.event(this, "lockout", askLabel(), (int) Math.max(1, (left + 59_999) / 60_000));
            refresh();
            return;
        }
        if (mode == MODE_PARENT) FamilyCompanion.event(this, "parent", null, null);
        else if (mode != MODE_SET) FamilyCompanion.event(this, "unlock", askLabel(), null);
        onUnlocked();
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
                    FamilyGate.grant(pkg);
                    reopen();
                }
                break;
            default:
                if (pkg != null) FamilyGate.grant(pkg);
                if (target != null) {
                    try {
                        startActivity(target);
                    } catch (RuntimeException e) {
                        message.setText("Can't open " + appLabel(pkg));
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
