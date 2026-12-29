package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.str;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.net.Uri;
import android.provider.Settings;
import android.widget.*;
import org.json.*;

/** Only a signed upgrade of this package may reach Android's installer. */
final class Updates {
  private static final int PERMISSION = 84, INSTALL = 85;
  private final LibraryActivity screen;
  private final DroidApp app;
  private final PackageInfo installed;
  private final UpdateDownload download;
  private Dialog transfer;
  private LinearLayout panel;
  private TextView transferInfo;
  private ProgressBar bar;
  private int operation;
  private boolean handoff;

  Updates(LibraryActivity screen) {
    this.screen = screen;
    app = screen.app;
    download = app.download;
    installed = app.releases.installed;
  }

  JSONObject best() {
    if (app.api.demo != null) return null;
    JSONObject pc = screen.authorized ? screen.release : null;
    JSONObject best = app.releases.available();
    if (app.releases.newer(pc) && (best == null || pc.optLong("code") > best.optLong("code")))
      best = pc;
    JSONObject current = download.release;
    if (current != null
        && (download.state.github || screen.authorized)
        && (best == null || current.optLong("code") > best.optLong("code"))) return current;
    return best;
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
    if (download.state.busy()) {
      watch(false);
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
          Ui.WRAP);
    }
    if (screen.authorized) {
      screen.space(l, 10);
      screen.add(
          l,
          screen.pill(str(R.string.check_pc), Ui.BLUE, screen.faint(Ui.BLUE), this::checkPc),
          Ui.MATCH,
          Ui.WRAP);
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
    boolean github =
        v == app.releases.available() || v == download.release && download.state.github;
    String phone = screen.getString(R.string.phone_version, installed.versionName) + "\n";
    if (download.same(v, github)) {
      if (download.state.phase == UpdateState.Phase.ERROR) {
        info.setText(phone + download.error);
        screen.primary(actions, str(R.string.retry), () -> prepare(v, github));
        return;
      }
      if (download.state.phase == UpdateState.Phase.READY && download.ready.isFile()) {
        info.setText(
            phone + "Codex Droid " + v.optString("version") + " · " + str(R.string.update_ready));
        screen.primary(actions, str(R.string.install_update), () -> prepare(v, github));
        return;
      }
    }
    info.setText(
        phone + "Codex Droid "
            + v.optString("version")
            + "  ·  "
            + Ui.bytes(v.optLong("size"))
            + "  ·  "
            + (github ? "GitHub" : str(R.string.update_pc))
            + str(R.string.update_help));
    screen.primary(actions, str(R.string.install_update), () -> prepare(v, github));
  }

  private void prepare(JSONObject v, boolean github) {
    if (!app.releases.newer(v) || app.api.demo != null || (!github && !screen.authorized)) return;
    if (download.state.busy()) {
      watch(false);
      return;
    }
    download.start(v, github);
    watch(true);
  }

  private void watch(boolean installWhenReady) {
    panel = screen.sheet(str(R.string.codex_droid_update));
    transfer = screen.sheet;
    operation = download.state.operation;
    handoff = installWhenReady;
    transferInfo = screen.description(panel, str(R.string.verifying_update));
    bar =
        screen.add(
            panel,
            new ProgressBar(screen, null, android.R.attr.progressBarStyleHorizontal),
            Ui.MATCH,
            12);
    bar.setMax(100);
    changed();
  }

  void pause() {
    handoff = false;
  }

  void changed() {
    if (transfer == null
        || transfer != screen.sheet
        || !screen.alive()
        || operation != download.state.operation) return;
    bar.setProgress(download.percent);
    if (download.state.phase == UpdateState.Phase.DOWNLOADING) {
      transferInfo.setText(str(R.string.downloading_prefix) + download.percent + " %");
      return;
    }
    if (download.state.phase == UpdateState.Phase.VERIFYING) {
      transferInfo.setText(str(R.string.verifying_signature));
      return;
    }
    transfer = null;
    bar.setVisibility(android.view.View.GONE);
    JSONObject v = download.release;
    boolean github = download.state.github;
    if (download.state.phase == UpdateState.Phase.ERROR) {
      transferInfo.setText(download.error);
      screen.primary(panel, str(R.string.retry), () -> prepare(v, github));
    } else if (download.state.phase == UpdateState.Phase.READY) {
      if (handoff && app.active == screen) {
        screen.closeSheet();
        install(github);
      } else {
        transferInfo.setText(str(R.string.update_ready));
        screen.primary(panel, str(R.string.install_update), () -> prepare(v, github));
      }
    }
    handoff = false;
  }

  private void install(boolean github) {
    if (!download.ready.isFile() || (!screen.authorized && !github) || app.api.demo != null) return;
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
      JSONObject v = download.release;
      if (app.releases.newer(v) && download.state.phase == UpdateState.Phase.READY)
        prepare(v, download.state.github);
    } else if (request == INSTALL) {
      if (result == Activity.RESULT_OK) download.clear();
      else if (result != Activity.RESULT_CANCELED)
        screen.hint(str(R.string.update_not_installed_try_again));
    }
  }
}
