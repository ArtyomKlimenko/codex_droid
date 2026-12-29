package io.github.codexdroid;

import android.content.Context;
import android.graphics.*;
import android.view.View;

final class Ink extends View {
  private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Path path = new Path();
  String icon;
  float size;

  Ink(Context c, String type, int color, float glyph) {
    super(c);
    icon = type;
    size = glyph * getResources().getDisplayMetrics().density;
    p.setColor(color);
    p.setStrokeWidth(1.75f);
    p.setStyle(Paint.Style.STROKE);
    p.setStrokeCap(Paint.Cap.ROUND);
    p.setStrokeJoin(Paint.Join.ROUND);
    setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
  }

  void style(String name, int color) {
    icon = name;
    p.setColor(color);
    invalidate();
  }

  void line(Canvas c, float... xy) {
    path.reset();
    path.moveTo(xy[0], xy[1]);
    for (int i = 2; i < xy.length; i += 2) path.lineTo(xy[i], xy[i + 1]);
    c.drawPath(path, p);
  }

  void rounded(Canvas c, float l, float t, float r, float b, float a) {
    c.drawRoundRect(l, t, r, b, a, a, p);
  }

  void dot(Canvas c, float x, float y) {
    p.setStyle(Paint.Style.FILL);
    c.drawCircle(x, y, 1.55f, p);
    p.setStyle(Paint.Style.STROKE);
  }

