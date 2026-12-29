package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.str;

import android.app.*;
import android.content.*;
import android.os.*;
import java.util.concurrent.*;
import org.json.*;

public final class Watcher extends Service {
  private static final String WORK = "ongoing",
      ALERT = "questions",
      COMPLETE = "results",
      LOW = "quiet";
  private static final int NOTICE = 8;
  static final int PAUSE_NOTICE = 10;
  private int auth;
  private final Object retry = new Object();
  private final ExecutorService reader = Executors.newSingleThreadExecutor();
  private volatile boolean closed = false;
  private DroidApp app;
  private NotificationManager manager;
  private boolean started;
  private long lastUpdate;
  private int lastCount = -1;
  private String lastQuestion = "";
  private Runnable refreshNotice;

  static void channels(Context ctx) {
    NotificationManager m = ctx.getSystemService(NotificationManager.class);
    NotificationChannel work =
        new NotificationChannel(
            WORK, str(R.string.running_tasks), NotificationManager.IMPORTANCE_LOW);
    work.setShowBadge(false);
    m.createNotificationChannel(work);
    m.createNotificationChannel(
        new NotificationChannel(
            ALERT, str(R.string.questions_and_approvals), NotificationManager.IMPORTANCE_HIGH));
    m.createNotificationChannel(
        new NotificationChannel(
            COMPLETE, str(R.string.completed_replies), NotificationManager.IMPORTANCE_HIGH));
    m.createNotificationChannel(
        new NotificationChannel(
            LOW, str(R.string.silent_notifications), NotificationManager.IMPORTANCE_LOW));
  }

  private static PendingIntent openTask(Context context, String jobId) {
    Intent open =
        new Intent(context, MainActivity.class)
            .setAction("io.github.codexdroid.JOB." + jobId)
            .putExtra("job", jobId)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP);
    return PendingIntent.getActivity(
        context,
        jobId.hashCode(),
        open,
        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
  }

  private static Notification.Builder note(
      Context context, String channel, String title, String description, String jobId) {
    return new Notification.Builder(context, channel)
        .setSmallIcon(R.drawable.notice)
        .setContentTitle(title)
        .setContentText(description)
        .setColor(0xff79e5be)
        .setContentIntent(openTask(context, jobId))
        .setVisibility(Notification.VISIBILITY_PRIVATE)
        .setShowWhen(true);
  }

  private Notification work(JSONObject data, boolean offline) {
    JSONArray items = array(data, "jobs");
    String title = "Codex Droid", detail = str(R.string.notice_sending), key = "";
    int n = DroidApp.count(data), asks = 0;
    long start = 0;
    for (int i = 0; i < items.length(); i++) {
      JSONObject row = items.optJSONObject(i);
      if (!DroidApp.running(row)) continue;
      if (row.optJSONObject("question") != null) asks++;
      if (start == 0 || row.optLong("started") < start) start = row.optLong("started");
      if (n == 1) {
        key = row.optString("id");
        title = row.optString("title");
        detail = row.optString("phase");
      }
    }
    if (n > 1) {
      title = str(R.string.task_count_prefix) + n;
      detail = asks > 0 ? str(R.string.question_count_prefix) + asks : str(R.string.view_tasks);
    }
    if (offline) detail = str(R.string.connection_lost_waiting_for_the);
    Notification.Builder b =
        note(this, WORK, title, detail, key).setOngoing(true).setOnlyAlertOnce(true);
    if (n == 1 && start > 0)
      b.setWhen(System.currentTimeMillis() - 1000 * Math.max(0, app.now() - start))
          .setUsesChronometer(true);
    return b.build();
  }

  private void updateNotice(JSONObject data) {
    if (!valid()) return;
    manager.notify(NOTICE, work(data, false));
    lastUpdate = SystemClock.elapsedRealtime();
    lastCount = DroidApp.count(data);
  }

  private void publish(JSONObject next) {
    if (!valid()) return;
    int n = DroidApp.count(next);
    JSONArray list = array(next, "jobs");
    String questionKey = "";
    for (int i = 0; i < list.length(); i++) {
      JSONObject row = list.optJSONObject(i), q = row.optJSONObject("question");
      if (q != null) questionKey += q.optString("id");
    }
    if (refreshNotice != null) app.ui.removeCallbacks(refreshNotice);
    long remaining = 3500 - (SystemClock.elapsedRealtime() - lastUpdate);
    if (n > 0) {
      if (n != lastCount || !lastQuestion.equals(questionKey) || remaining <= 0) updateNotice(next);
      else {
        refreshNotice = () -> updateNotice(app.snapshot);
        app.ui.postDelayed(refreshNotice, remaining);
      }
    }
    lastQuestion = questionKey;
    app.update(next);
    if (n == 0 && app.submitting == 0) stopSelf();
  }

