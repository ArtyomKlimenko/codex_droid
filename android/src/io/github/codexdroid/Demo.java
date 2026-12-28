package io.github.codexdroid;

import static io.github.codexdroid.Api.obj;
import static io.github.codexdroid.DroidApp.str;

import java.util.*;
import org.json.*;

/** Local, volatile examples. No transport, files, service, tokens or Codex account. */
final class Demo {
  private final Map<String, JSONObject> chats = new LinkedHashMap<>();
  private final Map<String, JSONArray> messages = new HashMap<>();
  private final Map<String, JSONObject> jobs = new LinkedHashMap<>();
  private final int[] names = {R.string.demo_folder1, R.string.demo_folder2, R.string.demo_folder3};
  private int serial;

  private static long now() {
    return System.currentTimeMillis() / 1000;
  }

  Demo() {
    int[] titles = {
      R.string.demo_title1,
      R.string.demo_title2,
      R.string.demo_title3,
      R.string.demo_title4,
      R.string.demo_title5,
      R.string.demo_title6,
      R.string.demo_title7,
      R.string.demo_title8,
      R.string.demo_title9
    };
    int[] folderIndex = {0, 0, 1, 2, 1, 2, 0, 1, 2};
    for (int i = 0; i < titles.length; i++) {
      String id = add(str(titles[i]), "folder" + folderIndex[i], now() - i * i * 780 - 35);
      if (i == 0) {
        message(id, "me", str(R.string.demo_prompt));
        message(id, "bot", str(R.string.demo_response));
        ask(id, "example", str(R.string.demo_prompt), true, now() - 35);
      } else if (i == 1) {
        message(id, "me", str(R.string.demo_intervals));
        message(id, "bot", str(R.string.demo_benchmark));
      } else {
        message(id, "me", str(titles[i]));
        message(id, "bot", str(R.string.demo_first));
        message(id, "me", str(R.string.demo_more));
        message(id, "bot", str(R.string.demo_second));
      }
    }
  }

  private String add(String title, String folder, long when) {
    String id = "sample" + (++serial);
    chats.put(
        id,
        obj(
            "id", id, "title", title, "folder", folder, "updated", when, "model", "Codex", "effort",
            "high"));
    messages.put(id, new JSONArray());
    return id;
  }

  private void message(String chat, String role, String value) {
    messages.get(chat).put(obj("role", role, "text", value));
  }

  private JSONObject ask(String chat, String id, String prompt, boolean first, long when) {
    JSONObject c = chats.get(chat);
    JSONArray choices =
        new JSONArray()
            .put(str(first ? R.string.demo_choice1 : R.string.demo_checklist))
            .put(str(first ? R.string.demo_choice2 : R.string.demo_overview));
    JSONArray details = new JSONArray();
    if (first) details.put(str(R.string.demo_detail1)).put(str(R.string.demo_detail2));
    JSONObject question =
        obj(
            "id",
            id,
            "prompt",
            str(first ? R.string.demo_question : R.string.demo_alternative),
            "header",
            str(R.string.codex_question),
            "choices",
            choices,
            "descriptions",
            details,
            "custom",
            true);
    JSONObject job =
        obj(
            "id",
            id,
            "title",
            c.optString("title"),
            "chat",
            chat,
            "state",
            "question",
            "question",
            question,
            "phase",
            str(R.string.reply_needed),
            "prompt",
            prompt,
            "started",
            when,
            "ended",
            0,
            "model",
            "Codex",
            "effort",
            "high",
            "mode",
            "plan",
            "revision",
            "1",
            "folder",
            c.optString("folder"));
    jobs.put(id, job);
    return job;
  }

  private JSONObject home() {
    JSONArray folders = new JSONArray();
    for (int i = 0; i < names.length; i++)
      folders.put(obj("id", "folder" + i, "title", str(names[i]), "create", true));
    return obj("chats", new JSONArray(chats.values()), "folders", folders);
  }

  synchronized JSONObject call(String operation, JSONObject payload) throws Exception {
    // Return a copy, so sample updates cannot change the UI's previous snapshot.
    return new JSONObject(dispatch(operation, payload).toString());
  }

  private JSONObject dispatch(String op, JSONObject data) throws Exception {
    String id = data.optString("id"), chat = data.optString("chat");
    JSONObject job = jobs.get(id);
    switch (op) {
      case "home":
        return home();
      case "sync":
        return obj("jobs", new JSONArray(jobs.values()), "now", now());
      case "job":
        if (job != null) return job;
        break;
      case "live":
        return obj("active", false);
      case "settings":
        JSONObject model =
            obj(
                "model",
                "Codex",
                "label",
                "Codex",
                "current",
                "high",
                "levels",
                new JSONArray(Arrays.asList("low", "medium", "high", "xhigh")));
        return obj(
            "model",
            "Codex",
            "current",
            "high",
            "canPlan",
            true,
            "models",
            new JSONArray().put(model));
      case "thread":
        return obj("messages", messages.get(chat), "files", new JSONArray());
      case "limits":
        return obj("text", str(R.string.demo_limits));
      case "files":
        return obj("files", new JSONArray());
      case "unpair":
      case "version":
        return obj();
      case "start":
        {
          String text = data.optString("text");
          if (chat.isEmpty())
            chat =
                add(
                    text.substring(0, Math.min(90, text.length())),
                    data.optString("folder"),
                    now());
          message(chat, "me", text);
          message(chat, "bot", str(R.string.demo_mode));
          return ask(chat, id, text, false, now());
        }
      case "answer":
      case "stop":
        {
          if (job == null || !job.has("question")) break;
          chat = job.getString("chat");
          boolean stop = "stop".equals(op);
          if (!stop) {
            int index = data.optInt("choice", -1);
            JSONArray labels = job.getJSONObject("question").getJSONArray("choices");
            message(chat, "me", index >= 0 ? labels.getString(index) : data.optString("text"));
            message(chat, "bot", str(R.string.demo_received));
          }
          job.remove("question");
          job.put("phase", str(R.string.task_finished))
              .put("state", stop ? "stopped" : "done")
              .put("ended", now())
              .put("revision", "2");
          chats.get(chat).put("updated", now());
          return obj("ok", true);
        }
    }
    throw new Api.Error(409, str(R.string.demo_hint));
  }
}
