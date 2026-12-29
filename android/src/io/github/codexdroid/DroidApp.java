package io.github.codexdroid;

import static io.github.codexdroid.Api.*;

import android.app.*;
import android.content.*;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class DroidApp extends Application {
  private static Context resources;

  static java.util.Locale locale() {
    return resources.getResources().getConfiguration().getLocales().get(0);
  }

  static String str(int id) {
    return resources.getString(id);
  }

  final Handler ui = new Handler(Looper.getMainLooper());
  final ExecutorService pool = Executors.newFixedThreadPool(4);
  // History, settings and image transfers can occupy every general worker on mobile data.
  private final ExecutorService commands = Executors.newFixedThreadPool(2);
  final ExecutorService disk = Executors.newSingleThreadExecutor();
  Api api;
  ReleaseChecks releases;
  UpdateDownload download;
  SharedPreferences prefs;
  volatile JSONObject snapshot = obj();
  volatile int submitting;
  volatile boolean watching;
  Watcher watcher;
  private boolean checkingNetwork;
  private int reconnects;
  private long checkedNetwork;
  MainActivity active;
  long clockOffset;
  volatile int authGeneration = 0;

  @Override
  public void onCreate() {
    super.onCreate();
    resources = getApplicationContext();
    prefs = getSharedPreferences("settings", MODE_PRIVATE);
    disk.execute(() -> ExportFile.purge(getCacheDir()));
    api = new Api(this);
    releases = new ReleaseChecks(this);
    download = new UpdateDownload(this);
    Watcher.channels(this);
    try {
      getSystemService(ConnectivityManager.class)
          .registerDefaultNetworkCallback(
              new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                  ui.postDelayed(DroidApp.this::networkAvailable, 1000);
                }
              });
    } catch (RuntimeException ignored) {
      // Foreground sync also works when callbacks are restricted.
    }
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
    request(pool, task, result, failure);
  }

  void command(Task task, Result result, Failure failure) {
    request(commands, task, result, failure);
  }

  private void request(ExecutorService executor, Task task, Result result, Failure failure) {
    final int auth = authGeneration;
    final int route = api.routeVersion;
    executor.execute(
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
                      && route == api.routeVersion
                      && !api.token.isEmpty()) disconnect();
                  else failure.fail(ex);
                });
          }
        });
  }

  void disconnect() {
    authGeneration++;
    download.authChanged();
    snapshot = obj();
    submitting = 0;
    checkingNetwork = false;
    reconnects = 0;
    api.demo = null;
    api.pairing = false;
    api.token = "";
    api.mobile = true;
    api.block = Wire.NORMAL;
    disk.execute(api::clear);
    disk.execute(() -> ExportFile.purge(getCacheDir()));
    prefs.edit().clear().apply();
    NotificationManager manager = getSystemService(NotificationManager.class);
    for (android.service.notification.StatusBarNotification n : manager.getActiveNotifications())
      if (n.getId() != ReleaseChecks.NOTICE) manager.cancel(n.getId());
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
            } catch (Exception e) {
              if (key.startsWith("draft.") || key.startsWith("task.") || key.startsWith("new."))
                ui.post(
                    () -> {
                      if (generation == authGeneration && active != null)
                        active.hint(str(R.string.draft_not_saved));
                    });
            }
          }
        });
  }

  void beginWatch() {
    if (watching || api.token.isEmpty()) return;
    try {
      startForegroundService(new Intent(this, Watcher.class));
    } catch (RuntimeException ignored) {
      pauseWatch();
      if (active != null) active.pollFallback();
    }
  }

  boolean watchPaused() {
    return !api.token.isEmpty() && prefs.getBoolean("watch.paused", false);
  }

  void pauseWatch() {
    prefs.edit().putBoolean("watch.paused", true).apply();
    reconnects = 0;
    if (active != null) active.showWatchStatus();
  }

  private void networkAvailable() {
    if (api.token.isEmpty()) return;
    if (watcher != null) {
      watcher.wake();
      return;
    }
    if (active != null) {
      active.sync();
      return;
    }
    long now = SystemClock.elapsedRealtime();
    if (!watchPaused()
        || checkingNetwork
        || reconnects >= WatchPolicy.MAX_RECONNECTS
        || reconnects > 0 && now - checkedNetwork < 15000) return;
    checkingNetwork = true;
    checkedNetwork = now;
    reconnects++;
    // Android can restrict background service starts. A single status read can
    // deliver the result or invite the user to resume monitoring in the foreground.
    request(
        () -> api.call("sync", obj()),
        next -> {
          checkingNetwork = false;
          if (watching || !watchPaused()) return;
          update(next);
          if (count(next) > 0) {
            if (active != null) beginWatch();
            else Watcher.paused(this, true);
          }
        },
        ignored -> checkingNetwork = false);
  }

  private void pruneTracking(JSONObject next) {
    HashSet<String> known = new HashSet<>();
    JSONArray jobs = array(next, "jobs");
    for (int i = 0; i < jobs.length(); i++) known.add(jobs.optJSONObject(i).optString("id"));
    SharedPreferences.Editor edit = prefs.edit();
    long now = System.currentTimeMillis() / 1000;
    for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
      String k = entry.getKey();
      if (k.startsWith("seen.") && !known.contains(k.substring(5))
          || k.startsWith("tracking.")
              && !known.contains(k.substring(9))
              && WatchPolicy.staleTracking(entry.getValue(), now)) edit.remove(k);
    }
    edit.apply();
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
    JSONObject exact = null, live = null;
    for (int i = 0; i < list.length(); i++) {
      JSONObject j = list.optJSONObject(i);
      if (!id.isEmpty() && id.equals(j.optString("id"))) {
        if (chat.isEmpty()) return j;
        exact = j;
      }
      if (chat.isEmpty() || !chat.equals(j.optString("chat")) || !running(j)) continue;
      // A question on the first task takes precedence over its waiting continuation.
      if (j.optJSONObject("question") != null) return j;
      if (live == null || live.has("after")) live = j;
    }
    return running(exact) ? exact : live != null ? live : exact;
  }

  void update(JSONObject next) {
    JSONObject old = snapshot;
    if (!api.token.isEmpty()) {
      Watcher.notifications(this, next);
      pruneTracking(next);
      if (watchPaused() && (watching || count(next) == 0)) {
        prefs.edit().remove("watch.paused").apply();
        getSystemService(NotificationManager.class).cancel(Watcher.PAUSE_NOTICE);
        if (active != null) active.showWatchStatus();
      }
    }
    snapshot = next;
    clockOffset =
        next.optLong("now", System.currentTimeMillis() / 1000) - System.currentTimeMillis() / 1000;
    if (active != null) active.onJobs(old, next);
  }

  long now() {
    return System.currentTimeMillis() / 1000 + clockOffset;
  }
}
