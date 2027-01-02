package io.github.codexdroid;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Fold only the recent view. Thread IDs, search results and project counts stay independent. */
final class RecentGroups {
  private final Map<String, List<String>> groups = new LinkedHashMap<>();
  private final Map<String, Integer> counts = new HashMap<>();

  void add(String id, String folder, String title) {
    // At 180 characters the bridge may have shortened two different titles to one prefix.
    boolean distinct = folder.isEmpty() || title.trim().isEmpty() || title.length() >= 180;
    String key = distinct ? "id:" + id : "folder:" + folder + "\n" + title;
    groups.computeIfAbsent(key, k -> new ArrayList<>()).add(id);
  }

  List<String> visible(String expanded) {
    List<String> result = new ArrayList<>();
    counts.clear();
    for (List<String> group : groups.values()) {
      String first = group.get(0);
      if (group.size() > 1) counts.put(first, group.size());
      if (first.equals(expanded)) result.addAll(group);
      else result.add(first);
    }
    return result;
  }

  int count(String id) {
    return counts.getOrDefault(id, 1);
  }
}
