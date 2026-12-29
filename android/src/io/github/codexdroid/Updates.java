package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.str;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.provider.Settings;
import android.widget.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.Arrays;
import org.json.*;

/** Only a signed upgrade of this package may reach Android's installer. */
final class Updates {
  private static final int PERMISSION = 84, INSTALL = 85;
  private static final String PENDING = "update.pending";
  private final LibraryActivity screen;
  private final DroidApp app;
  private final PackageInfo installed;
  private final File ready;
  private boolean busy;

  Updates(LibraryActivity screen) {
    this.screen = screen;
    app = screen.app;
    ready = UpdateFileProvider.file(app);
    installed = app.releases.installed;
    JSONObject pending = pending();
    if (!app.releases.newer(pending)) clear();
  }

  JSONObject best() {
    JSONObject pc = screen.release;
    JSONObject github = app.releases.available();
    if (app.api.demo != null) return null;
    if (!app.releases.newer(pc)) return github;
    return github == null || pc.optLong("code") > github.optLong("code") ? pc : github;
  }

  private JSONObject pending() {
    try {
      return new JSONObject(app.prefs.getString(PENDING, ""));
    } catch (JSONException e) {
      return null;
    }
  }

  void clear() {
    ready.delete();
    app.prefs.edit().remove(PENDING).remove("update.github").apply();
  }

  void check() {
    open(true);
  }

  void offer() {
    open(false);
  }

  private void open(boolean refresh) {
    if (app.api.demo != null) {
      screen.hint(str(R.string.demo_updates));
      return;
    }
    if (busy) {
      screen.hint(str(R.string.already_downloading_the_update));
      return;
    }
    LinearLayout l = screen.sheet(str(R.string.updates));
    Dialog dialog = screen.sheet;
    TextView info = screen.description(l, str(R.string.checking_github));
    LinearLayout actions = screen.add(l, screen.col(), Ui.MATCH, Ui.WRAP);
    screen.space(l, 12);
    CheckBox auto = screen.add(l, new CheckBox(screen), Ui.MATCH, Ui.WRAP);
    auto.setTextColor(Ui.TEXT);
    auto.setMinHeight(screen.dp(44));
    auto.setText(R.string.automatic_updates);
    auto.setChecked(app.releases.automatic());
    auto.setOnCheckedChangeListener((b, on) -> app.releases.automatic(on));
    screen.description(l, str(R.string.automatic_updates_hint));
    if (!app.getSystemService(NotificationManager.class).areNotificationsEnabled()) {
      screen.space(l, 10);
      screen.add(
          l,
          screen.pill(
              str(R.string.notification_settings),
              Ui.BLUE,
              screen.faint(Ui.BLUE),
              screen::notificationSettings),
          Ui.MATCH,
          46);
    }
    if (screen.authorized) {
      screen.space(l, 10);
      screen.add(
          l,
          screen.pill(str(R.string.check_pc), Ui.BLUE, screen.faint(Ui.BLUE), this::checkPc),
          Ui.MATCH,
          46);
    }
    if (!refresh && best() != null) {
      show(actions, info, best());
      return;
    }
    app.releases.check(
        true,
        result -> {
          if (dialog != screen.sheet || !screen.alive()) return;
          JSONObject v = best();
          if (v != null) show(actions, info, v);
          else if (result != null)
            info.setText(screen.getString(R.string.github_current, installed.versionName));
          else {
            info.setText(str(R.string.github_unavailable));
            screen.primary(actions, str(R.string.retry), this::check);
          }
        });
  }

  private void checkPc() {
    LinearLayout l = screen.sheet(str(R.string.updates));
    Dialog dialog = screen.sheet;
    TextView info = screen.description(l, str(R.string.checking_the_pc_for_updates));
    app.request(
        () -> app.api.call("version", obj()),
        v -> {
          if (dialog != screen.sheet || !screen.alive()) return;
          screen.release = v;
          screen.showUpdate();
          if (app.releases.newer(v)) show(l, info, v);
          else if (v.optLong("code") > installed.getLongVersionCode())
            info.setText(str(R.string.update_temporarily_unavailable));
          else info.setText(str(R.string.version_current) + installed.versionName + ".");
        },
        e -> {
          if (dialog == screen.sheet) info.setText(explain(e));
        });
  }

  private void show(LinearLayout actions, TextView info, JSONObject v) {
    boolean github = v == app.releases.available();
    info.setText(
        "Codex Droid "
            + v.optString("version")
            + "  ·  "
            + Ui.bytes(v.optLong("size"))
            + "  ·  "
            + (github ? "GitHub" : str(R.string.update_pc))
            + str(R.string.update_help));
    screen.primary(actions, str(R.string.install_update), () -> prepare(v, github));
  }

  private static Signature[] signers(PackageInfo p) {
    return p.signingInfo == null ? p.signatures : p.signingInfo.getApkContentsSigners();
  }