  @Override
  protected void onDraw(Canvas c) {
    float s = Math.min(size, Math.min(getWidth(), getHeight()));
    c.translate((getWidth() - s) / 2, (getHeight() - s) / 2);
    c.scale(s / 24, s / 24);
    switch (icon) {
      case "droid":
        p.setStrokeWidth(2.2f);
        line(c, 3, 4, 21, 4, 21, 17, 12, 21, 3, 17, 3, 4);
        line(c, 7, 9, 10, 12, 7, 15);
        line(c, 13, 15, 17, 15);
        break;
      case "chat":
        path.reset();
        path.moveTo(6, 4);
        path.lineTo(18, 4);
        path.quadTo(21, 4, 21, 7);
        path.lineTo(21, 15);
        path.quadTo(21, 18, 18, 18);
        path.lineTo(10, 18);
        path.lineTo(4, 21);
        path.lineTo(4, 17);
        path.quadTo(3, 16, 3, 14);
        path.lineTo(3, 7);
        path.quadTo(3, 4, 6, 4);
        c.drawPath(path, p);
        line(c, 7, 9, 17, 9);
        line(c, 7, 13, 13, 13);
        break;
      case "folder":
        path.reset();
        path.moveTo(4, 5);
        path.lineTo(10, 5);
        path.lineTo(12, 7);
        path.lineTo(19, 7);
        path.quadTo(22, 7, 22, 10);
        path.lineTo(22, 17);
        path.quadTo(22, 20, 19, 20);
        path.lineTo(5, 20);
        path.quadTo(2, 20, 2, 17);
        path.lineTo(2, 7);
        path.quadTo(2, 5, 4, 5);
        c.drawPath(path, p);
        line(c, 3, 10, 21, 10);
        break;
      case "activity":
        line(c, 2, 12, 6, 12, 9, 4, 14, 20, 17, 12, 22, 12);
        break;
      case "sliders":
        line(c, 3, 6, 8, 6);
        line(c, 12, 6, 21, 6);
        c.drawCircle(10, 6, 2, p);
        line(c, 3, 12, 14, 12);
        line(c, 18, 12, 21, 12);
        c.drawCircle(16, 12, 2, p);
        line(c, 3, 18, 6, 18);
        line(c, 10, 18, 21, 18);
        c.drawCircle(8, 18, 2, p);
        break;
      case "search":
        c.drawCircle(10.3f, 10.3f, 6.8f, p);
        line(c, 15.5f, 15.5f, 21, 21);
        break;
      case "plus":
        line(c, 5, 12, 19, 12);
        line(c, 12, 5, 12, 19);
        break;
      case "back":
        line(c, 11, 5, 4, 12, 11, 19);
        line(c, 4, 12, 21, 12);
        break;
      case "next":
        line(c, 9, 5, 16, 12, 9, 19);
        break;
      case "download":
        line(c, 12, 3, 12, 15);
        line(c, 7, 10, 12, 15, 17, 10);
        line(c, 4, 16, 4, 20, 20, 20, 20, 16);
        break;
      case "down":
        line(c, 6, 9, 12, 15, 18, 9);
        break;
      case "end":
        line(c, 5, 10, 12, 17, 19, 10);
        line(c, 12, 4, 12, 17);
        line(c, 6, 21, 18, 21);
        break;
      case "send":
        p.setStrokeWidth(2.2f);
        line(c, 5, 11, 12, 4, 19, 11);
        line(c, 12, 4, 12, 20);
        break;
      case "stop":
        p.setStyle(Paint.Style.FILL);
        rounded(c, 5, 5, 19, 19, 3);
        p.setStyle(Paint.Style.STROKE);
        break;
      case "more":
        dot(c, 5, 12);
        dot(c, 12, 12);
        dot(c, 19, 12);
        break;
      case "x":
        line(c, 6, 6, 18, 18);
        line(c, 6, 18, 18, 6);
        break;
      case "check":
        line(c, 4, 12, 10, 18, 20, 6);
        break;
      case "clock":
        c.drawCircle(12, 12, 9, p);
        line(c, 12, 7, 12, 12, 16, 14);
        break;
      case "refresh":
        c.drawArc(4, 4, 20, 20, -79, 282, false, p);
        line(c, 3, 5, 4, 10, 9, 9);
        break;
      case "copy":
        rounded(c, 8, 8, 20, 21, 2.7f);
        line(c, 15, 5, 15, 3, 4, 3, 4, 15, 5, 15);
        break;
      case "file":
        line(c, 5, 3, 14, 3, 20, 9, 20, 21, 5, 21, 5, 3);
        line(c, 14, 4, 14, 9, 19, 9);
        line(c, 9, 13, 16, 13);
        line(c, 9, 17, 14, 17);
        break;
      case "clip":
        c.rotate(43, 12, 12);
        path.reset();
        path.moveTo(6, 12);
        path.lineTo(6, 7);
        path.cubicTo(6, -1, 18, -1, 18, 7);
        path.lineTo(18, 17);
        path.cubicTo(18, 24, 9, 24, 9, 17);
        path.lineTo(9, 7);
        path.cubicTo(9, 3, 14, 3, 14, 7);
        path.lineTo(14, 16);
        c.drawPath(path, p);
        break;
      case "mic":
        rounded(c, 8.5f, 2, 15.5f, 15, 3.5f);
        c.drawArc(5, 4.5f, 19, 18.5f, 0, 180, false, p);
        line(c, 12, 19, 12, 22);
        break;
      case "image":
        rounded(c, 3, 4, 21, 20, 3);
        c.drawCircle(8.5f, 9, 1.7f, p);
        line(c, 4, 17, 9, 13, 12, 16, 16, 11, 21, 16);
        break;
      case "star":
        line(
            c, 12, 2.5f, 15, 8.6f, 21.8f, 9.6f, 16.9f, 14.4f, 18, 21.1f, 12, 17.9f, 6, 21.1f, 7.1f,
            14.4f, 2.2f, 9.6f, 9, 8.6f, 12, 2.5f);
        break;
      case "monitor":
        rounded(c, 2, 4, 22, 17, 2);
        line(c, 12, 17, 12, 21);
        line(c, 7, 21, 17, 21);
        break;
      case "bell":
        path.reset();
        path.moveTo(4, 17);
        path.quadTo(6, 14, 6, 10);
        path.cubicTo(6, 1, 18, 1, 18, 10);
        path.quadTo(18, 14, 20, 17);
        path.close();
        c.drawPath(path, p);
        c.drawArc(10, 17, 14, 21, 10, 160, false, p);
        break;
      case "lock":
        rounded(c, 5, 10, 19, 21, 2);
        c.drawArc(8, 3, 16, 11, 180, 180, false, p);
        line(c, 8, 7, 8, 10);
        line(c, 16, 7, 16, 10);
        line(c, 12, 14, 12, 17);
        break;
      case "log":
        line(c, 6, 7, 11, 12, 6, 17);
        line(c, 13, 17, 19, 17);
        break;
      case "spark":
        line(
            c, 12, 2, 14.4f, 9.5f, 22, 12, 14.4f, 14.5f, 12, 22, 9.6f, 14.5f, 2, 12, 9.6f, 9.5f, 12,
            2);
        break;
      case "alert":
        c.drawCircle(12, 12, 9, p);
        line(c, 12, 7, 12, 13);
        dot(c, 12, 17);
        break;
      case "text":
        line(c, 3, 18, 9, 5, 15, 18);
        line(c, 5, 14, 13, 14);
        line(c, 16, 10, 21, 10, 21, 18);
        c.drawCircle(18.5f, 15.5f, 2.5f, p);
        break;
      case "exit":
        line(c, 12, 4, 4, 4, 4, 20, 12, 20);
        line(c, 10, 12, 21, 12);
        line(c, 16, 7, 21, 12, 16, 17);
        break;
      default:
        dot(c, 12, 12);
    }
  }
}
