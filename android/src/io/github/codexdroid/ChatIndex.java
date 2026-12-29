package io.github.codexdroid;

import java.util.*;
import java.util.function.Predicate;
import org.json.*;

/** One chronological index for the list, folder counts and links from tasks. */
final class ChatIndex {
  final Map<String, JSONObject> byId = new LinkedHashMap<>();
  private final Map<String, JSONObject> active = new LinkedHashMap<>();
  private final Map<String, Integer> counts = new HashMap<>();
  private final Map<String, Long> activity = new HashMap<>();
  boolean paged;
  String next = "";
  int total;

  void load(JSONObject home) {
    byId.clear();
    active.clear();
    counts.clear();
    activity.clear();
    paged = home.optInt("paging") == 1;
    append(home);
    if (paged) {
      JSONArray projects = home.optJSONArray("folders");
      if (projects != null)
        for (int i = 0; i < projects.length(); i++) {
          JSONObject f = projects.optJSONObject(i);
          counts.put(f.optString("id"), f.optInt("count"));
        }
      JSONArray running = home.optJSONArray("activeChats");
      if (running != null)
        for (int i = 0; i < running.length(); i++) {
          JSONObject chat = running.optJSONObject(i);
          active.put(chat.optString("id"), chat);
        }
    } else {
      for (JSONObject c : byId.values()) {
        String folder = folderOf(c);
        counts.put(folder, count(folder) + 1);
        if (c.optBoolean("active")) active.put(c.optString("id"), c);
      }
    }
  }

  Collection<JSONObject> runningOnPc() {
    return active.values();
  }

  void append(JSONObject home) {
    next = paged ? home.optString("next", "") : "";
    JSONArray items = home.optJSONArray("chats");
    if (items == null) {
      total = 0;
      return;
    }
    for (int i = 0; i < items.length(); i++) {
      JSONObject c = items.optJSONObject(i);
      if (c == null) continue;
      String id = c.optString("id", "");
      if (!id.isEmpty()) byId.put(id, c);
    }
    total = paged ? home.optInt("total", byId.size()) : byId.size();
  }

  int count(String folder) {
    return counts.getOrDefault(folder, 0);
  }

  static String folderOf(JSONObject c) {
    return c.optString("folder", "");
  }

  void updateJobs(JSONArray jobs) {
    // A message sent from the phone can reach /sync before the next /home.
    // Progress updates and polling are not messages.
    activity.clear();
    for (int i = 0; i < jobs.length(); i++) {
      JSONObject job = jobs.optJSONObject(i);
      if (job == null) continue;
      String id = job.optString("chat");
      if (!byId.containsKey(id)) continue;
      long at = job.optLong("started");
      if ("done".equals(job.optString("state"))) at = Math.max(at, job.optLong("ended"));
      if (at > activity.getOrDefault(id, 0L)) activity.put(id, at);
    }
  }

  long updated(JSONObject c) {
    long stamp = c.optLong("updated");
    if (c.optBoolean("active")) stamp = Math.max(stamp, c.optLong("started"));
    return Math.max(stamp, activity.getOrDefault(c.optString("id"), 0L));
  }

  void select(List<JSONObject> out, String folder, String query, Predicate<String> favorite) {
    out.clear();
    String q = query.trim().toLowerCase(Locale.ROOT);
    for (Map.Entry<String, JSONObject> entry : byId.entrySet()) {
      JSONObject c = entry.getValue();
      String fid = folderOf(c);
      if (!folder.isEmpty() && !folder.equals(fid)) continue;
      if (favorite != null && !favorite.test(entry.getKey())) continue;
      if (!q.isEmpty() && !c.optString("title").toLowerCase(Locale.ROOT).contains(q)) continue;
      out.add(c);
    }
    out.sort((a, b) -> Long.compare(updated(b), updated(a)));
  }
}
