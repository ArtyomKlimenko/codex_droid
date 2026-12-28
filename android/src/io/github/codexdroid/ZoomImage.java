package io.github.codexdroid;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;

/** Pan and zoom the existing bounded preview without decoding the original on the phone. */
final class ZoomImage extends ImageView {
  private final Matrix transform = new Matrix();
  private final ScaleGestureDetector pinch;
  private final GestureDetector gestures;
  private float zoom = 1, dx, dy;

  ZoomImage(Context context) {
    super(context);
    setScaleType(ScaleType.MATRIX);
    pinch =
        new ScaleGestureDetector(
            context,
            new ScaleGestureDetector.SimpleOnScaleGestureListener() {
              @Override
              public boolean onScale(ScaleGestureDetector detector) {
                scale(zoom * detector.getScaleFactor(), detector.getFocusX(), detector.getFocusY());
                return true;
              }
            });
    pinch.setQuickScaleEnabled(false);
    gestures =
        new GestureDetector(
            context,
            new GestureDetector.SimpleOnGestureListener() {
              @Override
              public boolean onDown(MotionEvent e) {
                return true;
              }

              @Override
              public boolean onDoubleTap(MotionEvent e) {
                toggle(e.getX(), e.getY());
                return true;
              }

              @Override
              public boolean onScroll(MotionEvent down, MotionEvent e, float x, float y) {
                if (!pinch.isInProgress()) {
                  dx -= x;
                  dy -= y;
                  update();
                }
                return true;
              }
            });
  }

  @Override
  public boolean onTouchEvent(MotionEvent event) {
    pinch.onTouchEvent(event);
    gestures.onTouchEvent(event);
    return true;
  }

  @Override
  protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
    super.onSizeChanged(width, height, oldWidth, oldHeight);
    scale(1, width / 2f, height / 2f);
  }

  @Override
  public void setImageBitmap(Bitmap bitmap) {
    super.setImageBitmap(bitmap);
    update();
  }

  void toggle(float x, float y) {
    scale(zoom > 1 ? 1 : 2.5f, x, y);
  }

  private void scale(float target, float x, float y) {
    float next = Math.max(1, Math.min(6, target));
    float ratio = next / zoom;
    dx = dx * ratio + (x - getWidth() / 2f) * (1 - ratio);
    dy = dy * ratio + (y - getHeight() / 2f) * (1 - ratio);
    zoom = next;
    update();
  }

  private void update() {
    Drawable image = getDrawable();
    if (image == null || getWidth() == 0 || getHeight() == 0) return;
    float w = image.getIntrinsicWidth(), h = image.getIntrinsicHeight();
    float factor = zoom * Math.min(getWidth() / w, getHeight() / h);
    float left = (getWidth() - w * factor) / 2f;
    float top = (getHeight() - h * factor) / 2f;
    dx = left >= 0 ? 0 : Math.max(left, Math.min(-left, dx));
    dy = top >= 0 ? 0 : Math.max(top, Math.min(-top, dy));
    transform.setScale(factor, factor);
    transform.postTranslate(left + dx, top + dy);
    setImageMatrix(transform);
  }
}
