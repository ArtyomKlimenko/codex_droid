package io.github.codexdroid;

import static io.github.codexdroid.DroidApp.str;
import static io.github.codexdroid.Ui.*;

import android.text.Layout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import java.util.List;

/** Scroll the columns together. Keep the labels and, in the reader, the header visible. */
final class ReplyTable extends HorizontalScrollView {
  private static final int PREVIEW_ROWS = 6;
  private final Ui ui;
  private final int size;
  private final List<String[]> rows;
  private final int[] alignment, widths, pageForColumn;
  private final LinearLayout grid;
  private final ListView list;
  private final Rows bodyRows = new Rows();
  private Ink previous, next;
  private int viewport, pageWidth, pages, column;
  private boolean flung, resizing;
  private int anchorRow, anchorTop;
  private boolean atEnd, restoreRow;
  private final Runnable restore = () -> restorePosition();

  ReplyTable(Ui ui, int fontSize, List<String[]> rows, String[] dividers, ReplyTable preview) {
    super(ui);
    this.ui = ui;
    this.rows = rows;
    size = Math.max(13, fontSize - 1);
    widths = new int[dividers.length];
    alignment = new int[dividers.length];
    pageForColumn = new int[dividers.length];
    for (int i = 0; i < dividers.length; i++) {
      String divider = dividers[i];
      if (!divider.endsWith(":")) alignment[i] = Gravity.LEFT;
      else alignment[i] = divider.startsWith(":") ? Gravity.CENTER_HORIZONTAL : Gravity.RIGHT;
    }
    setLayoutDirection(LAYOUT_DIRECTION_LTR);
    setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
    setScrollbarFadingEnabled(false);
    setScrollBarSize(ui.dp(2));
    setScrollBarStyle(SCROLLBARS_INSIDE_INSET);
    grid = ui.col();
    addView(grid, WRAP, preview == null ? WRAP : MATCH);
    list = preview == null ? null : ui.list();
    if (preview != null) column = preview.column;
  }

  private CharSequence display(int row, int column) {
    return TextBar.style(ui.format(rows.get(row)[column]), true);
  }

  private void measureColumns() {
    // Limit measurement work even when a reply contains hundreds of rows.
    TextView title = ui.text("", size, TEXT, true);
    TextView body = ui.text("", size, TEXT, false);
    for (int column = 0; column < widths.length; column++) {
      int max = column == 0 && widths.length > 1 ? viewport * 2 / 5 : ui.dp(210);
      if (column > 0) max = Math.min(max, viewport - widths[0]);
      int width = ui.dp(58);
      for (int i = 0; i < Math.min(rows.size(), 20) && width < max; i++) {
        TextView sample = i == 0 ? title : body;
        float textWidth = Layout.getDesiredWidth(display(i, column), sample.getPaint());
        width = Math.max(width, (int) Math.ceil(textWidth) + ui.dp(18));
      }
      widths[column] = Math.min(width, max);
    }
    // Fit whole columns between stops. A clipped leading digit can change the value.
    pageWidth = viewport - widths[0];
    pages = 0;
    int start = 1;
    while (start < widths.length) {
      int end = start, spare = pageWidth;
      while (end < widths.length && widths[end] <= spare) spare -= widths[end++];
      for (int i = start; i < end; i++) {
        pageForColumn[i] = pages;
        int extra = spare / (end - i);
        widths[i] += extra;
        spare -= extra;
      }
      pages++;
      start = end;
    }
    if (widths.length == 1) widths[0] = viewport;
  }

  void navigation(LinearLayout tools) {
    previous = ui.action(tools, "next", str(R.string.previous_columns), MINT, () -> move(-1));
    previous.setRotation(180);
    next = ui.action(tools, "next", str(R.string.next_columns), MINT, () -> move(1));
  }

  private void updateNavigation() {
    if (previous == null || next == null) return;
    previous.setEnabled(getScrollX() > 0);
    next.setEnabled(getScrollX() < (pages - 1) * pageWidth);
    previous.setAlpha(previous.isEnabled() ? 1f : .32f);
    next.setAlpha(next.isEnabled() ? 1f : .32f);
  }

  private void move(int direction) {
    if (pages <= 1) return;
    float position = (float) getScrollX() / pageWidth;
    int page = Math.round(position);
    if (direction > 0) page = (int) Math.floor(position) + 1;
    if (direction < 0) page = (int) Math.ceil(position) - 1;
    smoothScrollTo(Math.max(0, Math.min(pages - 1, page)) * pageWidth, 0);
  }

  @Override
  public void fling(int velocity) {
    flung = true;
    move(Integer.signum(velocity));
  }

