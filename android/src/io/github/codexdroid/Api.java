package io.github.codexdroid;

import static io.github.codexdroid.DroidApp.str;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.net.ssl.*;
import org.json.*;

final class Api implements DraftStore.Cache {
  static JSONObject obj(Object... pairs) {
    try {
      JSONObject value = new JSONObject();
      for (int i = 0; i < pairs.length; i += 2) value.put((String) pairs[i], pairs[i + 1]);
      return value;
    } catch (JSONException ex) {
      throw new IllegalArgumentException(ex);
    }
  }

  static JSONArray array(JSONObject json, String key) {
    JSONArray value = json == null ? null : json.optJSONArray(key);
    return value == null ? new JSONArray() : value;
  }

  static String hex(byte[] data) {
    char[] result = new char[data.length * 2];
    String digits = "0123456789abcdef";
    for (int i = 0; i < data.length; ++i) {
      result[i * 2] = digits.charAt((data[i] >> 4) & 15);
      result[i * 2 + 1] = digits.charAt(data[i] & 15);
    }
    return new String(result);
  }

  static final class Error extends IOException {
    final int status;

    Error(int code, String message) {
      super(message);
      status = code;
    }
  }

  static String explain(Exception e) {
    if (e instanceof Error) return e.getMessage();
    if (TransferPolicy.identityFailure(e)) return str(R.string.cannot_verify_this_pc_check);
    if (e instanceof SocketTimeoutException) return str(R.string.the_pc_timed_out_refresh);
    if (e instanceof FileNotFoundException || e instanceof SecurityException)
      return str(R.string.file_unavailable_select_it_again);
    if (e instanceof IOException) return str(R.string.cannot_reach_the_pc_check);
    return str(R.string.could_not_read_the_response);
  }

  private final Context context;
  private final Wire wire = new Wire(this);
  volatile boolean mobile;
  volatile int block;
  private volatile Peer peer;
  volatile int routeVersion;
  private volatile HttpsURLConnection poll;
  volatile Demo demo;
  volatile boolean pairing;

  boolean connected() {
    return demo != null || !token.isEmpty();
  }

  private final File cache;
  private static final String ALIAS = "droid.installation.v1";
  private SecretKey key;
  volatile String token = "";

  Api(Context c) {
    context = c;
    SharedPreferences settings = c.getSharedPreferences("settings", Context.MODE_PRIVATE);
    mobile = settings.getBoolean("mobile", true);
    int savedBlock = settings.getInt("blockSize", Wire.NORMAL);
    block = savedBlock == Wire.BLOCK || savedBlock == Wire.SMALL ? savedBlock : Wire.NORMAL;
    cache = new File(c.getNoBackupFilesDir(), "box");
    cache.mkdirs();
  }

  private synchronized SecretKey key() throws GeneralSecurityException, IOException {
    if (key != null) return key;
    KeyStore store = KeyStore.getInstance("AndroidKeyStore");
    store.load(null);
    if (!store.containsAlias(ALIAS)) {
      KeyGenerator gen =
          KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
      gen.init(
          new KeyGenParameterSpec.Builder(
                  ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
              .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
              .setKeySize(256)
              .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
              .build());
      key = gen.generateKey();
    } else key = (SecretKey) store.getKey(ALIAS, null);
    return key;
  }

  private File location(String tag) throws GeneralSecurityException {
    return new File(
        cache,
        hex(MessageDigest.getInstance("SHA-256").digest(tag.getBytes(StandardCharsets.UTF_8))));
  }

  synchronized void put(String tag, String data) throws Exception {
    File path = location(tag);
    AtomicFile file = new AtomicFile(path);
    if (data.isEmpty()) {
      file.delete();
      return;
    }
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.ENCRYPT_MODE, key());
    cipher.updateAAD(tag.getBytes(StandardCharsets.UTF_8));
    byte[] iv = cipher.getIV(), bytes = cipher.doFinal(data.getBytes(StandardCharsets.UTF_8));
    if (iv.length != 12) throw new GeneralSecurityException();
    FileOutputStream out = file.startWrite();
    try {
      out.write(iv);
      out.write(bytes);
      file.finishWrite(out);
    } catch (Exception e) {
      file.failWrite(out);
      throw e;
    }
  }

  @Override
  public void write(String tag, String data) throws Exception {
    put(tag, data);
  }

