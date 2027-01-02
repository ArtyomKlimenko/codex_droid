package io.github.codexdroid;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Block boundaries for mobile replies. Only a matching delimiter row starts a table. */
final class Markdown {
  private static final Pattern FENCE = Pattern.compile(" {0,3}(`{3,}|~{3,})([^`]*)");
  private static final Pattern STRUCTURE =
      Pattern.compile("(?m)^ {0,3}(?:`{3,}|~{3,})|^[ \\t]*(?:\\|[ \\t]*)?:?-+:?[ \\t]*\\|");
  private static final Pattern DIVIDER = Pattern.compile(":?-+:?");
  private static final Pattern BREAK = Pattern.compile("(?i)<br\\s*/?>");
  private static final int MAX_COLUMNS = 32;
  static final int PAGE_CHARS = 16 * 4800;

  static boolean hasStructure(CharSequence text) {
    return STRUCTURE.matcher(text).find();
  }

  static final Pattern FILE_LABEL = Pattern.compile("(?:File|Файл) · ");

  // A label can only refer to an existing card on this message. Prefer the longest
  // complete name when several files share a prefix.
  static String fileAt(String text, int start, Set<String> names) {
    String match = "";
    for (String name : names) {
      if (name.length() <= match.length() || !text.startsWith(name, start)) continue;
      int end = start + name.length();
      if (end == text.length() || Character.isWhitespace(text.charAt(end))
          || ",;:!?)]»".indexOf(text.charAt(end)) >= 0
          || text.charAt(end) == '.'
              && (end + 1 == text.length() || Character.isWhitespace(text.charAt(end + 1))))
        match = name;
    }
    return match;
  }

  interface Output {
    void prose(String text);

    void code(String language, String source);

    void table(String source, String[] alignment, List<String[]> rows);
  }

  static void render(String raw, Output out) {
    String[] lines = raw.replace("\r\n", "\n").split("\n", -1);
    // Bound the number of views in a single chat item. Keep the rest as text.
    int start = 0, i = 0, blocks = 0, previewColumns = 0;
    while (i < lines.length && blocks < 48 && previewColumns < 64) {
      Matcher opening = FENCE.matcher(lines[i]);
      if (opening.matches()) {
        prose(out, lines, start, i);
        String fence = opening.group(1);
        String language = opening.group(2).trim().split("\\s+", 2)[0];
        int first = ++i;
        while (i < lines.length && !closes(lines[i], fence)) i++;
        out.code(language, join(lines, first, i));
        blocks++;
        if (i < lines.length) i++;
        start = i;
        continue;
      }

      if (i + 1 >= lines.length || !lines[i].contains("|") || !lines[i + 1].contains("-")) {
        i++;
        continue;
      }
      String[] alignment = cells(lines[i + 1]);
      String[] header = cells(lines[i]);
      if (!validHeader(header, alignment)) {
        i++;
        continue;
      }
      prose(out, lines, start, i);
      int first = i;
      List<String[]> rows = new ArrayList<>();
      rows.add(header);
      i += 2;
      while (i < lines.length && !FENCE.matcher(lines[i]).matches()) {
        String[] row = cells(lines[i]);
        if (row.length != header.length) break;
        rows.add(row);
        i++;
      }
      out.table(join(lines, first, i), alignment, rows);
      previewColumns += header.length;
      blocks++;
      start = i;
    }
    prose(out, lines, start, lines.length);
  }

  private static boolean closes(String line, String fence) {
    String trimmed = line.trim();
    if (!trimmed.startsWith(fence)) return false;
    for (int i = fence.length(); i < trimmed.length(); i++)
      if (trimmed.charAt(i) != fence.charAt(0)) return false;
    return true;
  }

  private static boolean validHeader(String[] header, String[] alignment) {
    if (header.length == 0 || header.length != alignment.length) return false;
    for (String column : alignment) if (!DIVIDER.matcher(column).matches()) return false;
    return true;
  }

  private static String join(String[] lines, int start, int end) {
    return String.join("\n", Arrays.asList(lines).subList(start, end));
  }

  private static void prose(Output out, String[] lines, int start, int end) {
    while (start < end && lines[start].trim().isEmpty()) start++;
    while (end > start && lines[end - 1].trim().isEmpty()) end--;
    if (start < end) out.prose(join(lines, start, end));
  }

  // Optional outer pipes, escaped pipes and inline code occur together in Codex replies.
  private static String[] cells(String line) {
    String row = line.trim();
    if (!row.contains("|")) return new String[0];
    List<String> cells = new ArrayList<>();
    StringBuilder cell = new StringBuilder();
    Matcher lineBreak = BREAK.matcher(row);
    boolean separated = false;
    for (int i = 0; i < row.length(); i++) {
      char c = row.charAt(i);
      if (c == '\\' && i + 1 < row.length()) {
        char next = row.charAt(++i);
        if (next != '|') cell.append(c);
        cell.append(next);
      } else if (c == '`' && row.indexOf('`', i + 1) != -1) {
        int end = row.indexOf('`', i + 1);
        cell.append(row, i, end + 1);
        i = end;
      } else if (c == '<' && lineBreak.region(i, row.length()).lookingAt()) {
        cell.append('\n');
        i = lineBreak.end() - 1;
      } else if (c == '|') {
        separated = true;
        if (i > 0) cells.add(cell.toString().trim());
        if (cells.size() > MAX_COLUMNS) return new String[0];
        cell.setLength(0);
      } else cell.append(c);
    }
    if (cell.length() > 0) cells.add(cell.toString().trim());
    if (!separated || cells.size() > MAX_COLUMNS) return new String[0];
    return cells.toArray(new String[0]);
  }
}