  static void notifications(DroidApp app, JSONObject next) {
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    JSONArray list = array(next, "jobs");
    String mode = app.prefs.getString("alerts", "all");
    for (int i = 0; i < list.length(); i++) {
      JSONObject job = list.optJSONObject(i);
      String key = job.optString("id");
      JSONObject before = app.current("", key);
      JSONObject question = job.optJSONObject("question");
      boolean asks = question != null;
      boolean finished = !DroidApp.running(job);
      String rev = asks ? question.optString("id") : job.optString("state");
      int id = 100 + (key.hashCode() & 0x3fffffff);
      if (!asks && !finished) {
        if (before != null && before.optJSONObject("question") != null) manager.cancel(id);
        continue;
      }
      if (finished && !DroidApp.running(before) && !app.prefs.contains("tracking." + key)) continue;
      if (rev.equals(app.prefs.getString("seen." + key, ""))) continue;
      app.prefs.edit().putString("seen." + key, rev).apply();
      if (finished) app.prefs.edit().remove("tracking." + key).apply();
      if (app.active != null && app.active.lookingAt(job)) {
        manager.cancel(id);
        continue;
      }
      if (mode.equals("off") || mode.equals("questions") && !asks) {
        manager.cancel(id);
        continue;
      }
      String label =
          asks
              ? (question.optBoolean("approval")
                  ? str(R.string.approval_needed)
                  : str(R.string.codex_has_a_question))
              : ("done".equals(job.optString("state"))
                  ? str(R.string.reply_ready)
                  : str(R.string.task_finished));
      String channel = mode.equals("quiet") ? LOW : (asks ? ALERT : COMPLETE);
      Notification.Builder note =
          note(app, channel, label, job.optString("title"), key)
              .setAutoCancel(true)
              .setCategory(asks ? Notification.CATEGORY_MESSAGE : Notification.CATEGORY_STATUS);
      try {
        manager.notify(id, note.build());
      } catch (SecurityException ignored) {
      }
    }
  }

  static void paused(DroidApp app, boolean reachable) {
    NotificationManager manager = app.getSystemService(NotificationManager.class);
    if (!manager.areNotificationsEnabled() || "off".equals(app.prefs.getString("alerts", "all")))
      return;
    String text = str(reachable ? R.string.watch_available : R.string.watch_pause_details);
    Notification.Builder notice =
        note(app, WORK, str(R.string.watch_paused), text, "")
            .setStyle(new Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .addAction(
                new Notification.Action.Builder(null, str(R.string.resume_watch), openTask(app, ""))
                    .build());
    try {
      manager.notify(PAUSE_NOTICE, notice.build());
    } catch (SecurityException ignored) {
    }
  }

  private boolean valid() {
    return !closed && auth == app.authGeneration && !app.api.token.isEmpty();
  }

  void wake() {
    synchronized (retry) {
      retry.notifyAll();
    }
  }

  private void pauseWatch() {
    if (!valid()) return;
    app.pauseWatch();
    paused(app, false);
    stopSelf();
  }

  @Override
  public void onCreate() {
    super.onCreate();
    app = (DroidApp) getApplication();
    auth = app.authGeneration;
    manager = getSystemService(NotificationManager.class);
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    try {
      startForeground(NOTICE, work(app.snapshot, false));
    } catch (IllegalStateException | SecurityException denied) {
      stopSelf();
      if (valid()) {
        app.pauseWatch();
        if (app.active != null) app.active.pollFallback();
        else paused(app, false);
      }
      return START_NOT_STICKY;
    }
    if (!valid()) {
      stopSelf();
      return START_NOT_STICKY;
    }
    app.watcher = this;
    app.watching = true;
    if (!started) {
      started = true;
      reader.execute(this::loop);
    }
    return START_NOT_STICKY;
  }

  private void loop() {
    String since = "";
    WatchPolicy policy = new WatchPolicy();
    int observed = app.api.routeVersion;
    while (valid() && !Thread.currentThread().isInterrupted()) {
      final int route = app.api.routeVersion;
      if (route != observed) {
        observed = route;
        since = "";
        policy.success();
      }
      try {
        JSONObject out = app.api.call("sync", obj("since", since, "wait", app.submitting == 0));
        if (!valid()) break;
        if (route != app.api.routeVersion) continue;
        policy.success();
        String v = out.optString("version");
        if (!v.equals(since) || DroidApp.count(out) == 0)
          app.ui.post(
              () -> {
                if (route == app.api.routeVersion) publish(out);
              });
        since = v;
        if (app.submitting != 0 || DroidApp.count(out) == 0) Thread.sleep(600);
        else Thread.sleep(240);
      } catch (InterruptedException ignored) {
        break;
      } catch (Exception e) {
        if (!valid()) break;
        if (route != app.api.routeVersion) continue;
        if (e instanceof Api.Error && ((Api.Error) e).status == 401) {
          app.ui.post(
              () -> {
                if (valid() && route == app.api.routeVersion) app.disconnect();
              });
          break;
        }
        since = "";
        long delay = policy.failure();
        if (policy.showOffline())
          app.ui.post(
              () -> {
                if (valid()) {
                  if (refreshNotice != null) app.ui.removeCallbacks(refreshNotice);
                  manager.notify(NOTICE, work(app.snapshot, true));
                }
              });
        if (delay < 0) {
          app.ui.post(this::pauseWatch);
          break;
        }
        try {
          synchronized (retry) {
            retry.wait(delay);
          }
        } catch (InterruptedException x) {
          break;
        }
      }
    }
  }

  @Override
  public void onDestroy() {
    closed = true;
    if (refreshNotice != null) app.ui.removeCallbacks(refreshNotice);
    if (app.watcher == this) {
      app.watching = false;
      app.watcher = null;
    }
    reader.shutdownNow();
    stopForeground(true);
    super.onDestroy();
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }
}
