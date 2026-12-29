package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.str;

import android.app.*;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import android.widget.*;
import java.io.*;
import java.util.Locale;
import org.json.JSONObject;

/** One user-initiated export, including the trip to the system document picker. */
final class FileExport {
  static final int SAVE = 21;
  private final MainActivity screen;
  private final DroidApp app;
  private final int auth;
  private final String name;
  private final JSONObject request;
  private volatile boolean cancelled;
  private ExportFile staged;
  private boolean choosing;
  private String outputName;

  FileExport(MainActivity screen, String name, JSONObject request) {
    this.screen = screen;
    app = screen.app;
    auth = app.authGeneration;
    this.name = outputName = name;
    this.request = request;
  }

  private boolean valid() {
    return !cancelled && auth == app.authGeneration;
  }

  void cancel() {
    cancelled = true;
    if (screen.pendingSave == this) screen.pendingSave = null;
    if (staged != null) app.disk.execute(staged::close);
  }

  void start() {
    LinearLayout panel = screen.sheet(str(R.string.download));
    Dialog dialog = screen.sheet;
    TextView info = screen.description(panel, str(R.string.receiving_file_from_pc));
    dialog.setOnDismissListener(
        d -> {
          if (screen.sheet == d) screen.sheet = null;
          if (!choosing) cancel();
        });
    Wire.Progress progress =
        new Wire.Progress() {
          long last;

          public boolean cancelled() {
            return !valid();
          }

          public void reconnecting() {
            app.ui.post(
                () -> {
                  if (screen.sheet == dialog && valid())
                    info.setText(R.string.transfer_reconnecting);
                });
          }

          public void update(long size, long total) {
            if (SystemClock.elapsedRealtime() - last < 380 && size < total) return;
            last = SystemClock.elapsedRealtime();
            app.ui.post(
                () -> {
                  if (screen.sheet == dialog && valid())
                    info.setText(screen.percent(str(R.string.to_phone), size, total));
                });
          }
        };
    app.pool.execute(
        () -> {
          try {
            ExportFile file =
                ExportFile.prepare(
                    app.getCacheDir(),
                    request.optLong("size", -1),
                    this::valid,
                    out -> app.api.download(request, out, false, progress));
            app.ui.post(
                () -> {
                  staged = file;
                  if (!valid() || screen.sheet != dialog || !screen.alive()) {
                    cancel();
                    return;
                  }
                  if (app.active == screen) choose();
                  else {
                    info.setText(name);
                    screen.primary(panel, str(R.string.choose_destination), this::choose);
                  }
                });
          } catch (Exception e) {
            app.ui.post(
                () -> {
                  if (auth != app.authGeneration) return;
                  if (e instanceof Api.Error && ((Api.Error) e).status == 401) {
                    app.disconnect();
                    return;
                  }
                  if (!valid() || screen.sheet != dialog || !screen.alive()) return;
                  info.setText(
                      e instanceof ExportFile.Space
                          ? str(R.string.export_space)
                          : e instanceof EOFException
                              ? str(R.string.incomplete_download)
                              : explain(e));
                  screen.primary(panel, str(R.string.retry), () -> screen.saveTo(name, request));
                });
          }
        });
  }

  private void choose() {
    if (!valid() || choosing || staged == null) return;
    choosing = true;
    screen.closeSheet();
    String ext = MimeTypeMap.getFileExtensionFromUrl(Uri.encode(name));
    String mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase(Locale.ROOT));
    Intent create =
        new Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_TITLE, name)
            .setType(mime == null ? "application/octet-stream" : mime);
    try {
      screen.startActivityForResult(create, SAVE);
    } catch (RuntimeException e) {
      cancel();
      screen.hint(str(R.string.could_not_open_the_save));
    }
  }

  private OutputStream destination(Uri uri) throws IOException {
    ContentResolver resolver = app.getContentResolver();
    // A provider can return an existing URI even from CREATE_DOCUMENT. Never delete
    // an arbitrary URI or truncate a document that already has contents.
    long size = -1;
    try (Cursor c =
        resolver.query(
            uri,
            new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
            null,
            null,
            null)) {
      if (c != null && c.moveToFirst()) {
        int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
        int s = c.getColumnIndex(OpenableColumns.SIZE);
        if (n >= 0 && !c.isNull(n)) outputName = c.getString(n);
        if (s >= 0 && !c.isNull(s)) size = c.getLong(s);
      }
    }
    if (size < 0) {
      try (InputStream in = resolver.openInputStream(uri)) {
        if (in == null || in.read() != -1) throw new FileNotFoundException();
      }
    } else if (size > 0) throw new FileNotFoundException();
    if (!valid()) throw new InterruptedIOException();
    return resolver.openOutputStream(uri, "w");
  }

  void result(int result, Intent data) {
    Uri uri = data == null ? null : data.getData();
    if (!valid()
        || !choosing
        || result != Activity.RESULT_OK
        || uri == null
        || !"content".equals(uri.getScheme())) {
      cancel();
      return;
    }
    screen.pendingSave = null;
    LinearLayout panel = screen.sheet(str(R.string.download));
    Dialog dialog = screen.sheet;
    TextView info = screen.description(panel, str(R.string.export_writing));
    app.pool.execute(
        () -> {
          boolean success = false;
          try (ExportFile file = staged) {
            file.publish(() -> destination(uri));
            success = true;
          } catch (IOException | RuntimeException ignored) {
            // No ownership proof on the returned URI. Leave the user's other files intact.
          }
          boolean saved = success;
          app.ui.post(
              () -> {
                if (!screen.alive() || !valid()) return;
                if (saved) {
                  if (screen.sheet == dialog) screen.closeSheet();
                  screen.hint(str(R.string.file_saved));
                } else {
                  String message = screen.getString(R.string.export_failed, outputName);
                  if (screen.sheet == dialog) info.setText(message);
                  else screen.hint(message);
                }
              });
        });
  }
}
