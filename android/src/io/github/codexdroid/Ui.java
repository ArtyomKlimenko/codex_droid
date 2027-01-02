package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.str;

import android.app.*;
import android.content.*;
import android.content.res.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.text.*;
import android.text.method.*;
import android.text.style.*;
import android.util.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.util.*;
import java.util.regex.*;
import org.json.*;

abstract class Ui extends Activity {
  static final int WALL = 0xff101215,
      PANEL = 0xff1a1d22,
      RAISED = 0xff22262c,
      INPUT = 0xff1e2228,
      EDGE = 0xff30353c,
      TEXT = 0xfff1f3f5,
      SUB = 0xffa4acb7,
      FAINT = 0xff828b98,
      MINT = 0xff79e5be,
      GREEN = 0xff17372e,
      INK = 0xff0a271e,
      AMBER = 0xffffc986,
      RED = 0xffff988b,
      BLUE = 0xff8fc8ff,
      PURPLE = 0xffc2b0ff,
      MATCH = -1,
      WRAP = -2;
  static final int[] TINTS = {
    MINT, BLUE, PURPLE, AMBER, 0xffffa7be, 0xff93dedc, 0xffb6d881, 0xff98aefd
  };
  DroidApp app;
  Dialog sheet;
  Toast toast;
  float density;

  int dp(float n) {
    return Math.round(n * density);
  }

  int len(int n) {
    return n < 0 ? n : dp(n);
  }

  int tint(String key) {
    return TINTS[(key.hashCode() & 0x7fffffff) % TINTS.length];
  }

  int faint(int color) {
    return 0x1c000000 | (color & 0xffffff);
  }

  String value(JSONObject j, String key) {
    if (j == null || j.isNull(key)) return "";
    if ("phase".equals(key)) {
      switch (j.optString("reason")) {
        case "restarted":
          return str(R.string.restart_message);
        case "external_turn":
          return str(R.string.external_turn);
        case "check_queue":
          return str(R.string.check_queue);
      }
    }
    return j.optString(key, "");
  }

  String shortText(String s, int size) {
    if (s.length() <= size) return s;
    int end = size - 1;
    if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
    return s.substring(0, end) + "…";
  }

