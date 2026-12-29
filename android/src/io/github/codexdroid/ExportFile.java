package io.github.codexdroid;

import java.io.*;

/** No provider is opened until the network transfer, length and digest checks have finished. */
final class ExportFile implements AutoCloseable {
  static final long LIMIT = 50_000_000L;
  private static final long RESERVE = 4L * 1024 * 1024;

  interface Allowed {
    boolean check();
  }

  interface Download {
    void verified(OutputStream out) throws Exception;
  }

  interface Destination {
    OutputStream open() throws IOException;
  }

  static final class Space extends IOException {}

  private final File path;
  private final long size;
  private final Allowed allowed;

  private ExportFile(File path, long size, Allowed allowed) {
    this.path = path;
    this.size = size;
    this.allowed = allowed;
  }

  static void purge(File cache) {
    File[] files = new File(cache, "exports").listFiles();
    if (files != null)
      for (File file : files)
        if (file.getName().startsWith("save-") && file.getName().endsWith(".part")) file.delete();
  }

  private static void check(Allowed allowed) throws InterruptedIOException {
    if (!allowed.check() || Thread.currentThread().isInterrupted())
      throw new InterruptedIOException();
  }

  static ExportFile prepare(File cache, long expected, Allowed allowed, Download download)
      throws Exception {
    check(allowed);
    File dir = new File(cache, "exports");
    if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory()) throw new Space();
    long budget = Math.min(LIMIT, dir.getUsableSpace() - RESERVE);
    if (budget < 0 || expected > budget) throw new Space();
    File file;
    try {
      file = File.createTempFile("save-", ".part", dir);
    } catch (IOException e) {
      throw new Space();
    }
    boolean ready = false;
    try {
      try (FileOutputStream stream = new FileOutputStream(file)) {
        download.verified(
            new OutputStream() {
              long count;

              @Override
              public void write(int one) throws IOException {
                write(new byte[] {(byte) one}, 0, 1);
              }

              @Override
              public void write(byte[] buffer, int start, int length) throws IOException {
                check(allowed);
                if ((count += length) > budget) throw new Space();
                try {
                  stream.write(buffer, start, length);
                } catch (IOException e) {
                  throw new Space();
                }
              }
            });
        try {
          stream.getFD().sync();
        } catch (IOException e) {
          throw new Space();
        }
      }
      check(allowed);
      long actual = file.length();
      if (!file.isFile() || (expected >= 0 && expected != actual)) throw new EOFException();
      ready = true;
      return new ExportFile(file, actual, allowed);
    } finally {
      if (!ready) file.delete();
    }
  }

  void publish(Destination destination) throws IOException {
    check(allowed);
    try (InputStream source = new FileInputStream(path)) {
      if (path.length() != size) throw new EOFException();
      try (OutputStream out = destination.open()) {
        if (out == null) throw new FileNotFoundException();
        byte[] buffer = new byte[32768];
        long written = 0;
        int n;
        while ((n = source.read(buffer)) != -1) {
          check(allowed);
          out.write(buffer, 0, n);
          written += n;
        }
        check(allowed);
        if (written != size) throw new EOFException();
        out.flush();
      }
    }
  }

  @Override
  public void close() {
    path.delete();
  }
}
