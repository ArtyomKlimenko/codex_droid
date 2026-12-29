package io.github.codexdroid;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Bridges up to 1.3 return only the localized detail text. Never mix buckets.
final class UsageSummary {
  private static final Pattern WINDOW =
      Pattern.compile(
          "^([0-9]{1,6} (?:h|d|min|ч|дн\\.|мин)|[0-9]{1,6}[hd]) · (?:осталось"
              + " )?([0-9]{1,3}(?:[.,][0-9]+)?%)(?: left)?(?:,|$)");

  static String legacy(String details) {
    StringBuilder out = new StringBuilder();
    for (String line : details.split("\n")) {
      Matcher m = WINDOW.matcher(line);
      if (!m.find()) {
        if (line.equalsIgnoreCase("codex") && out.length() == 0) continue;
        break;
      }
      if (out.length() > 0) out.append("  ·  ");
      out.append(m.group(1)).append("  ").append(m.group(2));
    }
    return out.toString();
  }
}