  @Override
  public boolean onTouchEvent(MotionEvent event) {
    flung = false;
    boolean result = super.onTouchEvent(event);
    int action = event.getActionMasked();
    if (!flung && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)) move(0);
    return result;
  }

  @Override
  protected void onMeasure(int widthSpec, int heightSpec) {
    int width = MeasureSpec.getSize(widthSpec);
    if (viewport != width && width > 0) {
      // Android can run several measure passes before committing one rotation.
      // Capture the original viewport once, while the old row heights are valid.
      if (list != null && !restoreRow && list.getChildCount() != 0) {
        anchorRow = Math.max(0, list.getFirstVisiblePosition());
        anchorTop = list.getChildAt(0).getTop() - list.getPaddingTop();
        atEnd = (anchorRow > 0 || anchorTop < 0) && !list.canScrollVertically(1);
        restoreRow = true;
      }
      resizing = true;
      viewport = width;
      measureColumns();
      // The toolbar may already have been measured by the weighted vertical parent.
      post(
          () -> {
            int visibility = pages > 1 ? VISIBLE : GONE;
            if (previous != null) previous.setVisibility(visibility);
            if (next != null) next.setVisibility(visibility);
          });
      if (grid.getChildCount() == 0) ui.add(grid, row(0, null), WRAP, WRAP);
      else row(0, (LinearLayout) grid.getChildAt(0));
      if (list == null) {
        for (int i = 1; i < rows.size() && i <= PREVIEW_ROWS; i++) {
          if (grid.getChildCount() <= i) ui.add(grid, row(i, null), MATCH, WRAP);
          else row(i, (LinearLayout) grid.getChildAt(i));
        }
      } else if (list.getAdapter() == null) {
        ui.add(grid, list, MATCH, 0, 1);
        list.setAdapter(bodyRows);
      } else bodyRows.notifyDataSetChanged();
    }
    super.onMeasure(widthSpec, heightSpec);
  }

  @Override
  protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
    super.onLayout(changed, left, top, right, bottom);
    if (resizing) {
      scrollTo(pageForColumn[column] * pageWidth, 0);
      updateNavigation();
      resizing = false;
      if (restoreRow) {
        removeCallbacks(restore);
        postOnAnimation(restore);
      }
    }
  }

  private void restorePosition() {
    if (list == null || !restoreRow || !isAttachedToWindow()) return;
    if (resizing || isLayoutRequested()) {
      postOnAnimation(restore);
      return;
    }
    restoreRow = false;
    if (atEnd) list.setSelectionFromTop(list.getCount() - 1, list.getHeight() - 1);
    else list.setSelectionFromTop(anchorRow, anchorTop);
  }

  private LinearLayout row(int index, LinearLayout recycled) {
    boolean header = index == 0;
    int background = header ? 0xff233a36 : index % 2 == 0 ? 0xff20252b : PANEL;
    LinearLayout line = recycled == null ? ui.row() : recycled;
    line.setBackgroundColor(background);
    for (int i = 0; i < widths.length; i++) {
      TextView cell = (TextView) line.getChildAt(i);
      if (cell == null) {
        cell = ui.text("", size, header ? MINT : TEXT, header);
        ui.pad(cell, 8, 9, 8, 9);
        cell.setGravity(Gravity.CENTER_VERTICAL | alignment[i]);
        cell.setAccessibilityHeading(header);
        cell.setTextIsSelectable(true);
        cell.setLinkTextColor(BLUE);
        line.addView(cell, new LinearLayout.LayoutParams(widths[i], MATCH));
      } else if (cell.getLayoutParams().width != widths[i]) {
        ViewGroup.LayoutParams params = cell.getLayoutParams();
        params.width = widths[i];
        cell.setLayoutParams(params);
      }
      cell.setText(display(index, i), TextView.BufferType.SPANNABLE);
      if (i == 0) {
        cell.setTranslationZ(1);
        cell.setBackgroundColor(background);
      }
    }
    pinLabel(line, getScrollX());
    return line;
  }

  private void pinLabel(ViewGroup line, int x) {
    line.getChildAt(0).setTranslationX(x);
    // Keep cells covered by the pinned label out of selection and accessibility.
    int edge = 0;
    for (int i = 1; i < widths.length; i++) {
      edge += widths[i];
      line.getChildAt(i).setVisibility(edge <= x ? INVISIBLE : VISIBLE);
    }
  }

  @Override
  protected void onScrollChanged(int x, int y, int oldX, int oldY) {
    super.onScrollChanged(x, y, oldX, oldY);
    if (!resizing && pages > 1 && x % pageWidth == 0) {
      // When the reader fits an extra column, keep the right edge of the last page.
      column = x / pageWidth == pages - 1 ? widths.length - 1 : 1;
      while (column + 1 < widths.length && pageForColumn[column] < x / pageWidth) column++;
    }
    updateNavigation();
    for (int i = 0; i < grid.getChildCount(); i++) {
      ViewGroup line = (ViewGroup) grid.getChildAt(i);
      if (line != list) pinLabel(line, x);
    }
    if (list != null) {
      for (int i = 0; i < list.getChildCount(); i++) pinLabel((ViewGroup) list.getChildAt(i), x);
    }
  }

  private final class Rows extends BaseAdapter {
    public int getCount() {
      return rows.size() - 1;
    }

    public String[] getItem(int i) {
      return rows.get(i + 1);
    }

    public long getItemId(int i) {
      return i;
    }

    public View getView(int i, View old, ViewGroup parent) {
      return row(i + 1, (LinearLayout) old);
    }
  }
}
