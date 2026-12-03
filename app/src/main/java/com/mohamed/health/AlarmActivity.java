package com.mohamed.health;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Date;
import java.util.HashSet;
import java.util.Set;

/** Full-screen medicine alarm, shown over the lock screen like a clock alarm. */
public class AlarmActivity extends Activity {
    private String slotId;
    private String ids;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        build(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        build(intent);
    }

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private Button button(String label, int bg, int fg) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(fg);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(18));
        b.setBackground(d);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(60));
        lp.topMargin = dp(12);
        b.setLayoutParams(lp);
        return b;
    }

    private void build(Intent in) {
        slotId = in.getStringExtra("slot");
        ids = in.getStringExtra("ids");
        boolean isSnooze = in.getBooleanExtra("snooze", false);
        JSONObject slot = slotId == null ? null : Reminders.findSlot(this, slotId);
        if (slot == null || ids == null || ids.isEmpty()) { finish(); return; }
        Set<String> want = new HashSet<>(Arrays.asList(ids.split(",")));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(dp(24), dp(48), dp(24), dp(32));
        root.setBackgroundColor(0xFF0F5E59);
        root.setLayoutDirection("ar".equals(Reminders.lang(this)) ? View.LAYOUT_DIRECTION_RTL : View.LAYOUT_DIRECTION_LTR);

        root.addView(text(DateFormat.getTimeFormat(this).format(new Date()), 56, Color.WHITE, true));
        TextView title = text(isSnooze
                ? Reminders.tr(this, "تذكير مؤجل", "Rappel reporté", "Snoozed reminder")
                : Reminders.tr(this, "حان وقت الدواء", "C’est l’heure du médicament", "Time for your medicine"), 24, Color.WHITE, true);
        title.setPadding(0, dp(4), 0, dp(20));
        root.addView(title);

        JSONArray meds = slot.optJSONArray("meds");
        if (meds != null) {
            for (int i = 0; i < meds.length(); i++) {
                JSONObject m = meds.optJSONObject(i);
                if (m == null || !want.contains(m.optString("id"))) continue;
                LinearLayout card = new LinearLayout(this);
                card.setOrientation(LinearLayout.VERTICAL);
                card.setGravity(Gravity.CENTER_HORIZONTAL);
                card.setPadding(dp(16), dp(16), dp(16), dp(16));
                GradientDrawable cd = new GradientDrawable();
                cd.setColor(0x26FFFFFF);
                cd.setCornerRadius(dp(20));
                card.setBackground(cd);
                LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                clp.bottomMargin = dp(12);
                card.setLayoutParams(clp);
                Bitmap photo = ReminderReceiver.decode(m.optString("photo"));
                if (photo != null) {
                    ImageView iv = new ImageView(this);
                    iv.setImageBitmap(photo);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    iv.setClipToOutline(true);
                    GradientDrawable ivd = new GradientDrawable();
                    ivd.setCornerRadius(dp(16));
                    iv.setBackground(ivd);
                    LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(140), dp(140));
                    ilp.bottomMargin = dp(10);
                    iv.setLayoutParams(ilp);
                    card.addView(iv);
                }
                card.addView(text(m.optString("name"), 24, Color.WHITE, true));
                String dose = m.optString("dose");
                if (!dose.isEmpty()) card.addView(text(dose, 17, 0xFFCFE6E3, false));
                root.addView(card);
            }
        }

        Button take = button(Reminders.tr(this, "أخذته", "Pris", "Taken"), Color.WHITE, 0xFF0F5E59);
        Button snooze = button(Reminders.tr(this, "تأجيل " + Reminders.snoozeMin(this) + " دقيقة",
                "Reporter " + Reminders.snoozeMin(this) + " min", "Snooze " + Reminders.snoozeMin(this) + " min"), 0x33FFFFFF, Color.WHITE);
        Button stop = button(Reminders.tr(this, "إيقاف التنبيه", "Arrêter le rappel", "Stop reminder"), 0x00000000, 0xFFFFD7D2);
        take.setOnClickListener(v -> act(ActionReceiver.TAKE));
        snooze.setOnClickListener(v -> act(ActionReceiver.SNOOZE));
        stop.setOnClickListener(v -> act(ActionReceiver.SKIP));
        root.addView(take);
        root.addView(snooze);
        root.addView(stop);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setBackgroundColor(0xFF0F5E59);
        sv.addView(root);
        setContentView(sv);
    }

    private void act(String action) {
        ActionReceiver.handle(this, action, slotId, ids);
        finish();
    }
}
