package io.github.codexdroid;

import java.util.*;

/** Local rows never enter the server's paged chat index or acquire invented chat IDs. */
final class NewChats {
  enum State {
    DRAFT,
    SENDING,
    STARTING,
    RUNNING,
    OPEN,
    FAILED
  }

  static final class Row {
    final String folder, title, job, chat;
    final State state;
    final long time;

    Row(String folder, String title, String job, String chat, State state, long time) {
      this.folder = folder;
      this.title = title;
      this.job = job;
      this.chat = chat;
      this.state = state;
      this.time = time;
    }

    boolean local() {
      return state == State.DRAFT || state == State.SENDING;
    }
  }

  private final Map<String, Row> drafts = new LinkedHashMap<>();
  private final Map<String, String> assigned = new HashMap<>();
  private final Set<String> scanned = new HashSet<>();

  boolean scan(String folder) {
    return scanned.add(folder);
  }

  void clear() {
    drafts.clear();
    assigned.clear();
    scanned.clear();
  }

  boolean awaiting(String job) {
    return !job.isEmpty() && !assigned.containsKey(job);
  }

  void confirm(String job, String chat) {
    if (!job.isEmpty() && !chat.isEmpty()) assigned.put(job, chat);
  }

  void draft(String folder, String preview, String retry, boolean sending, long time) {
    scanned.add(folder);
    if (preview.isEmpty()) drafts.remove(folder);
    else
      drafts.put(
          folder, new Row(folder, preview, retry, "", sending ? State.SENDING : State.DRAFT, time));
  }

  List<Row> select(
      Collection<Row> jobs, Set<String> chats, String folder, String query, boolean favorites) {
    List<Row> rows = new ArrayList<>();
    if (favorites) return rows;
    Set<String> acknowledged = new HashSet<>(), shown = new HashSet<>();
    String search = query.trim().toLowerCase(Locale.ROOT);
    for (Row job : jobs) {
      if (!acknowledged.add(job.job)) continue;
      String id = job.chat.isEmpty() ? assigned.getOrDefault(job.job, "") : job.chat;
      if (!id.isEmpty() && (chats.contains(id) || !shown.add(id))) continue;
      rows.add(job);
    }
    assigned.keySet().retainAll(acknowledged);
    for (Row draft : drafts.values())
      if (draft.job.isEmpty() || !acknowledged.contains(draft.job)) rows.add(draft);
    rows.removeIf(
        row ->
            (!folder.isEmpty() && !folder.equals(row.folder))
                || (!search.isEmpty() && !row.title.toLowerCase(Locale.ROOT).contains(search)));
    rows.sort((a, b) -> Long.compare(b.time, a.time));
    return rows;
  }
}
