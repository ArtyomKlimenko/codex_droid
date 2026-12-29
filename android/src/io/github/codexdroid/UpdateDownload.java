package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.str;

import android.content.*;
import android.content.pm.*;
import java.io.*;
import java.security.MessageDigest;
import java.util.Arrays;
import org.json.*;

/** Shared, independently verified APK transfer. This class never opens an installer. */
final class UpdateDownload {
  private static final String PENDING = "update.pending", GITHUB = "update.github";
  private final DroidApp app;
  private final PackageInfo installed;
  private final SharedPreferences prefs;
  final UpdateState state = new UpdateState();
  final File ready;
  JSONObject release;
  String error = "";
  int percent;

  UpdateDownload(DroidApp app) {
    this.app = app;
    installed = app.releases.installed;
    ready = UpdateFileProvider.file(app);
    prefs = app.getSharedPreferences("releases", Context.MODE_PRIVATE);
    if (!prefs.contains(PENDING) && app.prefs.contains(PENDING)) {
      prefs
          .edit()
          .putString(PENDING, app.prefs.getString(PENDING, ""))
          .putBoolean(GITHUB, app.prefs.getBoolean(GITHUB, false))
          .apply();
      app.prefs.edit().remove(PENDING).remove(GITHUB).apply();
    }
    try {
      release = new JSONObject(prefs.getString(PENDING, ""));
    } catch (JSONException ignored) {
    }
    if (app.releases.newer(release) && ready.isFile()) {
      state.github = prefs.getBoolean(GITHUB, false);
      state.phase = UpdateState.Phase.READY;
    } else clear();
    File[] files = app.getCacheDir().listFiles();
    if (files != null)
      for (File f : files)
        if (f.getName().startsWith("update-") && f.getName().endsWith(".part.apk")) f.delete();
  }

  private void discard() {
    ready.delete();
    prefs.edit().remove(PENDING).remove(GITHUB).apply();
  }

  void clear() {
    state.clear();
    release = null;
    error = "";
    discard();
  }

  void authChanged() {
    if (state.github) return;
    state.authChanged(app.authGeneration);
    release = null;
    discard();
  }

  boolean same(JSONObject v, boolean github) {
    return v != null
        && release != null
        && state.github == github
        && v.optString("sha256").equals(release.optString("sha256"))
        && v.optLong("code") == release.optLong("code");
  }

  private void changed() {
    if (app.active != null && app.active.updates != null) {
      app.active.showUpdate();
      app.active.updates.changed();
    }
  }

  int start(JSONObject v, boolean github) {
    if (state.busy()) return state.operation;
    boolean cached = state.phase == UpdateState.Phase.READY && same(v, github) && ready.isFile();
    if (!cached) discard();
    int auth = app.authGeneration;
    int id = state.begin(github, auth, cached);
    release = v;
    error = "";
    percent = 0;
    app.pool.execute(
        () -> {
          File candidate = null;
          try {
            if (!cached) {
              if (!github && auth != app.authGeneration) return;
              candidate = File.createTempFile("update-", ".part.apk", app.getCacheDir());
              try (FileOutputStream out = new FileOutputStream(candidate)) {
                Wire.Progress progress =
                    (done, total) -> {
                      if (!github && auth != app.authGeneration)
                        throw new java.util.concurrent.CancellationException();
                      int value = (int) Math.min(100, done * 100 / Math.max(1, total));
                      app.ui.post(
                          () -> {
                            if (!state.accepts(id, app.authGeneration) || percent == value) return;
                            percent = value;
                            changed();
                          });
                    };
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
              app.ui.post(
                  () -> {
                    if (state.verify(id, app.authGeneration)) changed();
                  });
            }
            verify(cached ? ready : candidate, v);
            File verified = candidate;
            app.ui.post(
                () -> {
                  try {
                    if (!state.accepts(id, app.authGeneration)) return;
                    if (verified != null && !verified.renameTo(ready)) {
                      fail(id, new Api.Error(500, str(R.string.could_not_prepare_the_update)));
                      return;
                    }
                    prefs
                        .edit()
                        .putString(PENDING, v.toString())
                        .putBoolean(GITHUB, github)
                        .apply();
                    state.finish(id, app.authGeneration, true);
                    changed();
                  } finally {
                    if (verified != null) verified.delete();
                  }
                });
            candidate = null;
          } catch (Exception e) {
            app.ui.post(() -> fail(id, e));
          } finally {
            if (candidate != null) candidate.delete();
          }
        });
    return id;
  }

  private void fail(int id, Exception e) {
    if (!state.finish(id, app.authGeneration, false)) return;
    discard();
    error = e instanceof Api.Error ? explain(e) : str(R.string.could_not_prepare_the_update);
    if (!state.github && e instanceof Api.Error && ((Api.Error) e).status == 401) app.disconnect();
    changed();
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
}