  @Override
  public synchronized String read(String tag) throws Exception {
    AtomicFile f = new AtomicFile(location(tag));
    if (!f.getBaseFile().exists() && !new File(f.getBaseFile() + ".bak").exists()) return "";
    byte[] data = f.readFully();
    Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
    cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, data, 0, 12));
    cipher.updateAAD(tag.getBytes(StandardCharsets.UTF_8));
    return new String(cipher.doFinal(data, 12, data.length - 12), StandardCharsets.UTF_8);
  }

  long modified(String tag) throws GeneralSecurityException {
    return location(tag).lastModified();
  }

  String get(String tag) {
    if (demo != null) return "";
    try {
      return read(tag);
    } catch (Exception e) {
      return "";
    }
  }

  synchronized void clear() {
    token = "";
    peer = null;
    File[] files = cache.listFiles();
    if (files != null) for (File file : files) file.delete();
    try {
      KeyStore store = KeyStore.getInstance("AndroidKeyStore");
      store.load(null);
      store.deleteEntry(ALIAS);
    } catch (Exception ignored) {
    }
    key = null;
  }

  void loadToken() {
    try {
      JSONObject profile = new JSONObject(get("device"));
      Peer selected = Peer.load(profile);
      String key = profile.getString("token");
      if (!key.matches("[0-9a-f]{64}")) return;
      peer = selected;
      token = key;
    } catch (Exception ignored) {
      token = "";
      peer = null;
    }
  }

  String address() {
    if (demo != null) return str(R.string.demo_status);
    Peer current = peer;
    return current == null ? "" : current.address;
  }

  synchronized JSONObject pair(JSONObject info, String code) throws Exception {
    try {
      return enroll(info, code);
    } finally {
      pairing = false;
    }
  }

  private JSONObject enroll(JSONObject info, String code) throws Exception {
    byte[] random = new byte[32];
    new SecureRandom().nextBytes(random);
    String secret = hex(random);
    peer = Peer.load(info);
    try {
      JSONObject result = call("pair", obj("code", code, "secret", secret));
      if (!result.optBoolean("ok")) throw new Error(403, str(R.string.get_a_new_code_from));
      put(
          "device",
          obj("address", peer.address, "cert", info.getString("cert"), "token", secret).toString());
      token = secret;
      return result;
    } finally {
      if (token.isEmpty()) peer = null;
    }
  }

  /** Re-route a paired installation without erasing its drafts or rotating the phone credential. */
  JSONObject changeAddress(String address, AtomicBoolean closed) throws Exception {
    Peer previous = peer;
    String secret = token;
    if (previous == null || secret.isEmpty() || demo != null || closed.get())
      throw new Error(409, str(R.string.connect_this_phone_first));
    JSONObject info = Peer.inspect(address);
    Peer candidate = Peer.load(info);
    // The unauthenticated probe transmits no HTTP data. Only the original PC
    // key may move this phone to another TLS name, even if a DNS entry changes.
    if (!previous.samePC(candidate)) throw new Error(409, str(R.string.different_pc));
    if (closed.get() || previous != peer || !secret.equals(token))
      throw new Error(409, str(R.string.route_not_confirmed));
    HttpsURLConnection c = candidate.open("sync");
    JSONObject snapshot;
    try {
      c.setInstanceFollowRedirects(false);
      c.setUseCaches(false);
      c.setConnectTimeout(10000);
      c.setReadTimeout(15000);
      c.setRequestMethod("POST");
      c.setRequestProperty("Accept-Language", DroidApp.locale().getLanguage());
      c.setRequestProperty("Content-Type", "application/json");
      c.setRequestProperty("Authorization", "Bearer " + secret);
      c.setDoOutput(true);
      c.setFixedLengthStreamingMode(2);
      try (OutputStream out = c.getOutputStream()) {
        out.write(new byte[] {'{', '}'});
      }
      if (c.getResponseCode() != 200) throw new Error(409, str(R.string.route_not_confirmed));
      snapshot = new JSONObject(read(c.getInputStream(), Wire.JSON_LIMIT));
      if (snapshot.optJSONArray("jobs") == null || !snapshot.has("version"))
        throw new Error(409, str(R.string.route_not_confirmed));
    } finally {
      c.disconnect();
    }
    HttpsURLConnection oldPoll;
    synchronized (this) {
      if (previous != peer || !secret.equals(token) || demo != null || closed.get())
        throw new Error(409, str(R.string.route_not_confirmed));
      put(
          "device",
          obj("address", candidate.address, "cert", info.getString("cert"), "token", secret)
              .toString());
      oldPoll = poll;
      peer = candidate;
      routeVersion++;
    }
    // Let the watcher start a new long poll immediately at the verified address.
    if (oldPoll != null) oldPoll.disconnect();
    return snapshot;
  }

  HttpsURLConnection connect(String op) throws Exception {
    Peer current = peer;
    String secret = token;
    if (current == null || current != peer || demo != null)
      throw new Error(401, str(R.string.connect_this_phone_first));
    HttpsURLConnection c = current.open(op);
    c.setRequestMethod("POST");
    c.setRequestProperty("Accept-Language", DroidApp.locale().getLanguage());
    c.setDoOutput(true);
    c.setInstanceFollowRedirects(false);
    c.setUseCaches(false);
    c.setConnectTimeout(12000);
    c.setReadTimeout(
        op.equals("voice") || op.equals("finish")
            ? 180000
            : op.equals("sync") ? 32000 : op.equals("packet") || op.equals("part") ? 16000 : 65000);
    if (mobile || op.equals("packet") || op.equals("part")) {
      c.setRequestProperty("Connection", "close");
      c.setRequestProperty("X-Droid-Mobile", "1");
      c.setRequestProperty(Wire.BLOCK_HEADER, Integer.toString(block));
    }
    c.setRequestProperty("User-Agent", "Droid/1 Android");
    if (!"pair".equals(op)) {
      if (secret.isEmpty()) throw new Error(401, str(R.string.connect_this_phone_first));
      c.setRequestProperty("Authorization", "Bearer " + secret);
    }
    return c;
  }

  static long copy(InputStream src, OutputStream target, long limit, MessageDigest digest)
      throws Exception {
    return copy(src, target, limit, digest, null, -1);
  }

  static long copy(
      InputStream src,
      OutputStream target,
      long limit,
      MessageDigest digest,
      Wire.Progress progress,
      long expected)
      throws Exception {
    byte[] buf = new byte[32768];
    long size = 0;
    int n;
    while ((n = src.read(buf)) != -1) {
      size += n;
      if (size > limit) throw new Error(413, str(R.string.file_too_large));
      if (digest != null) digest.update(buf, 0, n);
      target.write(buf, 0, n);
      if (progress != null && size < expected) progress.update(size, expected);
    }
    return size;
  }

  static String read(InputStream src, long limit) throws Exception {
    if (src == null) return "";
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try (InputStream in = src) {
      copy(in, buf, limit, null);
    }
    return buf.toString("UTF-8");
  }

  void post(HttpsURLConnection c, JSONObject data) throws Exception {
    byte[] body = data.toString().getBytes(StandardCharsets.UTF_8);
    if (mobile && body.length > Wire.BLOCK) {
      JSONObject transfer =
          wire.stage(new ByteArrayInputStream(body), "query", body.length, "json", null);
      c.setRequestProperty("X-Droid-Packed", "1");
      body = transfer.toString().getBytes(StandardCharsets.UTF_8);
    }
    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
    c.setFixedLengthStreamingMode(body.length);
    try (OutputStream out = c.getOutputStream()) {
      out.write(body);
    }
  }

  InputStream check(HttpsURLConnection c) throws Exception {
    int status = c.getResponseCode();
    if (status != 200) {
      String error = str(R.string.request_failed_prefix) + status + ").";
      try {
        error = new JSONObject(read(c.getErrorStream(), 12288)).optString("error", error);
      } catch (Exception ignored) {
      }
      throw new Error(status, error);
    }
    return c.getInputStream();
  }

  JSONObject call(String op, JSONObject data) throws Exception {
    Demo sandbox = demo;
    if (sandbox != null) return sandbox.call(op, data);
    HttpsURLConnection c = connect(op);
    if ("sync".equals(op) && data.optBoolean("wait")) poll = c;
    try {
      post(c, data);
      return wire.response(c);
    } catch (Error error) {
      if ("home".equals(op) && error.status == 413)
        throw new Error(413, str(R.string.large_library));
      throw error;
    } finally {
      if (poll == c) poll = null;
      c.disconnect();
    }
  }

  JSONObject upload(InputStream in, String name, long size, boolean speech, Wire.Progress progress)
      throws Exception {
    if (mobile && (size < 1 || size > Wire.BLOCK))
      return call("finish", wire.stage(in, name, size, speech ? "voice" : "upload", progress));
    HttpsURLConnection c = connect(speech ? "voice" : "upload");
    try {
      c.setRequestProperty("Content-Type", "application/octet-stream");
      c.setRequestProperty("X-File-Name", Uri.encode(name));
      if (size > 0) c.setFixedLengthStreamingMode(size);
      else c.setChunkedStreamingMode(32768);
      try (OutputStream out = c.getOutputStream()) {
        copy(in, out, 25L * 1024 * 1024, null);
      }
      return new JSONObject(read(check(c), 1024 * 512));
    } finally {
      c.disconnect();
    }
  }

  void download(JSONObject data, OutputStream out, boolean apk, Wire.Progress progress)
      throws Exception {
    if (mobile) {
      wire.download(data, out, apk, progress);
      return;
    }
    HttpsURLConnection c = connect(apk ? "apk" : "download");
    try {
      post(c, data);
      try (InputStream in = check(c)) {
        long expected = c.getContentLengthLong();
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        if (!apk)
          digest.update(
              (data.getString("chat") + "\0" + data.getString("name") + "\0")
                  .getBytes(StandardCharsets.UTF_8));
        long size = copy(in, out, 52L * 1024 * 1024, digest, progress, expected);
        if (expected != size) throw new Error(500, str(R.string.incomplete_download));
        String actual = hex(digest.digest());
        if (apk
            ? !actual.equals(data.optString("sha256"))
            : !actual.substring(0, 32).equals(data.optString("file")))
          throw new Error(409, str(R.string.the_file_changed_download_it));
        if (progress != null) progress.update(size, size);
      }
    } finally {
      c.disconnect();
    }
  }
}
