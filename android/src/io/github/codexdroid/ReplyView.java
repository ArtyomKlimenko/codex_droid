package io.github.codexdroid;

import static io.github.codexdroid.DroidApp.str;
import static io.github.codexdroid.Ui.*;

import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ClickableSpan;
import android.view.View;
import android.widget.*;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;

/** A reply can contain prose, tables and preformatted sections in any order. */
final class ReplyView extends LinearLayout implements Markdown.Output {
  private final Ui ui;
  private final int size;
  private Map<String, View> cards = Collections.emptyMap();

  ReplyView(Ui ui, int size) {
    super(ui);
    this.ui = ui;
    this.size = size;
    setOrientation(VERTICAL);
  }

  void bind(String raw, boolean personal) {
    bind(raw, personal, Collections.emptyMap());
  }

  void bind(String raw, boolean personal, Map<String, View> fileCards) {
    cards = fileCards;
    removeAllViews();
    ui.pad(this, 0, 3, personal ? 4 : 0, 0);
    if (personal) paragraph(ui.webLinks(new SpannableStringBuilder(raw), false));
    else Markdown.render(raw, this);
  }

  private void gap() {
    if (getChildCount() != 0) ui.space(this, 12);
  }

  private void paragraph(CharSequence text) {
    gap();
    TextView body = ui.label(this, "", size, TEXT, false);
    body.setLineSpacing(ui.dp(2.6f), 1.04f);
    if (!cards.isEmpty()) {
      SpannableStringBuilder linked = new SpannableStringBuilder(text);
      String plain = text.toString();
      Matcher labels = Markdown.FILE_LABEL.matcher(plain);
      while (labels.find()) {
        String name = Markdown.fileAt(plain, labels.end(), cards.keySet());
        View card = cards.get(name);
        int end = labels.end() + name.length();
        if (card == null || linked.getSpans(labels.start(), end, ClickableSpan.class).length != 0)
          continue;
        linked.setSpan(
            new ClickableSpan() {
              @Override
              public void onClick(View widget) {
                if (card.isAttachedToWindow()) card.performClick();
              }
            },
            labels.start(),
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
      }
      text = linked;
    }
    ui.selectable(body, text);
  }

  @Override
  public void prose(String text) {
    paragraph(ui.format(text));
  }

  @Override
  public void code(String language, String source) {
    gap();
    LinearLayout box = ui.add(this, ui.col(), MATCH, WRAP);
    box.setBackground(ui.bg(PANEL, 13));
    LinearLayout tools = ui.add(box, ui.row(), MATCH, 48);
    ui.pad(tools, 12, 0, 0, 0);
    CharSequence formatted = TextBar.style(source, false);
    String title =
        !language.isEmpty()
            ? language
            : str(formatted instanceof Spanned ? R.string.text_chart : R.string.code_block);
    ui.add(tools, ui.limit(ui.text(title, 13, SUB, true), 1), 0, WRAP, 1);
    ui.action(tools, "copy", str(R.string.copy_code), SUB, () -> ui.copy(source));

    int end = 0;
    for (int i = 0; i < 12; i++) {
      int newline = source.indexOf('\n', end);
      if (newline < 0) {
        end = source.length();
        break;
      }
      end = newline + 1;
    }
    boolean longBlock = end < source.length();
    codeText(box, longBlock ? formatted.subSequence(0, end - 1) : formatted);
    if (longBlock) {
      ui.add(
          box,
          ui.pill(
              str(R.string.show_full_code),
              MINT,
              0,
              () -> {
                LinearLayout root = ui.viewer(title);
                codeText(ui.scroll(root), formatted);
                ui.add(
                    root,
                    ui.pill(str(R.string.copy_code), MINT, PANEL, () -> ui.copy(source)),
                    MATCH,
                    48);
              }),
          MATCH,
          48);
    }
  }

  private void codeText(LinearLayout parent, CharSequence source) {
    HorizontalScrollView scroll = ui.add(parent, new HorizontalScrollView(ui), MATCH, WRAP);
    scroll.setOverScrollMode(OVER_SCROLL_IF_CONTENT_SCROLLS);
    scroll.setScrollbarFadingEnabled(false);
    scroll.setScrollBarSize(ui.dp(2));
    TextView code = ui.text("", Math.max(13, size - 2), 0xffcdebe1, false);
    code.setText(source);
    code.setTypeface(Typeface.MONOSPACE);
    code.setTextIsSelectable(true);
    code.setLineSpacing(ui.dp(3), 1f);
    code.setTextDirection(TEXT_DIRECTION_LTR);
    ui.pad(code, 12, 2, 12, 14);
    scroll.addView(code, WRAP, WRAP);
  }

  @Override
  public void table(String source, String[] alignment, List<String[]> rows) {
    gap();
    LinearLayout box = ui.add(this, ui.col(), MATCH, WRAP);
    box.setBackground(ui.bg(PANEL, 13));
    box.setClipToOutline(true);
    ReplyTable preview = new ReplyTable(ui, size, rows, alignment, null);
    ui.add(box, preview, MATCH, WRAP);
    LinearLayout tools = ui.add(box, ui.row(), MATCH, WRAP);
    int count = rows.size() - 1;
    String label = ui.getString(R.string.expand_table, count, alignment.length);
    TextView expand = ui.add(tools, ui.text(label, 13, MINT, true), 0, WRAP, 1);
    expand.setMinHeight(ui.dp(48));
    ui.pad(expand, 10, 0, 8, 0);
    ui.touch(
        expand,
        0,
        8,
        () -> {
          LinearLayout root =
              ui.viewer(ui.getString(R.string.table_dimensions, count, alignment.length));
          ReplyTable table = new ReplyTable(ui, size, rows, alignment, preview);
          ui.add(root, table, MATCH, 0, 1);
          LinearLayout actions = ui.add(root, ui.row(), MATCH, 48);
          actions.setBackgroundColor(PANEL);
          ui.add(
              actions,
              ui.pill(str(R.string.copy_table), MINT, 0, () -> ui.copy(source)),
              0,
              MATCH,
              1);
          table.navigation(actions);
        });
    preview.navigation(tools);
    ui.action(tools, "copy", str(R.string.copy_table), SUB, () -> ui.copy(source));
  }
}
