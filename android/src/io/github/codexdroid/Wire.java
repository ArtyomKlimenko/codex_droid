package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.str;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/**
 * Small restartable ranges for mobile networks. At most three in flight, ordered writes to private
 * storage.
 */
final class Wire {
  static final int BLOCK = 11264, PARALLEL = 3, JSON_LIMIT = 4 * 1024 * 1024;
  static final int SMALL = 65536, NORMAL = 262144;
  static final String BLOCK_HEADER = "X-Droid-Block";
  private static final String ID = "X-Droid-Id", TOTAL = "X-Droid-Total", OFFSET = "X-Droid-Offset";
  private final Api api;
  private final ThreadPoolExecutor pool =
      new ThreadPoolExecutor(
          0,
          PARALLEL,
          15,
          TimeUnit.SECONDS,
          new SynchronousQueue<Runnable>(),
          new ThreadPoolExecutor.CallerRunsPolicy());

  Wire(Api api) {
    this.api = api;
  }

  interface Progress {
    void update(long bytes, long total);

    default void reconnecting() {}

    default boolean cancelled() {
      return false;
    }
  }

  interface Operation<T> {
    T attempt() throws Exception;
  }

  private <T> T retry(String owner, Progress progress, Operation<T> action) throws Exception {
    long started = System.nanoTime();
    for (int i = 0; ; i++) {
      if (Thread.currentThread().isInterrupted()
          || !owner.equals(api.token)
          || progress != null && progress.cancelled()) throw new InterruptedIOException();
      try {
        return action.attempt();
      } catch (IOException e) {
        int status = e instanceof Api.Error ? ((Api.Error) e).status : 0;
        long delay =
            TransferPolicy.retryDelay(e, status, i, (System.nanoTime() - started) / 1000000);
        if (delay < 0) throw e;
        if (progress != null) progress.reconnecting();
        Thread.sleep(delay);
      }
    }
  }

  static <T> T next(ArrayDeque<Future<T>> queue) throws Exception {
    try {
      return queue.removeFirst().get();
    } catch (ExecutionException e) {
      if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
      throw new IOException();
    }
  }

  static int header(HttpsURLConnection c, String name) throws IOException {
    int n = c.getHeaderFieldInt(name, -1);
    if (n < 0) throw new IOException("Missing response size");
    return n;
  }

  private int checkedBlock(int block) throws Api.Error {
    if (block != BLOCK && block != SMALL && block != NORMAL)
      throw new Api.Error(409, str(R.string.update_codex_droid_to_continue));
    return block;
  }

  private void part(String key, int start, byte[] buf, int block) throws Exception {
    HttpsURLConnection c = api.connect("part");
    try {
      c.setRequestProperty("Content-Type", "application/octet-stream");
      c.setRequestProperty(ID, key);
      c.setRequestProperty(BLOCK_HEADER, Integer.toString(block));
      c.setRequestProperty(OFFSET, String.valueOf(start));
      c.setFixedLengthStreamingMode(buf.length);
      try (OutputStream out = c.getOutputStream()) {
        out.write(buf);
      }
      read(api.check(c), 4096);
    } finally {
      c.disconnect();
    }
  }

  JSONObject stage(InputStream stream, String name, long length, String kind, Progress progress)
      throws Exception {
    String owner = api.token;
    JSONObject meta = api.call("begin", obj("kind", kind));
    String key = meta.getString("id");
    int limit =
        kind.equals("voice")
            ? 12 * 1024 * 1024
            : kind.equals("json") ? 1024 * 1024 : 25 * 1024 * 1024;
    int block = checkedBlock(meta.optInt("block"));
    ArrayDeque<Future<Integer>> queue = new ArrayDeque<>();
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    int total = 0, sent = 0;
    try {
      while (true) {
        byte[] buf = new byte[block];
        int n = 0;
        while (n < buf.length) {
          int k = stream.read(buf, n, buf.length - n);
          if (k < 0) break;
          if (k == 0) throw new IOException();
          n += k;
        }
        if (n == 0) break;
        if (total + n > limit) throw new Api.Error(413, str(R.string.file_too_large));
        sha.update(buf, 0, n);
        final byte[] body = n == buf.length ? buf : Arrays.copyOf(buf, n);
        int start = total;
        total += n;
        queue.add(
            pool.submit(
                () ->
                    retry(
                        owner,
                        progress,
                        () -> {
                          part(key, start, body, block);
                          return body.length;
                        })));
        if (queue.size() >= PARALLEL) {
          sent += next(queue);
          if (progress != null) progress.update(sent, length);
        }
        if (n < block) break;
      }
      while (!queue.isEmpty()) {
        sent += next(queue);
        if (progress != null) progress.update(sent, length);
      }
      if (total == 0 || length > 0 && total != length)
        throw new Api.Error(409, str(R.string.check_the_file_size_and));
      return obj("id", key, "name", name, "size", total, "sha256", hex(sha.digest()));
    } catch (Exception e) {
      for (Future<?> f : queue) f.cancel(true);
      try {
        if (owner.equals(api.token)) api.call("abort", obj("id", key));
      } catch (Exception ignored) {
      }
      throw e;
    }
  }

