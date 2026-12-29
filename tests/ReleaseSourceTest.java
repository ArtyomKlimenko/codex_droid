package io.github.codexdroid;

import java.io.*;
import java.net.URL;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Exercise the download policy without using a phone, the network or a signing key. */
public final class ReleaseSourceTest {
  private static void packaged(String name, String content, boolean valid) throws IOException {
    File apk = File.createTempFile("update-test", ".apk");
    try {
      try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(content.getBytes("UTF-8"));
      }
      try {
        String metadata = ReleaseSource.packaged(apk);
        assert valid && metadata.equals(content);
      } catch (IOException e) {
        if (valid) throw e;
      }
    } finally {
      apk.delete();
    }
  }

  private static void rejectLength(int size) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try {
      ReleaseSource.copy(new ByteArrayInputStream(new byte[size]), out, 8, (n, total) -> {});
      throw new AssertionError("Unexpected APK length accepted");
    } catch (IOException expected) {
      assert out.size() <= 8;
    }
  }

  public static void main(String[] args) throws Exception {
    String entry = "res/raw/droid_release.json";
    packaged(entry, "{\"channel\":\"release\"}", true);
    packaged("other.json", "{}", false);
    packaged(entry, new String(new char[4097]), false);
    String hash = String.join("", java.util.Collections.nCopies(64, "a"));
    assert ReleaseSource.valid("1.2.0", 3, 100, hash);
    assert !ReleaseSource.valid("1.2.0-rc", 3, 100, hash);
    assert !ReleaseSource.valid("../v1", 3, 100, hash);
    assert !ReleaseSource.valid("1.2.0", 0, 100, hash);
    assert !ReleaseSource.valid("1.2.0", 3, 0, hash);
    assert !ReleaseSource.valid("1.2.0", 3, ReleaseSource.MAX_APK + 1, hash);
    assert !ReleaseSource.valid("1.2.0", 3, 200, hash.substring(1));
    URL asset =
        new URL(
            "https://github.com/ArtyomKlimenko/codex_droid/releases/download/v1.2.0/update.json");
    assert ReleaseSource.allowed(asset, true);
    assert !ReleaseSource.allowed(asset, false);
    assert ReleaseSource.allowed(
        new URL("https://release-assets.githubusercontent.com/file?signature=value"), false);
    for (String url :
        new String[] {
          "http://objects.githubusercontent.com/file",
          "https://objects.githubusercontent.com.example.org/file",
          "https://github.com/other/project/releases/download/v1.2.0/update.json",
          "https://example.org@objects.githubusercontent.com/file",
          "https://objects.githubusercontent.com:8443/file",
          "https://127.0.0.1/update.json"
        }) assert !ReleaseSource.allowed(new URL(url), true);
    rejectLength(7);
    rejectLength(9);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ReleaseSource.copy(
        new ByteArrayInputStream(new byte[8]),
        out,
        8,
        (n, total) -> {
          assert n == total;
        });
    assert out.size() == 8;
  }
}
