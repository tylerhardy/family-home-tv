package com.gathin.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Map;

/**
 * family: "Who's watching?", the children's names and Everyone. Shown when the TV wakes after a standby as long as
 * the relock time, and from the Who's watching tile, only while there are children's profiles. A child picks their
 * own name, with no PIN of their own: their limits, bedtime and app locks apply until the next long standby.
 * Everyone, Back, or no answer keeps the household's rules.
 */
public class FamilyWhoActivity extends Activity {

    static void show(Context ctx) {
        if (new FamilyStore(ctx).profiles().isEmpty()) return;
        ctx.startActivity(new Intent(ctx, FamilyWhoActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        render();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        render();
    }

    private void render() {
        FamilyStore store = new FamilyStore(this);
        Map<String, String> profiles = store.profiles();
        if (profiles.isEmpty()) {
            finish();
            return;
        }
        String now = store.activeProfile();
        float d = getResources().getDisplayMetrics().density;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xF0101418);
        TextView title = new TextView(this);
        title.setText("Who's watching?");
        title.setTextColor(Color.WHITE);
        title.setTextSize(40);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setGravity(Gravity.CENTER);
        root.addView(title);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = Math.round(36 * d);
        root.addView(row, rlp);
        // Up to seven choices across a 960 dp screen.
        int width = Math.min(200, 880 / (profiles.size() + 1) - 24), size = profiles.size() <= 3 ? 26 : 20;
        Button focus = null;
        for (Map.Entry<String, String> e : profiles.entrySet()) {
            Button b = choice(row, store.avatar(e.getKey()) + "\n" + e.getValue(), e.getKey().equals(now), d, width, size,
                    () -> pick(e.getKey()));
            if (focus == null || e.getKey().equals(now)) focus = b;
        }
        choice(row, "\uD83C\uDFE0\nEveryone", now == null, d, width, size, () -> pick(null));
        TextView note = new TextView(this);
        note.setText("Each name has its own limits, bedtime and app locks. Everyone uses the household's rules.");
        note.setTextColor(0xB3FFFFFF);
        note.setTextSize(18);
        note.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = Math.round(36 * d);
        root.addView(note, nlp);
        setContentView(root);
        if (focus != null) focus.requestFocus();
    }

    private void pick(String profile) {
        FamilyGuardService.switchProfile(this, profile);
        finish();
    }

    private Button choice(LinearLayout row, String text, boolean current, float d, int width, int size, Runnable action) {
        Button b = new Button(this);
        // A picture on its own first line is drawn twice the size of the name.
        android.text.SpannableString t = new android.text.SpannableString(current ? text + "  ✓" : text);
        int nl = text.indexOf('\n');
        if (nl > 0) t.setSpan(new android.text.style.RelativeSizeSpan(2f), 0, nl, 0);
        b.setText(t);
        b.setAllCaps(false);
        b.setTextSize(size);
        b.setTextColor(Color.WHITE);
        b.setGravity(Gravity.CENTER);
        b.setBackground(background(d));
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(Math.round(width * d), Math.round(150 * d));
        lp.leftMargin = lp.rightMargin = Math.round(12 * d);
        row.addView(b, lp);
        return b;
    }

    private static StateListDrawable background(float d) {
        GradientDrawable normal = new GradientDrawable();
        normal.setCornerRadius(18 * d);
        normal.setColor(0x22FFFFFF);
        GradientDrawable focused = new GradientDrawable();
        focused.setCornerRadius(18 * d);
        focused.setColor(0x55FFFFFF);
        focused.setStroke(Math.round(4 * d), 0xFF6EC1FF);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{android.R.attr.state_focused}, focused);
        s.addState(new int[]{}, normal);
        return s;
    }
}
