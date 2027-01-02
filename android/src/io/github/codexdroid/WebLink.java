package io.github.codexdroid;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Offsets into the displayed prose, independent of Android's text selection machinery. */
final class WebLink {
  private static final Pattern START =
      Pattern.compile("(?i)(?<![\\p{L}\\p{N}_@])(?:https?://|www\\.)");

  final int start, labelStart, labelEnd, end;
  final String url;

  private WebLink(int start, int labelStart, int labelEnd, int end, String url) {
    this.start = start;
    this.labelStart = labelStart;
    this.labelEnd = labelEnd;
    this.end = end;
    this.url = url;
  }

  static List<WebLink> find(String text, boolean markdown) {
    List<WebLink> links = new ArrayList<>();
    Matcher matcher = START.matcher(text);
    int from = 0;
    while (matcher.find(from)) {
      int start = matcher.start(), end = matcher.end(), depth = 0;
      while (end < text.length()) {
        char c = text.charAt(end);
        if (Character.isWhitespace(c) || Character.isSpaceChar(c) || "<>\"‘’“”«»`".indexOf(c) >= 0)
          break;
        if (c == ']' && text.startsWith("](", end)) break;
        if (c == '(') depth++;
        if (c == ')' && depth-- == 0) break;
        end++;
      }
      from = end;
      // A URL used as a Markdown label is not a second destination.
      if (markdown && text.startsWith("](", end) && START.matcher(text).region(end + 2, text.length()).lookingAt())
        continue;
      int label = -1;
      if (markdown && start >= 3 && text.startsWith("](", start - 2) && text.startsWith(")", end)) {
        for (int i = start - 3; i >= Math.max(0, start - 243); i--) {
          char c = text.charAt(i);
          if (c == '\n' || c == ']') break;
          if (c == '[') {
            if (i < start - 3 && (links.isEmpty() || i >= links.get(links.size() - 1).end)) label = i;
            break;
          }
        }
      }
      if (label < 0)
        while (end > matcher.end() && ".,;:!?…'".indexOf(text.charAt(end - 1)) >= 0) end--;
      if (end <= matcher.end() || end - start > 8192) continue;
      String url = text.substring(start, end);
      if (url.regionMatches(true, 0, "www.", 0, 4)) url = "https://" + url;
      try {
        URI target = URI.create(url);
        String authority = target.getRawAuthority();
        if (authority == null || authority.startsWith(":") || authority.contains("@")) continue;
      } catch (IllegalArgumentException invalid) {
        continue;
      }
      if (label >= 0) links.add(new WebLink(label, label + 1, start - 2, end + 1, url));
      else links.add(new WebLink(start, start, end, end, url));
    }
    return links;
  }
}
