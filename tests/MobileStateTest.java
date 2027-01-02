package io.github.codexdroid;

import java.io.*;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;

public final class MobileStateTest {
  static class Cache implements DraftStore.Cache {
    final HashMap<String, String> data = new HashMap<>();
    boolean fail;

    public String read(String key) {
      return data.getOrDefault(key, "");
    }

    public void write(String key, String body) throws IOException {
      if (key.startsWith("draft.") && fail) throw new IOException("full");
      if (body.isEmpty()) data.remove(key);
      else data.put(key, body);
    }
  }

  static void drafts() throws Exception {
    assert DraftStore.key("", "", "folder").equals("new.folder");
    assert DraftStore.key("", "job1", "folder").equals("task.job1");
    assert DraftStore.key("chat1", "job1", "folder").equals("draft.chat1");
    assert DraftStore.accept("new.folder", "job1", "job1", "").equals("task.job1");
    assert DraftStore.accept("new.folder", "job1", "job1", "chat1").equals("draft.chat1");
    assert DraftStore.accept("new.folder", "job2", "job1", "chat1").equals("new.folder");
    assert DraftStore.accept("draft.other", "job1", "job1", "chat1").equals("draft.other");
    Cache cache = new Cache();
    cache.write("task.job1", "continuation + Plan + upload");
    cache.write("task.job2", "other continuation");
    cache.write("new.folder", "independent new chat");
    cache.fail = true;
    try {
      DraftStore.migrate(cache, "job1", "chat1");
      throw new AssertionError("disk failure");
    } catch (IOException expected) {
      assert !cache.read("task.job1").isEmpty();
    }
    cache.fail = false;
    assert DraftStore.migrate(cache, "job1", "chat1");
    assert cache.read("task.job1").isEmpty();
    assert cache.read("draft.chat1").equals("continuation + Plan + upload");
    assert !DraftStore.migrate(cache, "job1", "chat1");
    assert !DraftStore.migrate(cache, "job2", "");
    assert !DraftStore.migrate(cache, "", "chat2");
    assert DraftStore.migrate(cache, "job2", "chat2");
    assert cache.read("draft.chat2").equals("other continuation");
    cache.write("task.job3", "stale");
    assert !DraftStore.migrate(cache, "job3", "chat2");
    assert cache.read("draft.chat2").equals("other continuation");
    assert cache.read("conflict.job3").equals("stale");
    assert cache.read("new.folder").equals("independent new chat");
    assert DraftStore.transfer(cache, "job4", "new.folder", "draft.chat4", "edited before ack");
    assert cache.read("draft.chat4").equals("edited before ack");
    assert cache.read("new.folder").isEmpty();
  }

  static void newChats() {
    NewChats index = new NewChats();
    assert index.scan("");
    assert !index.scan("");
    assert index.scan("one");
    index.draft("", "Default draft", "", false, 5);
    index.draft("one", "Первый текст", "", false, 8);
    index.draft("two", "Photo", "", false, 6);
    index.draft("empty", "", "", false, 10);
    List<NewChats.Row> none = Collections.emptyList();
    java.util.Set<String> noChats = Collections.emptySet();
    List<NewChats.Row> rows = index.select(none, noChats, "", "", false);
    assert rows.size() == 3 && rows.get(0).folder.equals("one") && rows.get(2).folder.isEmpty();
    assert index.select(none, noChats, "", "пЕРВЫЙ", false).size() == 1;
    assert index.select(none, noChats, "one", "Photo", false).isEmpty();
    assert index.select(none, noChats, "", "", true).isEmpty();
    index.draft("one", "Sending", "request", true, 12);
    assert index.select(none, noChats, "one", "", false).get(0).state == NewChats.State.SENDING;
    NewChats.Row pending =
        new NewChats.Row("one", "Sending", "request", "", NewChats.State.STARTING, 12);
    rows = index.select(Collections.singleton(pending), noChats, "one", "", false);
    assert rows.size() == 1 && !rows.get(0).local();
    index.draft("one", "A different draft", "", false, 15);
    rows = index.select(Collections.singleton(pending), noChats, "one", "", false);
    assert rows.size() == 2 && rows.get(0).local();
    assert index.awaiting("request");
    index.confirm("request", "thread");
    assert !index.awaiting("request");
    rows = index.select(Arrays.asList(pending, pending), Collections.singleton("thread"), "one", "", false);
    assert rows.size() == 1 && rows.get(0).local();
    rows = index.select(Collections.singleton(pending), Collections.singleton("other"), "one", "", false);
    assert rows.size() == 2;
    NewChats.Row similar =
        new NewChats.Row("one", "Sending", "another", "", NewChats.State.STARTING, 12);
    rows = index.select(Arrays.asList(pending, similar), Collections.singleton("thread"), "one", "", false);
    assert rows.size() == 2 && rows.get(1) == similar;
    NewChats.Row assigned =
        new NewChats.Row("one", "Sending", "request", "thread", NewChats.State.RUNNING, 12);
    List<NewChats.Row> jobs = Arrays.asList(assigned, assigned);
    assert index.select(jobs, noChats, "one", "", false).size() == 2;
    rows = index.select(jobs, Collections.singleton("thread"), "one", "", false);
    assert rows.size() == 1 && rows.get(0).title.equals("A different draft");
    index.draft("one", "", "", false, 16);
    assert index.select(none, noChats, "one", "", false).isEmpty();
    index.clear();
    assert index.scan("") && index.select(none, noChats, "", "", false).isEmpty();
  }

