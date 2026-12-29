package io.github.codexdroid;

/** Draft addresses are scoped to a folder, a submitted job, or a confirmed thread. */
final class DraftStore {
  interface Cache {
    String read(String key) throws Exception;

    void write(String key, String body) throws Exception;
  }

  static String key(String chat, String job, String folder) {
    if (!chat.isEmpty()) return "draft." + chat;
    return job.isEmpty() ? "new." + folder : "task." + job;
  }

  static String accept(String current, String submitting, String job, String chat) {
    if (job.isEmpty() || !job.equals(submitting) || current.startsWith("draft.")) return current;
    return key(chat, job, "");
  }

  /** Only called for a server-confirmed pair. The disk executor serializes this with edits. */
  static boolean migrate(Cache cache, String job, String chat) throws Exception {
    if (job.isEmpty() || chat.isEmpty()) return false;
    String source = "task." + job, target = "draft." + chat;
    String saved = cache.read(source);
    if (saved.isEmpty()) return false;
    return transfer(cache, job, source, target, saved);
  }

  static boolean transfer(Cache cache, String job, String source, String target, String saved)
      throws Exception {
    if (source.equals(target)) {
      cache.write(target, saved);
      return true;
    }
    if (saved.isEmpty()) {
      cache.write(source, "");
      return false;
    }
    String current = cache.read(target);
    if (current.isEmpty()) {
      cache.write(target, saved);
      if (!saved.equals(cache.read(target))) throw new java.io.IOException("Draft write failed");
    } else if (!current.equals(saved)) {
      // Preserve both in case a user of the old app has edited the thread since the job.
      cache.write("conflict." + job, saved);
      if (!saved.equals(cache.read("conflict." + job)))
        throw new java.io.IOException("Draft conflict");
    }
    cache.write(source, "");
    return current.isEmpty();
  }

  private DraftStore() {}
}
