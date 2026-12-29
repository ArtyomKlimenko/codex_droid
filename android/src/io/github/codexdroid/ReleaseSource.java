package io.github.codexdroid;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import javax.net.ssl.HttpsURLConnection;

/** Anonymous reads from our release assets only. No bridge headers, URLs or TLS settings. */
final class ReleaseSource {
  private static final String ROOT = "/ArtyomKlimenko/codex_droid/releases/";
  private static final String BASE = "https://github.com" + ROOT;
  private static final String VERSION = "[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}";
  private static final int MAX_MANIFEST = 4096;
  static final long MAX_APK = 52L * 1024 * 1024;

  interface Progress {
    void update(long done, long total);
  }

  static boolean valid(String version, long code, long size, String digest) {
    return version.matches(VERSION)
        && code > 0
        && code <= 2100000000
        && size > 0
        && size <= MAX_APK
        && digest.matches("[0-9a-f]{64}");
  }

  static String latest() throws IOException {
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    fetch(new URL(BASE + "latest/download/update.json"), data, MAX_MANIFEST, null);
    return data.toString(StandardCharsets.UTF_8.name());
  }

  static String packaged(File apk) throws IOException {
    try (ZipFile zip = new ZipFile(apk)) {
      ZipEntry entry = zip.getEntry("res/raw/droid_release.json");
      if (entry == null || entry.getSize() > MAX_MANIFEST) throw new IOException();
      try (InputStream in = zip.getInputStream(entry)) {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        copy(in, data, MAX_MANIFEST, null);
        return data.toString(StandardCharsets.UTF_8.name());
      }
    }
  }

  static void download(String version, long size, OutputStream out, Progress progress)
      throws IOException {
    if (!version.matches(VERSION) || size <= 0 || size > MAX_APK) throw new IOException();
    fetch(new URL(BASE + "download/v" + version + "/Codex-Droid.apk"), out, size, progress);
  }

  // GitHub resolves "latest" to a versioned asset, then redirects to its storage host.
  static boolean allowed(URL url, boolean manifest) {
    if (!"https".equals(url.getProtocol())
        || url.getUserInfo() != null
        || url.getRef() != null
        || (url.getPort() != -1 && url.getPort() != 443)) return false;
    String host = url.getHost();
    if (host.equals("github.com"))
      return manifest
          && url.getQuery() == null
          && url.getPath().matches(ROOT + "download/v" + VERSION + "/update\\.json");
    return host.equals("release-assets.githubusercontent.com")
        || host.equals("objects.githubusercontent.com")
        || host.equals("github-releases.githubusercontent.com");
  }

  private static void fetch(URL url, OutputStream out, long limit, Progress progress)
      throws IOException {
    for (int hop = 0; hop <= 4; hop++) {
      HttpsURLConnection c = (HttpsURLConnection) url.openConnection();
      try {
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        c.setConnectTimeout(8000);
        c.setReadTimeout(15000);
        c.setRequestProperty("User-Agent", "Codex-Droid-Updater");
        c.setRequestProperty("Accept-Encoding", "identity");
        int status = c.getResponseCode();
        if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
          String location = c.getHeaderField("Location");
          if (location == null) throw new IOException();
          url = new URL(url, location);
          if (!allowed(url, progress == null)) throw new IOException();
          continue;
        }
        if (status != 200 || c.getContentLengthLong() > limit) throw new IOException();
        try (InputStream in = c.getInputStream()) {
          copy(in, out, limit, progress);
        }
        return;
      } finally {
        c.disconnect();
      }
    }
    throw new IOException();
  }

  static void copy(InputStream in, OutputStream out, long limit, Progress progress)
      throws IOException {
    byte[] buf = new byte[16384];
    long count = 0;
    for (int n; (n = in.read(buf)) != -1; ) {
      count += n;
      if (count > limit || Thread.currentThread().isInterrupted()) throw new IOException();
      out.write(buf, 0, n);
      if (progress != null) progress.update(count, limit);
    }
    if (progress != null && count != limit) throw new EOFException();
  }
}