  static void recentGroups() {
    RecentGroups groups = new RecentGroups();
    groups.add("a", "project1", "План");
    groups.add("b", "project2", "План");
    groups.add("c", "project1", "План");
    groups.add("d", "project1", "План на завтра");
    groups.add("e", "loose", "План");
    groups.add("f", "loose", "План");
    assert groups.visible("").equals(Arrays.asList("a", "b", "d", "e"));
    assert groups.count("a") == 2 && groups.count("b") == 1;
    assert groups.visible("a").equals(Arrays.asList("a", "c", "b", "d", "e"));
    groups.add("g", "project1", "План");
    assert groups.visible("a").equals(Arrays.asList("a", "c", "g", "b", "d", "e"));
    assert groups.count("a") == 3;
    assert groups.visible("e").equals(Arrays.asList("a", "b", "d", "e", "f"));
    groups = new RecentGroups();
    String truncated = String.join("", Collections.nCopies(180, "x"));
    groups.add("x", "project1", truncated);
    groups.add("y", "project1", truncated);
    groups.add("z", "", "Unknown");
    groups.add("q", "", "Unknown");
    assert groups.visible("").equals(Arrays.asList("x", "y", "z", "q"));
  }

  static void exports() throws Exception {
    File root = Files.createTempDirectory("droid-export").toFile();
    File existing = new File(root, "report.pdf");
    byte[] expected = new byte[6 * 1024 * 1024];
    new java.util.Random(1).nextBytes(expected);
    Files.write(existing.toPath(), new byte[] {1, 2, 3});
    for (int stop : new int[] {0, expected.length / 2, expected.length - 1, expected.length}) {
      try {
        ExportFile.prepare(
            root,
            expected.length,
            () -> true,
            out -> {
              out.write(expected, 0, stop);
              if (stop == expected.length) throw new IOException("hash mismatch");
            });
        throw new AssertionError("partial download");
      } catch (IOException expectedFailure) {
        assert new File(root, "exports").list().length == 0;
      }
    }
    try {
      ExportFile.prepare(root, ExportFile.LIMIT + 1, () -> true, out -> {});
      throw new AssertionError("oversized file");
    } catch (ExportFile.Space expectedFailure) {
    }
    boolean[] allowed = {true};
    try {
      ExportFile.prepare(
          root,
          -1,
          () -> allowed[0],
          out -> {
            out.write(42);
            allowed[0] = false;
            out.write(43);
          });
      throw new AssertionError("revocation");
    } catch (InterruptedIOException expectedFailure) {
    }
    assert new File(root, "exports").list().length == 0;
    try (ExportFile staged = ExportFile.prepare(root, -1, () -> true, out -> out.write(expected))) {
      ByteArrayOutputStream saved = new ByteArrayOutputStream();
      staged.publish(() -> saved);
      assert Arrays.equals(saved.toByteArray(), expected);
      try {
        staged.publish(
            () ->
                new OutputStream() {
                  public void write(int b) throws IOException {
                    throw new IOException("refused");
                  }
                });
        throw new AssertionError("write failure ignored");
      } catch (IOException expectedFailure) {
      }
    }
    assert new File(root, "exports").list().length == 0;
    ExportFile abandoned = ExportFile.prepare(root, 1, () -> true, out -> out.write(55));
    ExportFile.purge(root);
    try {
      abandoned.publish(
          () -> {
            throw new AssertionError("opened a destination after restart");
          });
      throw new AssertionError("stale temp");
    } catch (IOException expectedFailure) {
    }
    assert Arrays.equals(Files.readAllBytes(existing.toPath()), new byte[] {1, 2, 3});
    Files.delete(existing.toPath());
    Files.delete(new File(root, "exports").toPath());
    Files.delete(root.toPath());
  }

  static void updates() {
    UpdateState state = new UpdateState();
    int github = state.begin(true, 1, false);
    assert state.busy() && state.phase == UpdateState.Phase.DOWNLOADING;
    state.authChanged(2);
    state.authChanged(3);
    assert state.accepts(github, 3);
    assert state.verify(github, 3);
    assert state.finish(github, 3, true);
    assert !state.busy() && state.phase == UpdateState.Phase.READY;
    int check = state.begin(true, 3, true);
    assert !state.finish(github, 3, false);
    assert state.phase == UpdateState.Phase.VERIFYING;
    assert state.finish(check, 3, false);
    assert state.phase == UpdateState.Phase.ERROR && !state.busy();
    int pc = state.begin(false, 3, false);
    state.authChanged(4);
    assert !state.busy() && !state.accepts(pc, 4);
    assert !state.finish(pc, 4, true);
    assert state.phase == UpdateState.Phase.IDLE;
    int retry = state.begin(true, 4, false);
    state.clear();
    assert !state.verify(retry, 4);
  }

