package com.gathin.tvhome;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.util.Locale;
import java.util.Map;

/**
 * family: the extra Home tiles (Xbox, Switch, Steam Link, PC, Parent). Each is an activity-alias of this class
 * named FamilyTile&lt;Key&gt; with its own label and icon, so the launcher lists it like an app; it also appears in
 * the TV's own app list. Opening one switches to that HDMI input (with the PIN if the parent locked it) or opens
 * the parent area.
 */
public class FamilyTileActivity extends Activity {
    static final String ALIAS_PREFIX = "FamilyTile";
    /** The TV app that plays HDMI and the tuner on this set. */
    static final String TV_APP = "com.tcl.tv";
    /** Unlock key for "an open input tile started this TV app visit", used when the current input can't be read. */
    static final String TV_APP_INPUT = TV_APP + "#input";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        String key = keyOf(getIntent().getComponent() == null ? null : getIntent().getComponent().getClassName());
        if ("parent".equals(key)) {
            startActivity(FamilyParentActivity.sessionOpen()
                    ? new Intent(this, FamilyParentActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    : FamilyPinActivity.forParent(this));
        } else if ("backgrounds".equals(key)) {
            startActivity(new Intent(this, FamilyParentActivity.class).putExtra(FamilyParentActivity.EXTRA_BACKGROUNDS, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } else if ("who".equals(key)) {
            FamilyWhoActivity.show(this);
        } else if (key != null) {
            openInput(key);
        }
        finish();
    }

    private void openInput(String key) {
        FamilyStore store = new FamilyStore(this);
        String suffix = store.inputs().get(key);
        String inputId = suffix == null ? null : findInput(this, suffix);
        if (inputId == null) {
            Toast.makeText(this, getString(R.string.family_tile_not_connected, label(this, key)), Toast.LENGTH_LONG).show();
            return;
        }
        Intent view = inputIntent(inputId);
        if (store.lockedInputs().contains(key)) {
            startActivity(FamilyPinActivity.forLaunch(this, TV_APP, view));
        } else {
            FamilyGate.grant(TV_APP_INPUT);   // an open input; Live TV inside the same visit still needs the PIN
            try {
                startActivity(view);
            } catch (RuntimeException e) {
                Toast.makeText(this, getString(R.string.family_tile_cant_switch, label(this, key)), Toast.LENGTH_LONG).show();
            }
        }
    }

    /** The standard way to show a passthrough input: ACTION_VIEW on its channel URI, aimed at the TV app. */
    static Intent inputIntent(String inputId) {
        Uri uri = TvContract.buildChannelUriForPassthroughInput(inputId);
        return new Intent(Intent.ACTION_VIEW).setDataAndType(uri, "vnd.android.cursor.item/channel")
                .setPackage(TV_APP).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /** The full input id whose last path segment is the suffix ("HW15"), or null. */
    static String findInput(Context ctx, String suffix) {
        TvInputManager tim = (TvInputManager) ctx.getSystemService(Context.TV_INPUT_SERVICE);
        if (tim == null) return null;
        for (TvInputInfo info : tim.getTvInputList()) {
            if (info.getId().endsWith("/" + suffix)) return info.getId();
        }
        return null;
    }

    /** "com.gathin.tvhome.FamilyTileSteamLink" gives "steamlink". */
    static String keyOf(String className) {
        if (className == null) return null;
        int i = className.lastIndexOf(ALIAS_PREFIX);
        if (i < 0) return null;
        String k = className.substring(i + ALIAS_PREFIX.length()).toLowerCase(Locale.ROOT);
        return k.isEmpty() ? null : k;
    }

    /** The input tile aliases by key, as named in the manifest. */
    static final String[][] INPUT_TILES = {
            {"xbox", "FamilyTileXbox"}, {"switch", "FamilyTileSwitch"},
            {"steamlink", "FamilyTileSteamLink"}, {"pc", "FamilyTilePc"},
    };

    /**
     * Hide each input tile the household didn't map to an input (family_inputs), so a build with no household shows
     * only Parent. A mapped tile goes back to the manifest default. Written only when the state differs. Also shows
     * Who's watching while there are children's profiles.
     */
    static void syncInputTiles(Context ctx) {
        Map<String, String> inputs = new FamilyStore(ctx).inputs();
        PackageManager pm = ctx.getPackageManager();
        for (String[] t : INPUT_TILES) {
            ComponentName c = new ComponentName(ctx.getPackageName(), ctx.getPackageName() + "." + t[1]);
            int want = inputs.containsKey(t[0]) ? PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    : PackageManager.COMPONENT_ENABLED_STATE_DISABLED;
            try {
                if (pm.getComponentEnabledSetting(c) != want) {
                    pm.setComponentEnabledSetting(c, want, PackageManager.DONT_KILL_APP);
                }
            } catch (RuntimeException ignored) {
            }
        }
        // Who's watching: only while there are children's profiles (off in the manifest).
        ComponentName who = new ComponentName(ctx.getPackageName(), ctx.getPackageName() + ".FamilyTileWho");
        int want = new FamilyStore(ctx).profiles().isEmpty() ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                : PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        try {
            if (pm.getComponentEnabledSetting(who) != want) pm.setComponentEnabledSetting(who, want, PackageManager.DONT_KILL_APP);
        } catch (RuntimeException ignored) {
        }
    }

    /** The TV's own inputs a tile can open (HDMI and the other passthrough inputs), as {id suffix, name}. */
    static java.util.List<String[]> tvInputs(Context ctx) {
        java.util.List<String[]> out = new java.util.ArrayList<>();
        TvInputManager tim = (TvInputManager) ctx.getSystemService(Context.TV_INPUT_SERVICE);
        if (tim == null) return out;
        for (TvInputInfo info : tim.getTvInputList()) {
            if (!info.isPassthroughInput() || info.isHidden(ctx)) continue;
            String id = info.getId();
            String name = String.valueOf(info.loadLabel(ctx));
            CharSequence custom = info.loadCustomLabel(ctx);
            if (custom != null && custom.length() > 0 && !custom.toString().equals(name)) name = ctx.getString(R.string.family_input_custom_name, custom, name);
            out.add(new String[] {id.substring(id.lastIndexOf('/') + 1), name});
        }
        return out;
    }

    /** The TV's name for an input suffix, or the suffix itself. */
    static String inputName(Context ctx, String suffix) {
        for (String[] in : tvInputs(ctx)) if (in[0].equals(suffix)) return in[1];
        return suffix;
    }

    static String label(Context ctx, String key) {
        int id = ctx.getResources().getIdentifier("family_tile_" + key, "string", ctx.getPackageName());
        return id == 0 ? key : ctx.getString(id);
    }
}
