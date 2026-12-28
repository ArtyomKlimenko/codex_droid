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
  private static final int FLAGS =
      PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES;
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
    try {
      installed = app.getPackageManager().getPackageInfo(app.getPackageName(), FLAGS);
    } catch (PackageManager.NameNotFoundException e) {
      throw new IllegalStateException(e);
    }
    JSONObject pending = pending();
    if (pending == null || !newer(pending)) clear();
  }

  boolean newer(JSONObject v) {
    return v != null && v.optLong("code") > installed.getLongVersionCode();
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
    app.prefs.edit().remove(PENDING).apply();
  }

  void check() {
    if (busy) {
      screen.hint(str(R.string.already_downloading_the_update));
      return;
    }
    LinearLayout l = screen.sheet(str(R.string.updates));
    Dialog dialog = screen.sheet;
    TextView info = screen.description(l, str(R.string.checking_the_pc_for_updates));
    if (app.api.demo == null) {
      screen.space(l, 10);
      screen.add(
          l,
          screen.pill(
              str(R.string.release_page),
              Ui.BLUE,
              screen.faint(Ui.BLUE),
              () -> {
                try {
                  screen.startActivity(
                      new Intent(
                          Intent.ACTION_VIEW,
                          Uri.parse(
                              "https://github.com/ArtyomKlimenko/codex_droid/releases/latest")));
                } catch (ActivityNotFoundException ex) {
                  screen.hint(str(R.string.cannot_open_link_in_a));
                }
              }),
          Ui.MATCH,
          46);
    }
    app.request(
        () -> app.api.call("version", obj()),
        v -> {
          if (dialog != screen.sheet || !screen.alive()) return;
          if (!newer(v)) {
            info.setText(str(R.string.version_current) + installed.versionName + ".");
            return;
          }
          if (!v.optString("sha256").matches("[a-f0-9]{64}")
              || v.optLong("size") <= 0
              || v.optLong("size") > 52L * 1024 * 1024) {
            info.setText(str(R.string.update_temporarily_unavailable));
            return;
          }
          info.setText(
              "Codex Droid "
                  + v.optString("version")
                  + "  ·  "
                  + Ui.bytes(v.optLong("size"))
                  + str(R.string.update_help));
          screen.primary(l, str(R.string.install_update), () -> prepare(v));
        },
        e -> {
          if (dialog == screen.sheet) info.setText(explain(e));
        });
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
    PackageInfo apk = app.getPackageManager().getPackageArchiveInfo(file.getPath(), FLAGS);
    if (apk == null
        || !installed.packageName.equals(apk.packageName)
        || !newer(v)
        || apk.getLongVersionCode() != v.optLong("code")
        || !v.optString("version").equals(apk.versionName)
        || ((apk.applicationInfo.flags ^ installed.applicationInfo.flags)
                & ApplicationInfo.FLAG_DEBUGGABLE)
            != 0) throw new Api.Error(409, str(R.string.update_is_for_a_different));
    Signature[] expected = signers(installed);
    if (expected == null || expected.length == 0 || !Arrays.equals(expected, signers(apk)))
      throw new Api.Error(409, str(R.string.signature_mismatch_installation_cancelled));
  }

  private void prepare(JSONObject v) {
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
              app.api.download(obj("sha256", v.getString("sha256")), out, true, progress);
              out.getFD().sync();
            }
            verify(partial, v);
            if (!partial.renameTo(ready))
              throw new Api.Error(500, str(R.string.could_not_prepare_the_update));
            app.prefs.edit().putString(PENDING, v.toString()).apply();
          } finally {
            partial.delete();
          }
          return v;
        },
        r -> {
          busy = false;
          if (!screen.alive() || screen.sheet != dialog || app.active != screen) return;
          screen.closeSheet();
          install();
        },
        e -> {
          busy = false;
          if (screen.sheet != dialog) return;
          bar.setVisibility(android.view.View.GONE);
          info.setText(explain(e));
          screen.primary(panel, str(R.string.retry), this::check);
        });
  }

  private void install() {
    if (!ready.isFile() || !screen.authorized) return;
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
      if (newer(v)) prepare(v);
    } else if (request == INSTALL) {
      if (result == Activity.RESULT_OK) clear();
      else if (result != Activity.RESULT_CANCELED)
        screen.hint(str(R.string.update_not_installed_try_again));
    }
  }
}