  @Override
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    app = (DroidApp) getApplication();
    density = getResources().getDisplayMetrics().density;
    getWindow().setStatusBarColor(WALL);
    getWindow().setNavigationBarColor(WALL);
  }

  GradientDrawable bg(int color, int radius) {
    GradientDrawable g = new GradientDrawable();
    g.setColor(color);
    g.setCornerRadius(dp(radius));
    return g;
  }

  GradientDrawable stroke(int color, int radius, int border) {
    GradientDrawable g = bg(color, radius);
    g.setStroke(Math.max(1, dp(.8f)), border);
    return g;
  }

  private static final View.AccessibilityDelegate BUTTON_ROLE =
      new View.AccessibilityDelegate() {
        @Override
        public void onInitializeAccessibilityNodeInfo(
            View host, android.view.accessibility.AccessibilityNodeInfo info) {
          super.onInitializeAccessibilityNodeInfo(host, info);
          info.setClassName(Button.class.getName());
        }
      };

  void touch(View v, int color, int r, Runnable action) {
    v.setAccessibilityDelegate(BUTTON_ROLE);
    v.setBackground(
        new RippleDrawable(ColorStateList.valueOf(0x24ffffff), bg(color, r), bg(0xffffffff, r)));
    v.setOnClickListener(x -> action.run());
    v.setFocusable(true);
  }

  void pad(View v, int l, int t, int r, int b) {
    v.setPadding(dp(l), dp(t), dp(r), dp(b));
  }

  LinearLayout box(int orient) {
    LinearLayout l = new LinearLayout(this);
    l.setOrientation(orient);
    if (orient == LinearLayout.HORIZONTAL) {
      l.setGravity(Gravity.CENTER_VERTICAL);
      l.setBaselineAligned(false);
    }
    return l;
  }

  LinearLayout row() {
    return box(LinearLayout.HORIZONTAL);
  }

  LinearLayout col() {
    return box(LinearLayout.VERTICAL);
  }

  <T extends View> T add(LinearLayout p, T child, int width, int height) {
    return add(p, child, width, height, 0);
  }

  <T extends View> T add(LinearLayout p, T child, int width, int height, float weight) {
    p.addView(child, new LinearLayout.LayoutParams(len(width), len(height), weight));
    return child;
  }

  <T extends View> T inset(T v, int l, int t, int r, int b) {
    ViewGroup.MarginLayoutParams params = (ViewGroup.MarginLayoutParams) v.getLayoutParams();
    params.setMargins(dp(l), dp(t), dp(r), dp(b));
    v.setLayoutParams(params);
    return v;
  }

  void space(LinearLayout p, int gap) {
    add(p, new Space(this), gap, gap);
  }

  void fill(LinearLayout p) {
    add(p, new Space(this), 0, 0, 1);
  }

  View line(LinearLayout p, int left) {
    View v = new View(this);
    v.setBackgroundColor(0xff292d33);
    p.addView(v, new LinearLayout.LayoutParams(MATCH, 1));
    return inset(v, left, 0, 0, 0);
  }

  TextView text(String value, float size, int color, boolean bold) {
    TextView t = new TextView(this);
    t.setText(value);
    t.setTextColor(color);
    t.setTextSize(TypedValue.COMPLEX_UNIT_SP, size);
    t.setGravity(Gravity.CENTER_VERTICAL);
    t.setIncludeFontPadding(false);
    if (bold) t.setTypeface(Typeface.create("sans-serif-medium", 0));
    t.setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE);
    t.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
    if (size >= 16) t.setLineSpacing(dp(2), 1f);
    return t;
  }

  TextView limit(TextView t, int n) {
    t.setMaxLines(n);
    t.setEllipsize(TextUtils.TruncateAt.END);
    return t;
  }

  TextView label(LinearLayout p, String value, int size, int color, boolean bold) {
    return add(p, text(value, size, color, bold), MATCH, WRAP);
  }

  TextView middle(TextView t) {
    t.setGravity(Gravity.CENTER);
    return t;
  }

  TextView pill(String value, int fg, int back, Runnable action) {
    TextView t = middle(text(value, 14, fg, true));
    t.setMinHeight(dp(48));
    pad(t, 15, 9, 15, 9);
    touch(t, back, 15, action);
    return t;
  }

  TextView primary(LinearLayout p, String name, Runnable action) {
    TextView t = pill(name, INK, MINT, action);
    t.setTextSize(16);
    t.setMinHeight(dp(50));
    return add(p, t, MATCH, WRAP);
  }

  Ink symbol(String icon, int color, int size) {
    return new Ink(this, icon, color, size);
  }

  Ink icon(String name, String hint, int color, int size, Runnable r) {
    Ink v = symbol(name, color, size);
    v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
    v.setContentDescription(hint);
    v.setTooltipText(hint);
    touch(v, Color.TRANSPARENT, 23, r);
    return v;
  }

  Ink action(LinearLayout p, String name, String hint, int color, Runnable r) {
    return add(p, icon(name, hint, color, 22, r), 48, 48);
  }

  View point(int color) {
    View v = new View(this);
    v.setBackground(bg(color, 10));
    return v;
  }

  EditText input(String hint, int size, boolean multiline) {
    EditText t = new EditText(this);
    t.setTextColor(TEXT);
    t.setTextSize(size);
    t.setHint(hint);
    t.setHintTextColor(FAINT);
    t.setSingleLine(!multiline);
    t.setGravity(Gravity.CENTER_VERTICAL);
    t.setBackground(null);
    pad(t, 0, 5, 0, 5);
    if (multiline) {
      // Font padding around a scrolled layout exposes fragments of adjacent lines.
      t.setIncludeFontPadding(false);
      t.setInputType(
          InputType.TYPE_CLASS_TEXT
              | InputType.TYPE_TEXT_FLAG_MULTI_LINE
              | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
      t.setMinLines(1);
      t.setMaxLines(5);
      t.setVerticalScrollBarEnabled(true);
      t.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
    } else t.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
    return t;
  }

  void keyboard(View v) {
    v.requestFocus();
    v.post(() -> getSystemService(InputMethodManager.class).showSoftInput(v, 0));
  }

  void hideKeyboard() {
    View focus = getCurrentFocus();
    if (focus != null)
      getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0);
  }

  void hint(String value) {
    if (toast != null) toast.cancel();
    toast =
        Toast.makeText(this, value, value.length() > 55 ? Toast.LENGTH_LONG : Toast.LENGTH_SHORT);
    toast.show();
  }

  void copy(String value) {
    getSystemService(android.content.ClipboardManager.class)
        .setPrimaryClip(ClipData.newPlainText("Codex", value));
    hint(str(R.string.copied));
  }

  ListView list() {
    ListView list = new ListView(this);
    list.setDividerHeight(0);
    list.setDivider(null);
    list.setSelector(new ColorDrawable(0x10ffffff));
    list.setCacheColorHint(Color.TRANSPARENT);
    list.setClipToPadding(false);
    list.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
    list.setFastScrollEnabled(false);
    return list;
  }

  LinearLayout scroll(LinearLayout parent) {
    ScrollView s = new ScrollView(this);
    s.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
    s.setFillViewport(true);
    add(parent, s, MATCH, 0, 1);
    LinearLayout l = col();
    s.addView(l, new ScrollView.LayoutParams(MATCH, WRAP));
    return l;
  }

  LinearLayout bar(LinearLayout parent, String title, boolean back, Runnable reload) {
    LinearLayout line = add(parent, row(), MATCH, 62);
    pad(line, back ? 5 : 18, 0, 8, 0);
    if (back) action(line, "back", str(R.string.back), TEXT, this::onBackPressed);
    TextView t = add(line, limit(text(title, back ? 19 : 25, TEXT, true), 1), 0, MATCH, 1);
    t.setLetterSpacing(-.025f);
    if (reload != null) action(line, "refresh", str(R.string.refresh), SUB, reload);
    return line;
  }

  TextView section(LinearLayout p, String title) {
    TextView t = label(p, title, 13, SUB, true);
    pad(t, 4, 22, 4, 10);
    return t;
  }

  LinearLayout card(LinearLayout p) {
    LinearLayout c = add(p, col(), MATCH, WRAP);
    c.setBackground(bg(PANEL, 19));
    return c;
  }

  LinearLayout option(
      LinearLayout parent,
      String glyph,
      int accent,
      String title,
      String subtitle,
      Runnable action) {
    LinearLayout l = add(parent, row(), MATCH, WRAP);
    pad(l, 14, 12, 12, 12);
    l.setMinimumHeight(dp(56));
    if (!glyph.isEmpty()) {
      Ink icon = add(l, symbol(glyph, accent, 20), 34, 34);
      icon.setBackground(bg(faint(accent), 11));
      space(l, 12);
    }
    LinearLayout c = add(l, col(), 0, WRAP, 1);
    label(c, title, 15, accent == RED ? RED : TEXT, true);
    if (!subtitle.isEmpty()) {
      space(c, 4);
      label(c, subtitle, 13, SUB, false);
    }
    if (action != null) {
      space(l, 8);
      add(l, symbol("next", FAINT, 17), 18, 22);
      touch(l, 0, 15, action);
    }
    return l;
  }

  void empty(LinearLayout p, String glyph, String title, String desc) {
    LinearLayout c = add(p, col(), MATCH, WRAP);
    c.setGravity(Gravity.CENTER_HORIZONTAL);
    pad(c, 22, 38, 22, 25);
    Ink ico = add(c, symbol(glyph, MINT, 29), 56, 56);
    ico.setBackground(bg(GREEN, 18));
    space(c, 18);
    middle(label(c, title, 18, TEXT, true));
    space(c, 9);
    middle(label(c, desc, 14, SUB, false));
  }

  void closeSheet() {
    if (sheet != null) {
      Dialog old = sheet;
      sheet = null;
      old.dismiss();
    }
  }

  LinearLayout viewer(String title) {
    closeSheet();
    hideKeyboard();
    Dialog dialog = new Dialog(this, android.R.style.Theme_Material_NoActionBar);
    sheet = dialog;
    LinearLayout root = col();
    root.setBackgroundColor(WALL);
    LinearLayout header = add(root, row(), MATCH, 52);
    pad(header, 14, 0, 6, 0);
    add(header, limit(text(title, 17, TEXT, true), 1), 0, WRAP, 1);
    action(header, "x", str(R.string.close), SUB, this::closeSheet);
    dialog.setContentView(root);
    dialog.setOnDismissListener(
        d -> {
          if (sheet == d) sheet = null;
        });
    dialog.show();
    return root;
  }

  LinearLayout sheet(String title) {
    closeSheet();
    hideKeyboard();
    Dialog dialog = new Dialog(this, android.R.style.Theme_Material_Dialog_NoActionBar);
    sheet = dialog;
    Window w = dialog.getWindow();
    w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
    w.setGravity(Gravity.BOTTOM);
    w.setDimAmount(.6f);
    w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    LinearLayout root =
        new LinearLayout(this) {
          @Override
          protected void onMeasure(int ws, int hs) {
            int height = getResources().getDisplayMetrics().heightPixels;
            int max = Math.min(MeasureSpec.getSize(hs), (int) (height * .89));
            super.onMeasure(ws, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
          }
        };
    root.setOrientation(LinearLayout.VERTICAL);
    root.setBackground(bg(PANEL, 25));
    pad(root, 12, 6, 12, 12);
    LinearLayout heading = add(root, row(), MATCH, WRAP);
    pad(heading, 9, 5, 0, 5);
    add(heading, text(title, 19, TEXT, true), 0, WRAP, 1);
    action(heading, "x", str(R.string.close), SUB, this::closeSheet);
    ScrollView sc = add(root, new ScrollView(this), MATCH, WRAP);
    LinearLayout sheetItems = col();
    sc.addView(sheetItems, new ScrollView.LayoutParams(MATCH, WRAP));
    dialog.setContentView(root);
    dialog.setCanceledOnTouchOutside(true);
    dialog.setOnDismissListener(
        d -> {
          if (sheet == d) sheet = null;
        });
    dialog.show();
    w.setLayout(MATCH, WRAP);
    return sheetItems;
  }

  TextView description(LinearLayout p, String body) {
    TextView t = label(p, body, 14, SUB, false);
    t.setLineSpacing(dp(2), 1.03f);
    pad(t, 9, 2, 9, 13);
    return t;
  }

  void choice(LinearLayout p, String title, String subtitle, boolean selected, Runnable callback) {
    LinearLayout l = add(p, row(), MATCH, WRAP);
    l.setMinimumHeight(dp(50));
    pad(l, 12, 10, 12, 10);
    LinearLayout c = add(l, col(), 0, WRAP, 1);
    label(c, title, 15, selected ? MINT : TEXT, true);
    if (!subtitle.isEmpty()) {
      space(c, 3);
      label(c, subtitle, 13, SUB, false);
    }
    if (selected) {
      space(l, 8);
      add(l, symbol("check", MINT, 21), 22, 24);
    }
    touch(l, selected ? GREEN : 0, 13, callback);
  }

  static String modelName(String raw) {
    if (raw.isEmpty() || raw.equals("Codex") || raw.equals("null")) return str(R.string.auto);
    String s = raw.replaceFirst("^(?:openai/)?[Gg][Pp][Tt][- ]?", "");
    int n = s.indexOf('-');
    if (n >= 0 && n + 1 < s.length())
      s =
          s.substring(0, n)
              + " "
              + s.substring(n + 1, n + 2).toUpperCase(Locale.ROOT)
              + s.substring(n + 2).replace('-', ' ');
    return s;
  }

  static String effortName(String key) {
    switch (key) {
      case "minimal":
        return "Minimal";
      case "none":
        return "Off";
      case "low":
        return "Low";
      case "medium":
        return "Medium";
      case "high":
        return "High";
      case "xhigh":
        return "XHigh";
      case "max":
        return "Max";
      case "ultra":
        return "Ultra";
      default:
        return key.isEmpty() || key.equals("null") ? str(R.string.auto) : key;
    }
  }

  static String age(long stamp) {
    if (stamp <= 0) return "";
    long delta = Math.max(0, System.currentTimeMillis() / 1000 - stamp);
    if (delta < 60) return str(R.string.now);
    if (delta < 3600) return delta / 60 + str(R.string.minutes_abbr);
    if (delta < 86400) return delta / 3600 + str(R.string.hours_abbr);
    if (delta < 7 * 86400) return delta / 86400 + str(R.string.days_abbr);
    return new java.text.SimpleDateFormat("d MMM", DroidApp.locale())
        .format(new Date(stamp * 1000));
  }

  static String timeLength(long seconds) {
    seconds = Math.max(0, seconds);
    return seconds < 3600
        ? String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
        : String.format(
            Locale.ROOT, "%d:%02d:%02d", seconds / 3600, (seconds / 60) % 60, seconds % 60);
  }

  static String bytes(long size) {
    if (size < 0) return str(R.string.file);
    if (size >= 1048576)
      return String.format(Locale.ROOT, str(R.string.megabyte_size), size / 1048576.0);
    return Math.max(1, size / 1024) + str(R.string.kilobytes);
  }

  static final Pattern STYLE =
      Pattern.compile(
          "(?m)^#{1,6} ([^\\n]+)|\\*\\*([^*\\n]{1,800})\\*\\*|`([^`\\n]{1,400})`"
              + "|^[-*+] \\[([ xX])\\] |(^[-*+] )|^> (.+)$");

  CharSequence format(String raw) {
    if (raw.length() > 9000) return webLinks(new SpannableStringBuilder(raw), true);
    SpannableStringBuilder s = new SpannableStringBuilder();
    Matcher m = STYLE.matcher(raw);
    int pos = 0;
    while (m.find()) {
      s.append(raw, pos, m.start());
      int start = s.length();
      if (m.group(1) != null || m.group(2) != null) {
        s.append(m.group(1) != null ? m.group(1) : m.group(2));
        span(s, new StyleSpan(Typeface.BOLD), start);
        if (m.group(1) != null) span(s, new RelativeSizeSpan(1.12f), start);
      } else if (m.group(3) != null) {
        s.append(m.group(3));
        span(s, new TypefaceSpan("monospace"), start);
        span(s, new ForegroundColorSpan(MINT), start);
      } else if (m.group(4) != null) {
        boolean checked = !m.group(4).equals(" ");
        s.append(checked ? "☑  " : "☐  ");
        span(s, new ForegroundColorSpan(checked ? MINT : SUB), start);
      } else if (m.group(5) != null) {
        s.append("• ");
      } else if (m.group(6) != null) {
        s.append(m.group(6));
        span(s, new QuoteSpan(MINT, dp(2), dp(10)), start);
        span(s, new ForegroundColorSpan(SUB), start);
      }
      pos = m.end();
    }
    s.append(raw, pos, raw.length());
    return webLinks(s, true);
  }

  CharSequence webLinks(SpannableStringBuilder text, boolean markdown) {
    List<WebLink> links = WebLink.find(text.toString(), markdown);
    for (int i = links.size() - 1; i >= 0; i--) {
      WebLink link = links.get(i);
      if (link.labelStart != link.start) {
        text.delete(link.labelEnd, link.end);
        text.delete(link.start, link.labelStart);
      }
      text.setSpan(
          new URLSpan(link.url) {
            @Override
            public void onClick(View widget) {
              try {
                startActivity(
                    new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(getURL()).normalizeScheme())
                        .addCategory(Intent.CATEGORY_BROWSABLE));
              } catch (ActivityNotFoundException | SecurityException e) {
                hint(str(R.string.cannot_open_link_in_a));
              }
            }
          },
          link.start,
          link.start + link.labelEnd - link.labelStart,
          Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
    return text;
  }

  // TextView's selectable movement method must keep handling drags and long presses.
  // Dispatch a link once, only for a short tap that starts and ends on the same span.
  void selectable(TextView view, CharSequence text) {
    view.setTextIsSelectable(true);
    view.setLinksClickable(false);
    view.setLinkTextColor(BLUE);
    view.setText(text, TextView.BufferType.SPANNABLE);
    view.setOnTouchListener(null);
    if (!(text instanceof Spanned)
        || ((Spanned) text).getSpans(0, text.length(), ClickableSpan.class).length == 0) return;
    GestureDetector taps =
        new GestureDetector(
            this,
            new GestureDetector.SimpleOnGestureListener() {
              ClickableSpan down;

              @Override
              public boolean onDown(MotionEvent e) {
                down = view.hasSelection() ? null : linkAt(view, e);
                return down != null;
              }

              @Override
              public boolean onSingleTapUp(MotionEvent e) {
                if (down == null || down != linkAt(view, e)) return false;
                down.onClick(view);
                return true;
              }
            });
    view.setOnTouchListener(
        (v, event) -> {
          taps.onTouchEvent(event);
          return false;
        });
  }

  private static ClickableSpan linkAt(TextView view, MotionEvent e) {
    Layout layout = view.getLayout();
    float x = e.getX() - view.getTotalPaddingLeft() + view.getScrollX();
    int y = (int) e.getY() - view.getTotalPaddingTop() + view.getScrollY();
    if (layout == null || y < 0 || y >= layout.getHeight()) return null;
    int line = layout.getLineForVertical(y);
    if (x < layout.getLineLeft(line) || x >= layout.getLineRight(line)) return null;
    int offset = layout.getOffsetForHorizontal(line, x);
    ClickableSpan[] links = ((Spanned) view.getText()).getSpans(offset, offset, ClickableSpan.class);
    return links.length == 1 ? links[0] : null;
  }

  void span(SpannableStringBuilder s, Object span, int start) {
    if (s.length() > start) s.setSpan(span, start, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
  }
}