  static void history() {
    HistoryState state = new HistoryState();
    int first = state.begin(1, false);
    assert state.fail(first, 1, "offline", false);
    assert state.cache(first, 1);
    assert state.saved && !state.loading && !state.error.isEmpty();
    int next = state.begin(1, false);
    assert !state.cache(first, 1);
    assert state.success(next, 1);
    assert !state.saved && !state.cache(next, 1) && state.error.isEmpty();
    int slow = state.begin(2, false);
    assert state.cache(slow, 2);
    assert state.fail(slow, 2, "offline", false);
    assert state.saved && state.error.equals("offline");
    int revoked = state.begin(2, false);
    assert !state.cache(revoked, 3) && !state.success(revoked, 3);
    int older = state.begin(3, true);
    assert state.fail(older, 3, "expired", true) && state.expired;
    assert !HistoryState.represented("request-b", "second", "request-b", "first", true);
    assert !HistoryState.represented("request-b", "second", "request-a", "second", true);
    assert HistoryState.represented("request-b", "second", "request-b", "second", false);
    assert HistoryState.represented("request-b", "", "request-b", "", true);
  }

  public static void main(String[] args) throws Exception {
    IOException reset = new javax.net.ssl.SSLHandshakeException("connection reset");
    long t = 0;
    for (int attempt = 0; attempt < 4; attempt++)
      t += TransferPolicy.retryDelay(reset, 0, attempt, t);
    assert t >= 5000 && t < 8000;
    assert TransferPolicy.retryDelay(reset, 0, 4, t) == -1;
    assert TransferPolicy.retryDelay(reset, 503, 0, 2) > 0;
    assert TransferPolicy.retryDelay(reset, 401, 0, 2) == -1;
    assert TransferPolicy.retryDelay(reset, 409, 0, 2) == -1;
    assert TransferPolicy.retryDelay(reset, 0, 2, 25000) == -1;
    reset.initCause(new java.security.cert.CertificateException("untrusted"));
    assert TransferPolicy.retryDelay(reset, 0, 0, 1) == -1;
    assert TransferPolicy.identityFailure(
        new javax.net.ssl.SSLPeerUnverifiedException("wrong name"));
    assert Endpoint.parse("192.168.3.8").address.equals("192.168.3.8:18765");
    assert Endpoint.parse("100.87.14.6:3000").port == 3000;
    assert Endpoint.parse("https://Droid.example.org:19443")
        .address
        .equals("https://droid.example.org:19443");
    assert Endpoint.parse("https://192.0.2.1:443").authority.equals("192.0.2.1:443");
    for (String invalid :
        new String[] {
          "0.0.0.0",
          "127.1",
          "10.0.0.3:1023",
          "100.128.1.1",
          "192.0.2.10:19443",
          "droid.example.org:9443",
          "http://droid.example.org:9443",
          "https://-foo.com:443",
          "https://user@droid.example.com:8443",
          "https://droid.example:443/a",
          "https://droid.example:443?x",
          "https://256.1.2.3:443",
          "https://0.0.0.0:443",
          "https://a.com:65536",
          "https://a.com:01024",
          "https://a..b.org:443",
          "https://droid.example:443#fragment",
          "https://192.0.2.1:19443:5555"
        }) {
      try {
        Endpoint.parse(invalid);
        throw new AssertionError(invalid);
      } catch (IllegalArgumentException expected) {
      }
    }
    WatchPolicy watch = new WatchPolicy();
    assert watch.failure() == 3500 && !watch.showOffline();
    assert watch.failure() == 7000 && watch.showOffline();
    watch.success();
    for (int i = 1; i < 28; i++) assert watch.failure() == Math.min(i * 3500L, 30000L);
    assert watch.failure() == -1;
    assert WatchPolicy.staleTracking(Boolean.TRUE, 1);
    assert !WatchPolicy.staleTracking(100L, 101);
    assert WatchPolicy.staleTracking(100L, 90000);
    for (int limit : new int[] {InputLimits.ANSWER, InputLimits.FOLLOW_UP, InputLimits.MESSAGE}) {
      String text = String.join("", java.util.Collections.nCopies(limit - 1, "💬"));
      assert InputLimits.length(text) == limit - 1;
      assert !InputLimits.tooLong(text + "💬", limit);
      assert InputLimits.tooLong(text + "💬Я", limit);
    }
    assert UsageSummary.legacy(
            "5 ч · осталось 82%, обновление 01.01\n7 дн. · осталось 0%, обновление 02.01")
        .equals("5 ч  82%  ·  7 дн.  0%");
    assert UsageSummary.legacy(
            "Codex\n5h · 99.5% left, resets tomorrow\nOther\n1d · 75% left, resets later")
        .equals("5h  99.5%");
    assert UsageSummary.legacy("No usage windows").isEmpty();
    assert UsageSummary.legacy("Other\n1d · 75% left, resets later").isEmpty();
    drafts();
    newChats();
    recentGroups();
    exports();
    updates();
    history();
  }
}