  private void verify(File file, JSONObject v) throws Exception {
    if (file.length() != v.optLong("size"))
      throw new Api.Error(409, str(R.string.unexpected_update_size));
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    try (InputStream in = new FileInputStream(file)) {
      byte[] buf = new byte[32768];
      for (int n; (n = in.read(buf)) != -1; ) sha.update(buf, 0, n);
    }
    if (!hex(sha.digest()).equals(v.optString("sha256")))
      throw new Api.Error(409, str(R.string.update_is_damaged));
    PackageInfo apk =
        app.getPackageManager()
            .getPackageArchiveInfo(
                file.getPath(),
                PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES);
    boolean debug = (installed.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    if (apk == null
        || apk.applicationInfo == null
        || !installed.packageName.equals(apk.packageName)
        || !app.releases.newer(v)
        || apk.getLongVersionCode() != v.optLong("code")
        || !v.optString("version").equals(apk.versionName)
        || (!debug && (apk.applicationInfo.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0))
      throw new Api.Error(409, str(R.string.update_is_for_a_different));
    Signature[] expected = signers(installed);
    if (expected == null || expected.length == 0 || !Arrays.equals(expected, signers(apk)))
      throw new Api.Error(409, str(R.string.signature_mismatch_installation_cancelled));
    // Android 15 can omit FLAG_DEBUGGABLE for an archive. Check the signed channel as well.
    JSONObject packaged = new JSONObject(ReleaseSource.packaged(file));
    if (!(debug ? "debug" : "release").equals(packaged.optString("channel"))
        || !apk.versionName.equals(packaged.optString("version"))
        || apk.getLongVersionCode() != packaged.optLong("code"))
      throw new Api.Error(409, str(R.string.update_is_for_a_different));
  }

  private void prepare(JSONObject v, boolean github) {
    if (!app.releases.newer(v) || app.api.demo != null) return;
    if (busy) return;
    busy = true;
    LinearLayout panel = screen.sheet(str(R.string.codex_droid_update));
    Dialog dialog = screen.sheet;
    TextView info = screen.description(panel, str(R.string.verifying_update));
    ProgressBar bar =
        screen.add(
            panel,
            new ProgressBar(screen, null, android.R.attr.progressBarStyleHorizontal),
            Ui.MATCH,
            12);
    bar.setMax(100);
    Wire.Progress progress =
        (done, total) ->
            app.ui.post(
                () -> {
                  if (screen.sheet != dialog) return;
                  int n = (int) Math.min(100, done * 100 / Math.max(1, total));
                  bar.setProgress(n);
                  info.setText(
                      n == 100
                          ? str(R.string.verifying_signature)
                          : str(R.string.downloading_prefix) + n + " %");
                });
    app.request(
        () -> {
          JSONObject cached = pending();
          if (cached != null
              && ready.isFile()
              && v.optString("sha256").equals(cached.optString("sha256"))) {
            try {
              verify(ready, v);
              return v;
            } catch (IOException ignored) {
              clear();
            }
          }
          File partial = File.createTempFile("update-", ".part.apk", app.getCacheDir());
          try {
            try (FileOutputStream out = new FileOutputStream(partial)) {
              if (github) {
                try {
                  ReleaseSource.download(
                      v.getString("version"), v.getLong("size"), out, progress::update);
                } catch (IOException e) {
                  throw new Api.Error(503, str(R.string.github_download_failed));
                }
              } else app.api.download(obj("sha256", v.getString("sha256")), out, true, progress);
              out.getFD().sync();
            }
            verify(partial, v);
            if (!partial.renameTo(ready))
              throw new Api.Error(500, str(R.string.could_not_prepare_the_update));
            app.prefs
                .edit()
                .putString(PENDING, v.toString())
                .putBoolean("update.github", github)
                .apply();
          } finally {
            partial.delete();
          }
          return v;
        },
        r -> {
          busy = false;
          if (!screen.alive() || screen.sheet != dialog || app.active != screen) return;
          screen.closeSheet();
          install(github);
        },
        e -> {
          busy = false;
          if (screen.sheet != dialog) return;
          bar.setVisibility(android.view.View.GONE);
          info.setText(explain(e));
          screen.primary(panel, str(R.string.retry), this::check);
        });
  }

  private void install(boolean github) {
    if (!ready.isFile() || (!screen.authorized && !github) || app.api.demo != null) return;
    try {
      if (!app.getPackageManager().canRequestPackageInstalls()) {
        LinearLayout panel = screen.sheet(str(R.string.android_permission));
        screen.description(panel, str(R.string.allow_installs_from_codex_droid));
        screen.primary(
            panel,
            str(R.string.open_settings),
            () -> {
              screen.closeSheet();
              try {
                screen.startActivityForResult(
                    new Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.fromParts("package", app.getPackageName(), null)),
                    PERMISSION);
              } catch (ActivityNotFoundException | SecurityException e) {
                screen.hint(str(R.string.open_install_permissions_for_codex));
              }
            });
        return;
      }
      Uri uri = UpdateFileProvider.URI;
      Intent i =
          new Intent(Intent.ACTION_INSTALL_PACKAGE, uri)
              .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
              .putExtra(Intent.EXTRA_RETURN_RESULT, true);
      i.setClipData(ClipData.newRawUri("Codex Droid", uri));
      screen.startActivityForResult(i, INSTALL);
    } catch (ActivityNotFoundException | SecurityException e) {
      screen.hint(str(R.string.android_could_not_open_the));
    }
  }

  void result(int request, int result) {
    if (request == PERMISSION) {
      if (!app.getPackageManager().canRequestPackageInstalls()) {
        screen.hint(str(R.string.installation_not_allowed));
        return;
      }
      JSONObject v = pending();
      if (app.releases.newer(v)) prepare(v, app.prefs.getBoolean("update.github", false));
    } else if (request == INSTALL) {
      if (result == Activity.RESULT_OK) clear();
      else if (result != Activity.RESULT_CANCELED)
        screen.hint(str(R.string.update_not_installed_try_again));
    }
  }
}
