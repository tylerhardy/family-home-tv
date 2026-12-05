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
}
