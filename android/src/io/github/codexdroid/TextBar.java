package io.github.codexdroid;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ReplacementSpan;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Keep the original character counts, spacing and clipboard text of a block-character chart. */
final class TextBar extends ReplacementSpan {
  private static final Pattern CELL = Pattern.compile("^[█░]{1,14}$");
  private static final Pattern PERCENT =
      Pattern.compile("(?m)(?<!\\S)[█░]{2,64}(?=[ \\t]+\\d+(?:[.,]\\d+)?%[ \\t]*$)");

  static CharSequence style(CharSequence text, boolean cell) {
    Matcher bars = (cell ? CELL : PERCENT).matcher(text);
    if (!bars.find()) return text;
    SpannableString result = new SpannableString(text);
    do {
      result.setSpan(new TextBar(), bars.start(), bars.end(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    } while (bars.find());
    return result;
  }

  @Override
  public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
    return Math.round((end - start) * paint.measureText("0"));
  }

  @Override
  public void draw(
      Canvas canvas,
      CharSequence text,
      int start,
      int end,
      float x,
      int top,
      int baseline,
      int bottom,
      Paint paint) {
    int color = paint.getColor();
    float center = baseline + (paint.ascent() + paint.descent()) / 2;
    float radius = paint.getTextSize() * .24f;
    float unit = paint.measureText("0");
    for (int i = start; i < end; ) {
      int j = i + 1;
      while (j < end && text.charAt(j) == text.charAt(i)) j++;
      paint.setColor(text.charAt(i) == '█' ? Ui.MINT : 0xff3d5053);
      canvas.drawRoundRect(
          x + unit * (i - start),
          center - radius,
          x + unit * (j - start),
          center + radius,
          radius / 2,
          radius / 2,
          paint);
      i = j;
    }
    paint.setColor(color);
  }
}
