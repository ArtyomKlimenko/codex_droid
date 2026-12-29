package io.github.codexdroid;

/** Bounded polling. Connectivity can wake a pending wait, but never resubmit a turn. */
final class WatchPolicy {
  static final int MAX_FAILURES = 28, MAX_RECONNECTS = 3;
  private int failures;

  long failure() {
    if (++failures >= MAX_FAILURES) return -1;
    return Math.min(failures * 3500L, 30000L);
  }

  boolean showOffline() {
    return failures == 2;
  }

  void success() {
    failures = 0;
  }

  static boolean staleTracking(Object value, long now) {
    return !(value instanceof Long) || now - (Long) value > 86400L;
  }
}
