package dev.overship.app;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/** Wrapping row layout for the target chips (no AndroidX Flexbox needed). */
final class FlowLayout extends ViewGroup {
  int hGap, vGap;

  FlowLayout(Context c) {
    super(c);
    hGap = Ui.dp(8);
    vGap = Ui.dp(8);
  }

  @Override
  protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
    int width = MeasureSpec.getSize(widthMeasureSpec);
    int padL = getPaddingLeft(), padR = getPaddingRight(), padT = getPaddingTop(), padB = getPaddingBottom();
    int avail = Math.max(0, width - padL - padR);
    int x = 0, y = 0, rowH = 0;
    int childW = MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST);
    int childH = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED);
    for (int i = 0; i < getChildCount(); i++) {
      View ch = getChildAt(i);
      if (ch.getVisibility() == GONE) continue;
      ch.measure(childW, childH);
      int cw = ch.getMeasuredWidth(), chh = ch.getMeasuredHeight();
      if (x > 0 && x + cw > avail) {
        x = 0;
        y += rowH + vGap;
        rowH = 0;
      }
      x += cw + hGap;
      rowH = Math.max(rowH, chh);
    }
    int h = y + rowH + padT + padB;
    setMeasuredDimension(width, resolveSize(h, heightMeasureSpec));
  }

  @Override
  protected void onLayout(boolean changed, int l, int t, int r, int b) {
    int padL = getPaddingLeft(), padT = getPaddingTop();
    int avail = Math.max(0, r - l - padL - getPaddingRight());
    int x = 0, y = padT, rowH = 0;
    for (int i = 0; i < getChildCount(); i++) {
      View ch = getChildAt(i);
      if (ch.getVisibility() == GONE) continue;
      int cw = ch.getMeasuredWidth(), chh = ch.getMeasuredHeight();
      if (x > 0 && x + cw > avail) {
        x = 0;
        y += rowH + vGap;
        rowH = 0;
      }
      ch.layout(padL + x, y, padL + x + cw, y + chh);
      x += cw + hGap;
      rowH = Math.max(rowH, chh);
    }
  }
}
