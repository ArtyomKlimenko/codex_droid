package io.github.codexdroid;

/** Disk and network can finish in either order. Only network success supersedes a saved page. */
final class HistoryState {
  private int request, generation;
  private boolean fresh;
  boolean loading, saved, earlier, expired;
  String error = "";

  int begin(int auth, boolean prepend) {
    generation = auth;
    loading = true;
    earlier = prepend;
    expired = fresh = false;
    error = "";
    return ++request;
  }

  private boolean matches(int id, int auth) {
    return id == request && auth == generation;
  }

  boolean cache(int id, int auth) {
    if (!matches(id, auth) || fresh || earlier) return false;
    saved = true;
    return true;
  }

  boolean success(int id, int auth) {
    if (!matches(id, auth)) return false;
    loading = saved = earlier = expired = false;
    error = "";
    fresh = true;
    return true;
  }

  boolean fail(int id, int auth, String message, boolean invalidCursor) {
    if (!matches(id, auth)) return false;
    loading = false;
    expired = earlier && invalidCursor;
    error = message;
    return true;
  }

  // Never remove an actual history item. Only retire the local, unsaved copy of this request.
  static boolean represented(
      String request, String turn, String current, String recorded, boolean legacyMatch) {
    if (request.isEmpty() || !request.equals(current)) return false;
    if (!turn.isEmpty() || !recorded.isEmpty()) return !turn.isEmpty() && turn.equals(recorded);
    return legacyMatch;
  }
}
