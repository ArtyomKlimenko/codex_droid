package io.github.codexdroid;

/** Count Unicode code points, as the Python bridge does. A surrogate pair is one character. */
final class InputLimits {
  static final int ANSWER = 12000, FOLLOW_UP = 16000, MESSAGE = 80000, FILES = 20;

  static int length(CharSequence text) {
    return Character.codePointCount(text, 0, text.length());
  }

  static boolean tooLong(CharSequence text, int limit) {
    return text.length() > limit && length(text) > limit;
  }

  private InputLimits() {}
}