  static final class Part {
    final int total, block;
    final byte[] bytes;

    Part(int total, byte[] bytes, int block) {
      this.block = block;
      this.total = total;
      this.bytes = bytes;
    }
  }

  private Part fetch(String op, JSONObject args, int start, int expected, int requested)
      throws Exception {
    HttpsURLConnection c = api.connect(op);
    try {
      c.setRequestProperty("Connection", "close");
      c.setRequestProperty("X-Droid-Mobile", "1");
      c.setRequestProperty(BLOCK_HEADER, Integer.toString(requested));
      JSONObject request = new JSONObject(args.toString());
      request.put("offset", start);
      api.post(c, request);
      try (InputStream in = api.check(c)) {
        int total = header(c, TOTAL);
        int block = checkedBlock(c.getHeaderFieldInt(BLOCK_HEADER, BLOCK));
        if (start != header(c, OFFSET)
            || start > 0 && block != requested
            || expected >= 0 && expected != total
            || total > 52 * 1024 * 1024
            || total < start) throw new Api.Error(409, str(R.string.the_file_changed_reopen_the));
        int size = Math.min(block, total - start);
        ByteArrayOutputStream out = new ByteArrayOutputStream(size);
        if (copy(in, out, size, null) != size) throw new EOFException();
        return new Part(total, out.toByteArray(), block);
      }
    } finally {
      c.disconnect();
    }
  }

  private void rest(
      String owner,
      String op,
      JSONObject args,
      int start,
      int total,
      int block,
      OutputStream out,
      MessageDigest sha,
      Progress progress)
      throws Exception {
    ArrayDeque<Future<Part>> queue = new ArrayDeque<>();
    int received = start;
    try {
      while (received < total) {
        while (start < total && queue.size() < PARALLEL) {
          int offset = start;
          start += block;
          queue.add(
              pool.submit(
                  () -> retry(owner, progress, () -> fetch(op, args, offset, total, block))));
        }
        Part part = next(queue);
        out.write(part.bytes);
        received += part.bytes.length;
        if (sha != null) sha.update(part.bytes);
        if (progress != null) progress.update(received, total);
      }
    } finally {
      for (Future<?> f : queue) f.cancel(true);
    }
  }

  JSONObject response(HttpsURLConnection c) throws Exception {
    try (InputStream in = api.check(c)) {
      if (!"gzip".equals(c.getHeaderField("X-Droid-Encoding")))
        return new JSONObject(read(in, JSON_LIMIT));
      int total = header(c, TOTAL);
      int block = checkedBlock(c.getHeaderFieldInt(BLOCK_HEADER, BLOCK));
      String key = c.getHeaderField(ID);
      if (total > JSON_LIMIT) throw new Api.Error(413, str(R.string.reply_too_large_check_chat));
      ByteArrayOutputStream out = new ByteArrayOutputStream(total);
      if (copy(in, out, block, null) != Math.min(total, block)) throw new EOFException();
      if (total > block)
        rest(api.token, "packet", obj("id", key), block, total, block, out, null, null);
      return new JSONObject(
          read(new GZIPInputStream(new ByteArrayInputStream(out.toByteArray())), JSON_LIMIT));
    }
  }

  void download(JSONObject data, OutputStream out, boolean apk, Progress progress)
      throws Exception {
    String op = apk ? "apk" : "download";
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    if (!apk)
      sha.update(
          (data.getString("chat") + "\0" + data.getString("name") + "\0")
              .getBytes(StandardCharsets.UTF_8));
    String owner = api.token;
    Part first = retry(owner, progress, () -> fetch(op, data, 0, -1, api.block));
    out.write(first.bytes);
    sha.update(first.bytes);
    if (progress != null) progress.update(first.bytes.length, first.total);
    rest(owner, op, data, first.bytes.length, first.total, first.block, out, sha, progress);
    String actual = hex(sha.digest());
    boolean ok =
        apk
            ? actual.equals(data.optString("sha256"))
            : actual.substring(0, 32).equals(data.optString("file"));
    if (!ok) throw new Api.Error(409, str(R.string.incomplete_or_changed_file_download));
  }
}
