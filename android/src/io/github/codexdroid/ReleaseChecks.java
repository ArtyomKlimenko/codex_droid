package io.github.codexdroid;

import static io.github.codexdroid.DroidApp.str;

import android.app.*;
import android.app.job.*;
import android.content.*;
import android.content.pm.*;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.json.*;

/** One shared check for the activity and the system job. State is independent of PC pairing. */
final class ReleaseChecks {
  static final String OPEN = "io.github.codexdroid.UPDATES";
  private static final String CHANNEL = "updates";
  private static final int NOTICE = 9;
  private static final long INTERVAL = TimeUnit.HOURS.toMillis(12);
  private static final long RETRY = TimeUnit.MINUTES.toMillis(30);
  private final DroidApp app;
  private final SharedPreferences prefs;
  private final NotificationManager notifications;
  private final ArrayList<Consumer<JSONObject>> waiting = new ArrayList<>();
  final PackageInfo installed;
  private JSONObject available;

  ReleaseChecks(DroidApp app) {
    this.app = app;
    prefs = app.getSharedPreferences("releases", Context.MODE_PRIVATE);
    notifications = app.getSystemService(NotificationManager.class);
    try {
      installed =
          app.getPackageManager()
              .getPackageInfo(
                  app.getPackageName(),
                  PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);
    }
    JSONObject saved = parse(prefs.getString("available", ""));
    if (newer(saved)) available = saved;
    else notifications.cancel(NOTICE);
  }

  boolean newer(JSONObject v) {
    return v != null
        && v.optLong("code") > installed.getLongVersionCode()
        && ReleaseSource.valid(
            v.optString("version"), v.optLong("code"), v.optLong("size"), v.optString("sha256"));
  }

  private static JSONObject parse(String raw) {
    try {
      JSONObject v = new JSONObject(raw);
      if (v.length() != 4
          || !(v.get("code") instanceof Integer)
          || !(v.get("size") instanceof Integer)
          || !(v.get("version") instanceof String)
          || !(v.get("sha256") instanceof String)) return null;
      return ReleaseSource.valid(
              v.getString("version"), v.getLong("code"), v.getLong("size"), v.getString("sha256"))
          ? v
          : null;
    } catch (JSONException e) {
      return null;
    }
  }

  boolean automatic() {
    return prefs.getBoolean("auto", true);
  }

  void automatic(boolean on) {
    prefs.edit().putBoolean("auto", on).apply();
    if (!on) notifications.cancel(NOTICE);
    schedule();
  }

  JSONObject available() {
    return app.api.demo == null ? available : null;
  }

  void schedule() {
    try {
      JobScheduler jobs = app.getSystemService(JobScheduler.class);
      if (!automatic()) jobs.cancel(NOTICE);
      else if (jobs.getPendingJob(NOTICE) == null)
        jobs.schedule(
            new JobInfo.Builder(NOTICE, new ComponentName(app, UpdateJob.class))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(INTERVAL)
                .build());
    } catch (RuntimeException ignored) {
      // Foreground checks remain available on devices with background restrictions.
    }
  }

  void foreground() {
    if (app.api.demo != null) return;
    schedule();
    if (automatic()) {
      notifyOnce();
      check(false, ignored -> {});
    }
  }

  void check(boolean manual, Consumer<JSONObject> done) {
    long age = System.currentTimeMillis() - prefs.getLong("checked", 0);
    long cooldown = prefs.getBoolean("success", false) ? INTERVAL : RETRY;
    if (app.api.demo != null || (!manual && (!automatic() || (age >= 0 && age < cooldown)))) {
      done.accept(null);
      return;
    }
    waiting.add(done);
    if (waiting.size() > 1) return;
    app.pool.execute(
        () -> {
          JSONObject result;
          try {
            result = parse(ReleaseSource.latest());
          } catch (Exception offline) {
            result = null;
          }
          final JSONObject data = result;
          app.ui.post(
              () -> {
                SharedPreferences.Editor edit =
                    prefs
                        .edit()
                        .putLong("checked", System.currentTimeMillis())
                        .putBoolean("success", data != null);
                if (data != null) {
                  available = newer(data) ? data : null;
                  if (available == null) {
                    edit.remove("available");
                    notifications.cancel(NOTICE);
                  } else edit.putString("available", available.toString());
                }
                edit.apply();
                if (app.active != null) app.active.showUpdate();
                if (!manual && automatic()) notifyOnce();
                ArrayList<Consumer<JSONObject>> callbacks = new ArrayList<>(waiting);
                waiting.clear();
                for (Consumer<JSONObject> callback : callbacks) callback.accept(data);
              });
        });
  }

  private void notifyOnce() {
    JSONObject v = available();
    if (v == null || v.optLong("code") == prefs.getLong("notified", 0)) return;
    String alerts = app.prefs.getString("alerts", "all");
    if (alerts.equals("off")
        || alerts.equals("questions")
        || !notifications.areNotificationsEnabled()) return;
    try {
      notifications.createNotificationChannel(
          new NotificationChannel(
              CHANNEL, str(R.string.updates), NotificationManager.IMPORTANCE_DEFAULT));
      if (notifications.getNotificationChannel(CHANNEL).getImportance()
          == NotificationManager.IMPORTANCE_NONE) return;
      Intent open =
          new Intent(app, MainActivity.class)
              .setAction(OPEN)
              .addFlags(
                  Intent.FLAG_ACTIVITY_NEW_TASK
                      | Intent.FLAG_ACTIVITY_CLEAR_TOP
                      | Intent.FLAG_ACTIVITY_SINGLE_TOP);
      PendingIntent tap =
          PendingIntent.getActivity(
              app, NOTICE, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
      Notification.Builder note =
          new Notification.Builder(app, alerts.equals("quiet") ? "quiet" : CHANNEL)
              .setSmallIcon(R.drawable.notice)
              .setContentTitle(str(R.string.codex_droid_update))
              .setContentText(str(R.string.update_prefix) + v.optString("version"))
              .setContentIntent(tap)
              .setAutoCancel(true)
              .setOnlyAlertOnce(true)
              .addAction(new Notification.Action.Builder(null, str(R.string.updates), tap).build());
      notifications.notify(NOTICE, note.build());
      prefs.edit().putLong("notified", v.optLong("code")).apply();
    } catch (SecurityException ignored) {
      // The in-app banner does not depend on Android notification permission.
    }
  }
}
