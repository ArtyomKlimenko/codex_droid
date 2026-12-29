package io.github.codexdroid;

import static io.github.codexdroid.Api.*;

import android.app.*;
import android.content.*;
import android.os.*;
import java.util.concurrent.*;
import org.json.*;

public final class DroidApp extends Application {
  private static Context resources;

  static String str(int id) {
    return resources.getString(id);
  }

  final Handler ui = new Handler(Looper.getMainLooper());
  final ExecutorService pool = Executors.newFixedThreadPool(4);
  final ExecutorService disk = Executors.newSingleThreadExecutor();
  Api api;
  ReleaseChecks releases;
  SharedPreferences prefs;
  volatile JSONObject snapshot = obj();
  volatile int submitting;
  volatile boolean watching;
  MainActivity active;
  long clockOffset;
  volatile int authGeneration = 0;

  @Override
  public void onCreate() {
    super.onCreate();
    resources = getApplicationContext();
    prefs = getSharedPreferences("settings", MODE_PRIVATE);
    api = new Api(this);
    releases = new ReleaseChecks(this);
    Watcher.channels(this);
  }

  interface Task {
    JSONObject run() throws Exception;
  }

  interface Result {
    void done(JSONObject data);
  }

  interface Failure {
    void fail(Exception ex);
  }

  void request(Task task, Result result, Failure failure) {
    final int auth = authGeneration;
    pool.execute(
        () -> {
          if (auth != authGeneration) return;
          try {
            JSONObject out = task.run();
            ui.post(
                () -> {
                  if (auth == authGeneration) result.done(out);
                });
          } catch (Exception ex) {
            ui.post(
                () -> {
                  if (auth != authGeneration) return;
                  if (ex instanceof Api.Error
                      && ((Api.Error) ex).status == 401
                      && !api.token.isEmpty()) disconnect();
                  else failure.fail(ex);
                });
          }
        });
  }

  void disconnect() {
    authGeneration++;
    snapshot = obj();
    submitting = 0;
    api.demo = null;
    api.pairing = false;
    api.token = "";
    api.mobile = true;
    disk.execute(api::clear);
    prefs.edit().clear().apply();
    getSystemService(NotificationManager.class).cancelAll();
    stopService(new Intent(this, Watcher.class));
    if (active != null) active.disconnected();
  }

  void cache(String key, String body) {
    int generation = authGeneration;
    disk.execute(
        () -> {
          if (generation == authGeneration && !api.token.isEmpty()) {
            try {
              api.put(key, body);
            } catch (Exception ignored) {
            }
          }
        });
  }

  void beginWatch() {
    if (watching || api.token.isEmpty()) return;
    try {
      startForegroundService(new Intent(this, Watcher.class));
    } catch (RuntimeException ignored) {
      if (active != null) active.pollFallback();
    }
  }

  static boolean running(JSONObject j) {
    if (j == null) return false;
    String s = j.optString("state");
    return "question".equals(s) || "run".equals(s) || "stopping".equals(s);
  }

  static int count(JSONObject data) {
    int n = 0;
    JSONArray list = array(data, "jobs");
    for (int i = 0; i < list.length(); i++) if (running(list.optJSONObject(i))) n++;
    return n;
  }

  JSONObject current(String chat, String id) {
    JSONArray list = array(snapshot, "jobs");
    for (int i = 0; i < list.length(); i++) {
      JSONObject j = list.optJSONObject(i);
      if ((!id.isEmpty() && id.equals(j.optString("id")))
          || (!chat.isEmpty() && chat.equals(j.optString("chat")) && running(j))) return j;
    }
    return null;
  }

  void update(JSONObject next) {
    JSONObject old = snapshot;
    snapshot = next;
    clockOffset =
        next.optLong("now", System.currentTimeMillis() / 1000) - System.currentTimeMillis() / 1000;
    if (active != null) active.onJobs(old, next);
  }

  long now() {
    return System.currentTimeMillis() / 1000 + clockOffset;
  }
}
