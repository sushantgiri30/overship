package dev.overship.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Tiny styling helpers: colors, dp, rounded/ripple backgrounds, text. */
final class Ui {
  // Palette. Values are swapped by applyTheme() before any view is built, so every
  // helper below reads the current theme's colours at call time.
  static int BG, CARD, TEXT, MUTED, FAINT, ACCENT, ACCENT_SOFT, ACCENT_LINE, GOOD, GOOD_SOFT, BAD, BAD_SOFT,
      LINE, CHIP, RIPPLE, DROP_ON, DROP_OFF;
  /** Text/icon colour drawn on top of ACCENT (same in both themes). */
  static final int ON_ACCENT = 0xFFFFFFFF;
  static boolean dark = false;

  static void applyTheme(boolean useDark) {
    dark = useDark;
    if (dark) {
      BG = 0xFF0F141B;
      CARD = 0xFF18202B;
      TEXT = 0xFFE7EDF5;
      MUTED = 0xFF9AA7B8;
      FAINT = 0xFF6E7C8F;
      ACCENT = 0xFF5B8DEF;
      ACCENT_SOFT = 0xFF1B2B44;
      ACCENT_LINE = 0xFF34507F;
      GOOD = 0xFF4ADE80;
      GOOD_SOFT = 0xFF123222;
      BAD = 0xFFF87171;
      BAD_SOFT = 0xFF3B1B1B;
      LINE = 0xFF2A3543;
      CHIP = 0xFF222C3A;
      RIPPLE = 0x33FFFFFF;
      DROP_ON = 0xFF15243B;
      DROP_OFF = 0xFF141C26;
    } else {
      BG = 0xFFF3F5F9;
      CARD = 0xFFFFFFFF;
      TEXT = 0xFF111827;
      MUTED = 0xFF667085;
      FAINT = 0xFF98A2B3;
      ACCENT = 0xFF2563EB;
      ACCENT_SOFT = 0xFFE8F0FE;
      ACCENT_LINE = 0xFFB9CFFB;
      GOOD = 0xFF15803D;
      GOOD_SOFT = 0xFFE7F6EC;
      BAD = 0xFFDC2626;
      BAD_SOFT = 0xFFFDECEC;
      LINE = 0xFFE4E7EC;
      CHIP = 0xFFEEF2F6;
      RIPPLE = 0x22000000;
      DROP_ON = 0xFFF7FAFF;
      DROP_OFF = 0xFFF8F9FB;
    }
  }

  private static float density = 2f;

  static void init(Context c) {
    density = c.getResources().getDisplayMetrics().density;
  }

  static int dp(float v) {
    return Math.round(v * density);
  }

  static GradientDrawable round(int fill, float radiusDp) {
    GradientDrawable g = new GradientDrawable();
    g.setShape(GradientDrawable.RECTANGLE);
    g.setColor(fill);
    g.setCornerRadius(dp(radiusDp));
    return g;
  }

  /** Rounded only at the top — for sheets that rise from the bottom edge. */
  static GradientDrawable roundTop(int fill, float radiusDp) {
    GradientDrawable g = new GradientDrawable();
    g.setShape(GradientDrawable.RECTANGLE);
    g.setColor(fill);
    float r = dp(radiusDp);
    g.setCornerRadii(new float[]{r, r, r, r, 0, 0, 0, 0});
    return g;
  }

  /** Circle filled with {@code fill} that ripples without a visible square behind it. */
  static Drawable circlePressable(int fill) {
    return new RippleDrawable(ColorStateList.valueOf(RIPPLE), round(fill, 40f), round(0xFFFFFFFF, 40f));
  }

  static GradientDrawable roundStroke(int fill, int stroke, float strokeDp, float radiusDp) {
    GradientDrawable g = round(fill, radiusDp);
    g.setStroke(Math.max(1, dp(strokeDp)), stroke);
    return g;
  }

  static GradientDrawable dashed(int fill, int stroke, float radiusDp) {
    GradientDrawable g = round(fill, radiusDp);
    g.setStroke(Ui.dp(1.5f), stroke, dp(6), dp(5));
    return g;
  }

  /** Rounded background with a ripple on press. */
  static Drawable pressable(int fill, float radiusDp) {
    return new RippleDrawable(ColorStateList.valueOf(RIPPLE), round(fill, radiusDp), round(0xFFFFFFFF, radiusDp));
  }

  static Drawable pressableStroke(int fill, int stroke, float strokeDp, float radiusDp) {
    return new RippleDrawable(ColorStateList.valueOf(RIPPLE), roundStroke(fill, stroke, strokeDp, radiusDp), round(0xFFFFFFFF, radiusDp));
  }

  static TextView text(Context c, String s, float sp, int color, boolean bold) {
    TextView t = new TextView(c);
    t.setText(s);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
    t.setTextColor(color);
    if (bold) t.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
    return t;
  }

  static LinearLayout col(Context c) {
    LinearLayout l = new LinearLayout(c);
    l.setOrientation(LinearLayout.VERTICAL);
    return l;
  }

  static LinearLayout row(Context c) {
    LinearLayout l = new LinearLayout(c);
    l.setOrientation(LinearLayout.HORIZONTAL);
    l.setGravity(Gravity.CENTER_VERTICAL);
    return l;
  }

  /** A card-coloured rounded panel with a hairline border. */
  static LinearLayout card(Context c) {
    LinearLayout l = col(c);
    l.setBackground(roundStroke(CARD, LINE, 1f, 18f));
    int p = dp(16);
    l.setPadding(p, p, p, p);
    return l;
  }

  static LinearLayout.LayoutParams lp(int w, int h) {
    return new LinearLayout.LayoutParams(w, h);
  }

  static LinearLayout.LayoutParams lpm(int w, int h, float l, float t, float r, float b) {
    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
    p.setMargins(dp(l), dp(t), dp(r), dp(b));
    return p;
  }
}
