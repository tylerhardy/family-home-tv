package com.gathin.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.util.List;

/**
 * family: the hooks AppAdapter calls, kept here so the upstream file changes by a few marked lines.
 */
final class FamilyTiles {
    private FamilyTiles() { }

    /** One of our own aliases (Xbox, Parent...), which the adapter lists although they are in our package. */
    static boolean isTile(String className) {
        return FamilyTileActivity.keyOf(className) != null
                && !FamilyTileActivity.class.getName().equals(className);
    }

    /**
     * Position in dock_apps, which may name a whole package ("com.netflix.ninja") or one component
     * ("com.gathin.tvhome/.FamilyTileXbox") so our tiles, which share one package, can be ordered too.
     */
    static int rank(List<String> favourites, ComponentName component) {
        int i = favourites.indexOf(component.flattenToShortString());
        return i >= 0 ? i : favourites.indexOf(component.getPackageName());
    }

    /** The PIN needed to open this tile now: locked apps, locked inputs and the Parent tile. */
    static boolean locked(Context ctx, ComponentName component) {
        String key = FamilyTileActivity.keyOf(component.getClassName());
        if (component.getPackageName().equals(ctx.getPackageName()) && key != null) {
            return "parent".equals(key) || new FamilyStore(ctx).lockedInputs().contains(key);
        }
        return FamilyGate.showsLock(ctx, component.getPackageName());
    }

    /** A small padlock in the tile's top-right corner while it needs the PIN. */
    static void bindBadge(View card, ComponentName component) {
        if (!(card instanceof FrameLayout)) return;
        FrameLayout frame = (FrameLayout) card;
        ImageView badge = (ImageView) frame.getTag(R.id.family_badge);
        if (badge == null) {
            float d = card.getResources().getDisplayMetrics().density;
            badge = new ImageView(card.getContext());
            badge.setImageResource(R.drawable.family_lock);
            int size = Math.round(22 * d), m = Math.round(6 * d);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.END);
            lp.setMargins(m, m, m, m);
            frame.addView(badge, lp);
            frame.setTag(R.id.family_badge, badge);
        }
        boolean show = component != null && locked(card.getContext(), component);
        badge.setVisibility(show ? View.VISIBLE : View.GONE);
        bindTimeLeft(frame, component);
    }

    /**
     * A small pill in the tile's bottom-left corner: what is left of the app's daily limit today, or on the Who's
     * watching tile, who is watching now.
     */
    private static void bindTimeLeft(FrameLayout frame, ComponentName component) {
        android.widget.TextView pill = (android.widget.TextView) frame.getTag(R.id.family_time);
        Context ctx = frame.getContext();
        String who = null;
        if (component != null && component.getClassName().endsWith(".FamilyTileWho")) {
            FamilyStore st = new FamilyStore(ctx);
            String now = st.activeProfile();
            String name = now == null ? null : st.profiles().get(now);
            who = name == null ? ctx.getString(R.string.family_tiles_everyone) : ctx.getString(R.string.family_tiles_who, st.avatar(now), name);
        }
        // An input tile is one of our own aliases; its limit is kept under "tvinput.<tile>".
        String tile = component == null || !component.getPackageName().equals(ctx.getPackageName()) ? null
                : FamilyTileActivity.keyOf(component.getClassName());
        String limitKey = who != null || component == null ? null
                : tile != null ? FamilyPolicy.INPUT_KEY + tile
                : component.getPackageName().equals(ctx.getPackageName()) ? null : component.getPackageName();
        long secs = limitKey == null ? -1 : new FamilyStore(ctx).policy().limitSecondsLeft(limitKey);
        if (secs < 0 && who == null) {
            if (pill != null) pill.setVisibility(View.GONE);
            return;
        }
        if (pill == null) {
            float d = frame.getResources().getDisplayMetrics().density;
            pill = new android.widget.TextView(ctx);
            pill.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11);
            pill.setTextColor(0xFFFFFFFF);
            int px = Math.round(6 * d), py = Math.round(2 * d), m = Math.round(6 * d);
            pill.setPadding(px, py, px, py);
            android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
            bg.setCornerRadius(10 * d);
            bg.setColor(0xB3000000);
            pill.setBackground(bg);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.START);
            lp.setMargins(m, m, m, m);
            frame.addView(pill, lp);
            frame.setTag(R.id.family_time, pill);
        }
        pill.setText(who != null ? who : timeLeftText(frame.getContext(), FamilyPolicy.minutesLeft(secs)));
        pill.setVisibility(View.VISIBLE);
    }

    /**
     * Tile launch: true when this took over. Our own tiles start here, plainly: the adapter's NEW_TASK plus
     * RESET_TASK_IF_NEEDED only brings the launcher's own task forward, so the tile never opened. The tile
     * itself then decides about the PIN.
     */
    static boolean interceptLaunch(Context ctx, ComponentName component, Intent intent) {
        if (component.getPackageName().equals(ctx.getPackageName())) {
            Intent own = new Intent(Intent.ACTION_MAIN).setComponent(component);
            if (!(ctx instanceof android.app.Activity)) own.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(own);
            return true;
        }
        return FamilyGate.launch(ctx, component.getPackageName(), intent);
    }

    /** "25 min left", "1 h left", "1 h 10 min left", or "Time's up". */
    static String timeLeftText(android.content.Context c, int m) {
        if (m <= 0) return c.getString(R.string.family_time_up);
        if (m < 60) return c.getString(R.string.family_left_min, m);
        return m % 60 == 0 ? c.getString(R.string.family_left_h, m / 60) : c.getString(R.string.family_left_h_min, m / 60, m % 60);
    }
}
