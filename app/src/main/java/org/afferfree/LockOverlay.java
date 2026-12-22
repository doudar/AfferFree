package org.afferfree;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Full-screen Tread Lock passcode pad, mirroring Peloton's "Enter Tread Lock Passcode". */
final class LockOverlay {
    interface Callback {
        void onPin(String pin);
        default void onKey() {}
    }

    private static final int BACKGROUND = 0xE60A0F14;
    private static final int CARD = 0xFF0F161C;
    private static final int CARD_BORDER = 0xFF2B3A33;
    private static final int KEY = 0xFF1E2A33;
    private static final int KEY_TEXT = 0xFFF4F7F2;
    private static final int DOT_EMPTY = 0xFF1B242C;
    private static final int ERROR = 0xFFFF8A80;

    private final Context context;
    private final WindowManager windows;
    private final Callback callback;
    private final LinearLayout root;
    private final TextView[] dots = new TextView[4];
    private final TextView message;
    private final StringBuilder entered = new StringBuilder();
    private boolean attached;

    LockOverlay(Context context, Callback callback) {
        this.context = context;
        this.callback = callback;
        this.windows = context.getSystemService(WindowManager.class);
        float d = context.getResources().getDisplayMetrics().density;
        int px = (int) (d * 4);
        root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(BACKGROUND);
        root.setClickable(true);
        root.setFocusable(true);

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(px * 8, px * 7, px * 8, px * 7);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(CARD);
        cardBg.setCornerRadius(d * 28);
        cardBg.setStroke(Math.max(1, (int) d), CARD_BORDER);
        card.setBackground(cardBg);

        TextView title = new TextView(context);
        title.setText("Enter Tread Lock Passcode");
        title.setTextColor(KEY_TEXT);
        title.setTextSize(20);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, px * 8);
        card.addView(title);

        LinearLayout dotRow = new LinearLayout(context);
        dotRow.setOrientation(LinearLayout.HORIZONTAL);
        dotRow.setGravity(Gravity.CENTER);
        dotRow.setPadding(0, 0, 0, px * 5);
        for (int i = 0; i < dots.length; i++) {
            TextView dot = new TextView(context);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) (d * 44), (int) (d * 44));
            lp.setMargins(px * 2, 0, px * 2, 0);
            dot.setLayoutParams(lp);
            dot.setGravity(Gravity.CENTER);
            dot.setTextColor(KEY_TEXT);
            dot.setTextSize(22);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(DOT_EMPTY);
            bg.setCornerRadius(d * 8);
            dot.setBackground(bg);
            dots[i] = dot;
            dotRow.addView(dot);
        }
        card.addView(dotRow);

        message = new TextView(context);
        message.setTextColor(ERROR);
        message.setTextSize(14);
        message.setGravity(Gravity.CENTER);
        message.setMinHeight((int) (d * 24));
        message.setPadding(0, 0, 0, px * 2);
        card.addView(message);

        String[] keys = {"1", "2", "3", "4", "5", "6", "7", "8", "9", "", "0", "\u232B"};
        for (int row = 0; row < 4; row++) {
            LinearLayout line = new LinearLayout(context);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.setGravity(Gravity.CENTER);
            for (int col = 0; col < 3; col++) {
                String key = keys[row * 3 + col];
                if (key.isEmpty()) {
                    View blank = new View(context);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) (d * 96), (int) (d * 64));
                    lp.setMargins(px, px, px, px);
                    blank.setLayoutParams(lp);
                    line.addView(blank);
                    continue;
                }
                Button button = new Button(context);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams((int) (d * 96), (int) (d * 64));
                lp.setMargins(px, px, px, px);
                button.setLayoutParams(lp);
                button.setText(key);
                button.setTextColor(KEY_TEXT);
                button.setTextSize(22);
                button.setAllCaps(false);
                button.setPadding(0, 0, 0, 0);
                button.setMinWidth(0);
                button.setMinHeight(0);
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(KEY);
                bg.setCornerRadius(d * 8);
                button.setBackground(bg);
                button.setOnClickListener(v -> press(key));
                line.addView(button);
            }
            card.addView(line);
        }

        LinearLayout.LayoutParams cardParams =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        root.addView(card, cardParams);
        updateDots();
    }

    private void press(String key) {
        callback.onKey();
        if ("\u232B".equals(key)) {
            if (entered.length() > 0) entered.setLength(entered.length() - 1);
            message.setText("");
            updateDots();
            return;
        }
        if (entered.length() >= 4) return;
        entered.append(key);
        message.setText("");
        updateDots();
        if (entered.length() == 4) {
            callback.onPin(entered.toString());
        }
    }

    private void updateDots() {
        for (int i = 0; i < dots.length; i++)
            dots[i].setText(i < entered.length() ? "\u2022" : "");
    }

    void error(String text) {
        entered.setLength(0);
        message.setText(text);
        updateDots();
    }

    void clearEntry() {
        entered.setLength(0);
        message.setText("");
        updateDots();
    }

    void show() {
        if (attached) return;
        WindowManager.LayoutParams layout =
                new WindowManager.LayoutParams(
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                        PixelFormat.TRANSLUCENT);
        layout.setTitle("AfferFree Tread Lock");
        try {
            windows.addView(root, layout);
            attached = true;
        } catch (RuntimeException e) {
            System.out.println("AfferFreeLock: cannot show passcode pad: " + e);
        }
    }

    void hide() {
        if (!attached) return;
        attached = false;
        try {
            windows.removeView(root);
        } catch (RuntimeException ignored) {
        }
    }
}
