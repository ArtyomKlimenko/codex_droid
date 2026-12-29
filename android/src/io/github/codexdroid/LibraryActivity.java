package io.github.codexdroid;

import static io.github.codexdroid.Api.*;
import static io.github.codexdroid.DroidApp.running;
import static io.github.codexdroid.DroidApp.str;

import android.app.*;
import android.content.*;
import android.content.pm.*;
import android.database.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.*;
import android.text.*;
import android.text.method.*;
import android.text.style.*;
import android.view.*;
import android.view.inputmethod.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import org.json.*;

// Lists own no chat bodies. The adapter only renders the rows currently on screen.
abstract class LibraryActivity extends Ui {
  static final int CONNECT = -1, RECENT = 0, FOLDERS = 1, TASKS = 2, MORE = 3, THREAD = 4;
  int page = CONNECT, origin = RECENT, generation;
  boolean demoSession = false;
  boolean authorized = false, ready = false, syncing = false, cached = false, online = false;
  long checkedHome = 0, checkedJobs = 0;
  int pendingHome;
  String folder = "", query = "", openJob = null, connectionError = "";
  final LinkedHashMap<String, JSONObject> folders = new LinkedHashMap<>();
  final ChatIndex chats = new ChatIndex();
  LinearLayout root, body, nav, folderList, taskList, onlineBar;
  TextView badge, connectionText, resultLabel, shareNote;
  View connectionDot;
  ListView recentList;
  EditText search;
  ChatAdapter rows;
  boolean favoritesOnly = false;
  int listStart, listOffset;
  final Handler timer = new Handler(Looper.getMainLooper());
  final Runnable tick =
      new Runnable() {
        public void run() {
          if (app.active != LibraryActivity.this || !authorized) return;
          long time = SystemClock.elapsedRealtime();
          if (page == THREAD) chatTick();
          if (page == TASKS && !taskTimes.isEmpty()) refreshTaskTimes();
          if (!app.watching
              && (time - checkedJobs > (DroidApp.count(app.snapshot) > 0 ? 3000 : 45000))) sync();
          if (page != THREAD
              && time - checkedHome > (online ? (page == TASKS ? 26000 : 90000) : 23000))
            refresh(false);
          timer.postDelayed(this, 1000);
        }
      };

  abstract void chatTick();

  abstract void beforeLeave();

  abstract void enterChat(JSONObject chat, JSONObject job, String fid);

  abstract void chatJobs(JSONObject old, JSONObject next);

  abstract void receive(Intent intent);

  abstract void reportBug();

  abstract boolean hasShared();

  abstract void dropShared();

  Updates updates;
  TextView updatePrompt;
  JSONObject release;

  abstract void showQuestion(JSONObject job);

  boolean alive() {
    return !isFinishing() && !isDestroyed();
  }

  boolean here(int g) {
    return generation == g && alive();
  }

  void issue(Exception e) {
    if (alive()) hint(explain(e));
  }

  void run(String name, JSONObject data, DroidApp.Result result) {
    int g = generation;
    app.request(
        () -> app.api.call(name, data),
        j -> {
          if (here(g)) result.done(j);
        },
        e -> {
          if (here(g)) issue(e);
        });
  }

  void newPage(int destination) {
    if (page == THREAD) beforeLeave();
    if (recentList != null && (page == RECENT || page == FOLDERS) && destination == THREAD) {
      listStart = recentList.getFirstVisiblePosition();
      listOffset = recentList.getChildCount() > 0 ? recentList.getChildAt(0).getTop() : 0;
    } else if (page != THREAD) {
      listStart = 0;
      listOffset = 0;
    }
    closeSheet();
    hideKeyboard();
    generation++;
    page = destination;
    folderList = taskList = nav = onlineBar = null;
    taskTimes.clear();
    updatePrompt = connectionText = badge = shareNote = resultLabel = null;
    recentList = null;
    rows = null;
    search = null;
    root = col();
    root.setBackgroundColor(WALL);
    root.setFocusableInTouchMode(true);
    if (destination != CONNECT && app.api.demo != null)
      add(root, pill(str(R.string.demo_banner), MINT, GREEN, app::disconnect), MATCH, 36);
    body = add(root, col(), MATCH, 0, 1);
    setContentView(root);
  }

  @Override
  protected void onCreate(Bundle state) {
    super.onCreate(state);
    updates = new Updates(this);
    orientation();
    newPage(CONNECT);
    fill(body);
    middle(label(body, "Codex Droid", 22, MINT, true));
    fill(body);
    Intent initial = getIntent();
    // Both decryption and JSON parsing stay off the UI thread.
    app.disk.execute(
        () -> {
          if (!app.api.connected()) app.api.loadToken();
          String cachedText = app.api.token.isEmpty() ? "" : app.api.get("home");
          JSONObject first;
          try {
            first = new JSONObject(cachedText);
          } catch (JSONException e) {
            first = obj();
          }
          final JSONObject data = first;
          app.ui.post(
              () -> {
                if (!alive()) return;
                ready = true;
                boolean update = ReleaseChecks.OPEN.equals(getIntent().getAction());
                if (!update) receive(initial);
                if (!app.api.connected()) pairPage("");
                else connected(data);
                if (update) openUpdate();
                if (app.active == this) app.releases.foreground();
              });
        });
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    setIntent(intent);
    if (!ready) return;
    if (ReleaseChecks.OPEN.equals(intent.getAction())) openUpdate();
    else receive(intent);
  }

  private void openUpdate() {
    setIntent(new Intent(this, MainActivity.class));
    if (updates.best() != null) updates.offer();
  }

  @Override
  protected void onResume() {
    super.onResume();
    app.active = (MainActivity) this;
    if (!ready) return;
    app.releases.foreground();
    showUpdate();
    if (authorized && !app.api.connected()) {
      disconnected();
      return;
    }
    if (authorized) {
      timer.removeCallbacks(tick);
      timer.post(tick);
      if (!app.watching) sync();
      if (SystemClock.elapsedRealtime() - checkedHome > 25000) refresh(false);
      if (page == THREAD) chatJobs(obj(), app.snapshot);
    }
  }

  @Override
  protected void onPause() {
    timer.removeCallbacks(tick);
    if (app.active == this) app.active = null;
    super.onPause();
  }

  @Override
  protected void onDestroy() {
    if (page == THREAD) beforeLeave();
    closeSheet();
    timer.removeCallbacksAndMessages(null);
    super.onDestroy();
  }

  @Override
  public void onBackPressed() {
    if (page == THREAD) {
      library(origin);
      return;
    }
    if (search != null && !query.isEmpty()) {
      search.setText("");
      return;
    }
    if (page == FOLDERS && !folder.isEmpty()) {
      switchPage(FOLDERS);
      return;
    }
    if (authorized && page != RECENT) {
      switchPage(RECENT);
      return;
    }
    super.onBackPressed();
  }

  void pairPage(String error) {
    newPage(CONNECT);
    LinearLayout wrap = scroll(body);
    pad(wrap, 22, 18, 22, 18);
    wrap.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
    LinearLayout c = col();
    wrap.addView(
        c,
        new LinearLayout.LayoutParams(
            Math.min(getResources().getDisplayMetrics().widthPixels - dp(44), dp(420)), WRAP));
    c.setGravity(Gravity.CENTER_HORIZONTAL);
    ImageView brand = add(c, new ImageView(this), 68, 68);
    brand.setImageResource(R.drawable.droid);
    space(c, 14);
    TextView title = middle(label(c, "Codex Droid", 31, TEXT, true));
    title.setLetterSpacing(-.04f);
    space(c, 7);
    middle(label(c, str(R.string.your_codex_projects_on_your), 15, SUB, false));
    updatePrompt = inset(add(c, pill("", MINT, GREEN, updates::offer), MATCH, 46), 0, 14, 0, 0);
    showUpdate();
    space(c, 28);
    LinearLayout panel = card(c);
    pad(panel, 17, 18, 17, 17);
    label(panel, str(R.string.connect_your_computer), 19, TEXT, true);
    space(panel, 9);
    TextView info = label(panel, str(R.string.on_the_same_wi_fi), 14, SUB, false);
    info.setLineSpacing(dp(2), 1.04f);
    space(panel, 15);
    EditText address = add(panel, input(str(R.string.pc_address), 16, false), MATCH, 52);
    address.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
    address.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    address.setBackground(stroke(WALL, 14, EDGE));
    address.setHintTextColor(SUB);
    pad(address, 13, 0, 13, 0);
    address.setFilters(new InputFilter[] {new InputFilter.LengthFilter(32)});
    label(panel, str(R.string.pc_address_example), 12, FAINT, false);
    TextView status = label(panel, error, 13, RED, false);
    pad(status, 2, 9, 2, 1);
    status.setVisibility(error.isEmpty() ? View.GONE : View.VISIBLE);
    space(panel, 16);
    TextView go = primary(panel, str(R.string.check_address), () -> {});
    go.setOnClickListener(
        v -> {
          String host = address.getText().toString().trim();
          hideKeyboard();
          status.setVisibility(View.GONE);
          go.setEnabled(false);
          address.setEnabled(false);
          go.setText(str(R.string.checking));
          int g = generation;
          app.request(
              () -> Peer.inspect(host),
              infoJson -> {
                if (!here(g)) return;
                go.setText(str(R.string.check_address));
                go.setEnabled(true);
                address.setEnabled(true);
                confirmPeer(infoJson);
              },
              e -> {
                if (!here(g)) return;
                status.setText(explain(e));
                status.setVisibility(View.VISIBLE);
                go.setText(str(R.string.check_address));
                go.setEnabled(true);
                address.setEnabled(true);
              });
        });
    address.setOnEditorActionListener(
        (v, id, event) -> {
          if (go.isEnabled()) go.performClick();
          return true;
        });
    space(c, 13);
    add(c, pill(str(R.string.set_up_the_computer), BLUE, faint(BLUE), this::setupHelp), MATCH, 46);
    space(c, 6);
    add(
        c,
        pill(
            str(R.string.demo_try),
            MINT,
            faint(MINT),
            () -> {
              if (app.api.connected() || sheet != null || app.api.pairing) return;
              dropShared();
              app.authGeneration++;
              app.api.demo = new Demo();
              connected(obj());
            }),
        MATCH,
        46);
    space(c, 6);
    add(c, pill(str(R.string.report_a_bug), BLUE, faint(BLUE), this::reportBug), MATCH, 46);
    space(c, 6);
    add(c, pill(str(R.string.check_for_updates), MINT, WALL, updates::check), MATCH, 46);
    space(c, 15);
    LinearLayout trust = add(c, row(), MATCH, WRAP);
    trust.setGravity(Gravity.CENTER);
    add(trust, symbol("lock", FAINT, 15), 20, 20);
    space(trust, 5);
    add(trust, text(str(R.string.direct_https_connection), 12, FAINT, false), WRAP, WRAP);
  }

  void setupHelp() {
    LinearLayout panel = sheet(str(R.string.computer_setup));
    description(panel, str(R.string.setup_step_cli));
    description(panel, str(R.string.setup_step_install));
    TextView command = description(panel, "codex-droid");
    command.setTypeface(Typeface.MONOSPACE);
    command.setTextIsSelectable(true);
    description(panel, str(R.string.setup_step_pair));
    space(panel, 14);
    primary(
        panel,
        str(R.string.setup_guide_on_github),
        () -> {
          try {
            startActivity(
                new Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/ArtyomKlimenko/codex_droid#quick-start")));
          } catch (ActivityNotFoundException e) {
            hint(str(R.string.open_repository));
          }
        });
  }

  void confirmPeer(JSONObject info) {
    LinearLayout panel = sheet(str(R.string.verify_the_fingerprint));
    Dialog dialog = sheet;
    description(panel, info.optString("address") + "  ·  SHA-256");
    TextView print = middle(label(panel, info.optString("fingerprint"), 16, MINT, true));
    print.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
    pad(print, 0, 14, 0, 14);
    description(panel, str(R.string.verify_instructions));
    space(panel, 13);
    EditText code = add(panel, input(str(R.string.digits_from_the_pc), 17, false), MATCH, 53);
    code.setGravity(Gravity.CENTER);
    code.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
    code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
    code.setBackground(stroke(WALL, 14, EDGE));
    code.setLetterSpacing(.035f);
    code.setFilters(new InputFilter[] {new InputFilter.LengthFilter(10)});
    code.setHintTextColor(SUB);
    TextView status = label(panel, "", 13, RED, false);
    status.setVisibility(View.GONE);
    pad(status, 2, 9, 2, 1);
    space(panel, 13);
    TextView go = primary(panel, str(R.string.match_and_pair), () -> {});
    go.setOnClickListener(
        v -> {
          String digits = code.getText().toString().trim();
          if (!digits.matches("[0-9]{10}")) {
            status.setText(str(R.string.the_code_must_have_digits));
            status.setVisibility(View.VISIBLE);
            keyboard(code);
            return;
          }
          status.setVisibility(View.GONE);
          go.setText(str(R.string.pairing));
          go.setEnabled(false);
          code.setEnabled(false);
          getSystemService(InputMethodManager.class)
              .hideSoftInputFromWindow(code.getWindowToken(), 0);
          app.api.pairing = true;
          app.request(
              () -> app.api.pair(info, digits),
              j -> {
                if (alive()) connected(obj());
              },
              e -> {
                if (!alive() || dialog != sheet) return;
                status.setText(explain(e));
                status.setVisibility(View.VISIBLE);
                go.setText(str(R.string.match_and_pair));
                go.setEnabled(true);
                code.setEnabled(true);
              });
        });
    code.setOnEditorActionListener(
        (v, id, event) -> {
          if (go.isEnabled()) go.performClick();
          return true;
        });
  }

  void disconnected() {
    authorized = false;
    syncing = false;
    pendingHome++;
    timer.removeCallbacks(tick);
    updates.clear();
    setIndex(obj());
    cached = false;
    dropShared();
    folder = query = "";
    favoritesOnly = false;
    openJob = null;
    pairPage(demoSession ? "" : str(R.string.disconnected_message));
    demoSession = false;
  }

  void connected(JSONObject index) {
    demoSession = app.api.demo != null;
    authorized = true;
    cached = index.has("chats");
    online = false;
    connectionError = "";
    setIndex(index);
    library(RECENT);
    refresh(false);
    sync();
    if (app.active == this) timer.post(tick);
    if (app.api.demo == null
        && Build.VERSION.SDK_INT >= 33
        && !app.prefs.getBoolean("asked", false)) {
      app.prefs.edit().putBoolean("asked", true).apply();
      requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, 41);
    }
  }

  void setIndex(JSONObject data) {
    chats.load(data);
    folders.clear();
    release = data.optJSONObject("update");
    showUpdate();
    JSONArray a = array(data, "folders");
    for (int i = 0; i < a.length(); i++) {
      JSONObject c = a.optJSONObject(i);
      folders.put(value(c, "id"), c);
    }
  }

  String folderTitle(String fid) {
    if (fid == null || fid.isEmpty()) return str(R.string.working_directory);
    JSONObject f = folders.get(fid);
    return f == null ? str(R.string.project) : value(f, "title");
  }

  void refresh(boolean force) {
    if (!authorized) return;
    checkedHome = SystemClock.elapsedRealtime();
    final int request = ++pendingHome;
    if (force) {
      connectionError = "";
      online = false;
      showConnection();
    }
    app.request(
        () -> app.api.call("home", obj("force", force, "checkUpdate", true)),
        data -> {
          if (!alive() || request != pendingHome) return;
          setIndex(data);
          app.cache("home", data.toString());
          online = true;
          cached = true;
          connectionError = "";
          showConnection();
          redrawLists();
          showCount();
          if (page == TASKS) buildTasks();
          maybeOpen();
        },
        e -> {
          if (!alive() || request != pendingHome) return;
          connectionError = explain(e);
          online = false;
          showConnection();
          if (force || !cached) issue(e);
          redrawLists();
        });
  }

  void sync() {
    if (!authorized || syncing) return;
    syncing = true;
    checkedJobs = SystemClock.elapsedRealtime();
    app.request(
        () -> app.api.call("sync", obj()),
        next -> {
          syncing = false;
          if (!alive()) return;
          if (!app.watching) app.update(next);
          maybeOpen();
          if (DroidApp.count(app.snapshot) > 0 && app.active == this) app.beginWatch();
        },
        e -> {
          syncing = false;
          if (alive() && page == TASKS) issue(e);
        });
  }

  void pollFallback() {
    if (alive() && authorized) timer.postDelayed(this::sync, 1800);
  }

  void onJobs(JSONObject old, JSONObject next) {
    if (!authorized || !alive()) return;
    showCount();
    if (page == THREAD) chatJobs(old, next);
    if (page == TASKS) buildTasks();
    if (rows != null) filter();
    if (DroidApp.count(next) < DroidApp.count(old)) refresh(true);
  }

  void maybeOpen() {
    if (!authorized || openJob == null || !cached || !app.snapshot.has("jobs")) return;
    String id = openJob;
    openJob = null;
    JSONObject job = app.current("", id);
    if (id.isEmpty()) switchPage(TASKS);
    else if (job != null) goJob(job);
    else run("job", obj("id", id), this::goJob);
  }

  void goJob(JSONObject job) {
    String tid = value(job, "chat");
    JSONObject c = chats.byId.get(tid);
    if (c == null && !tid.isEmpty())
      c = obj("id", tid, "title", value(job, "title"), "folder", value(job, "folder"));
    if (c == null && !running(job)) {
      detail(job);
      return;
    }
    open(c, job, c == null ? value(job, "folder") : ChatIndex.folderOf(c));
  }

  void open(JSONObject chat, JSONObject job, String fid) {
    if (page != THREAD) origin = page;
    newPage(THREAD);
    enterChat(chat, job, fid);
  }

  void switchPage(int tab) {
    query = "";
    folder = "";
    favoritesOnly = false;
    library(tab);
  }

  void library(int tab) {
    newPage(tab);
    if (hasShared()) {
      LinearLayout shared = add(body, row(), MATCH, WRAP);
      shared.setBackgroundColor(GREEN);
      pad(shared, 15, 0, 3, 0);
      shareNote =
          add(shared, text(str(R.string.choose_the_destination_chat), 14, MINT, true), 0, WRAP, 1);
      action(
          shared,
          "x",
          str(R.string.cancel_sharing),
          MINT,
          () -> {
            dropShared();
            shared.setVisibility(View.GONE);
          });
    }
    if (tab == RECENT || tab == FOLDERS && !folder.isEmpty()) recent();
    else if (tab == FOLDERS) folderPage();
    else if (tab == TASKS) taskPage();
    else more();
    line(root, 0);
    nav = add(root, row(), MATCH, 64);
    nav.setBackgroundColor(0xff14171b);
    String[] icons = {"chat", "folder", "activity", "sliders"},
        names =
            {str(R.string.chats), str(R.string.folders), str(R.string.tasks), str(R.string.more)};
    for (int i = 0; i < 4; i++) {
      boolean active = tab == i;
      int color = active ? MINT : SUB;
      final int id = i;
      LinearLayout l = add(nav, col(), 0, MATCH, 1);
      l.setGravity(Gravity.CENTER);
      LinearLayout capsule = add(l, row(), 57, 30);
      capsule.setGravity(Gravity.CENTER);
      if (active) capsule.setBackground(bg(GREEN, 16));
      add(capsule, symbol(icons[i], color, 22), 24, 24);
      if (i == TASKS) {
        badge = add(capsule, middle(text("", 11, INK, true)), 18, 18);
        badge.setBackground(bg(MINT, 9));
      }
      space(l, 3);
      middle(label(l, names[i], 12, color, active));
      touch(l, 0, 14, () -> switchPage(id));
    }
    showCount();
    showConnection();
    if (tab != MORE && tab != TASKS) redrawLists();
    if (recentList != null && listStart > 0) recentList.setSelectionFromTop(listStart, listOffset);
  }

  void showCount() {
    if (badge == null) return;
    int n = DroidApp.count(app.snapshot);
    for (JSONObject chat : chats.byId.values()) if (externalTask(chat)) n++;
    badge.setVisibility(n > 0 ? View.VISIBLE : View.GONE);
    badge.setText(n > 9 ? "9+" : "" + n);
  }

  boolean externalTask(JSONObject c) {
    if (!c.optBoolean("active")) return false;
    String key = value(c, "id");
    JSONArray jobs = array(app.snapshot, "jobs");
    for (int i = 0; i < jobs.length(); i++) {
      JSONObject job = jobs.optJSONObject(i);
      if (key.equals(value(job, "chat"))
          && (running(job) || job.optLong("ended") >= c.optLong("started", Long.MAX_VALUE)))
        return false;
    }
    return true;
  }

  void status(LinearLayout p) {
    onlineBar = add(p, row(), WRAP, WRAP);
    connectionDot = add(onlineBar, point(FAINT), 7, 7);
    space(onlineBar, 6);
    connectionText = add(onlineBar, text("", 12, SUB, false), WRAP, WRAP);
    touch(onlineBar, 0, 8, () -> refresh(true));
  }

  void showConnection() {
    if (connectionText == null) return;
    boolean failed = !connectionError.isEmpty();
    connectionDot.setBackground(bg(online ? MINT : failed ? AMBER : FAINT, 9));
    connectionText.setText(
        app.api.demo != null
            ? str(R.string.demo_status)
            : online
                ? str(R.string.pc_online)
                : failed
                    ? str(R.string.offline_retry)
                    : cached ? str(R.string.refreshing) : str(R.string.connecting));
  }

  void newButton(LinearLayout p) {
    LinearLayout l = add(p, row(), WRAP, 42);
    pad(l, 11, 0, 14, 0);
    add(l, symbol("plus", INK, 18), 20, 22);
    space(l, 4);
    add(l, text(str(R.string.new_action), 14, INK, true), WRAP, WRAP);
    touch(
        l,
        MINT,
        15,
        () -> {
          JSONObject target = folders.get(folder);
          if (target != null && target.optBoolean("create")) open(null, null, folder);
          else chooseProject();
        });
  }

  void chooseProject() {
    LinearLayout p = sheet(str(R.string.new_chat));
    description(p, str(R.string.where_should_codex_work));
    for (JSONObject f : folders.values()) {
      String id = value(f, "id");
      if (!f.optBoolean("create")) continue;
      option(p, "folder", tint(id), value(f, "title"), "", () -> open(null, null, id));
    }
    option(p, "chat", SUB, str(R.string.default_working_directory), "", () -> open(null, null, ""));
  }

  void recent() {
    boolean inside = page == FOLDERS;
    LinearLayout header = add(body, row(), MATCH, 73);
    pad(header, inside ? 3 : 17, 0, 15, 0);
    if (inside) action(header, "back", str(R.string.back), TEXT, this::onBackPressed);
    LinearLayout titles = add(header, col(), 0, WRAP, 1);
    TextView title =
        limit(
            label(
                titles, inside ? folderTitle(folder) : "Codex Droid", inside ? 20 : 25, TEXT, true),
            1);
    title.setLetterSpacing(-.03f);
    space(titles, 4);
    status(titles);
    if (!inside || folders.containsKey(folder) && folders.get(folder).optBoolean("create")) {
      space(header, 8);
      newButton(header);
    }
    if (!inside) {
      updatePrompt =
          inset(add(body, pill("", MINT, GREEN, updates::offer), MATCH, 44), 14, 0, 14, 7);
      showUpdate();
    }
    LinearLayout tools = inset(add(body, row(), MATCH, 46), 14, 3, 14, 7);
    tools.setBackground(bg(INPUT, 15));
    space(tools, 12);
    add(tools, symbol("search", SUB, 19), 21, 23);
    space(tools, 8);
    search =
        add(
            tools,
            input(
                inside ? str(R.string.search_this_folder) : str(R.string.search_chats), 15, false),
            0,
            MATCH,
            1);
    search.setText(query);
    search.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
    Ink cancel = action(tools, "x", str(R.string.clear), SUB, () -> search.setText(""));
    cancel.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
    search.addTextChangedListener(
        new Change() {
          public void changed(String s) {
            query = s;
            cancel.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
            filter();
            recentList.setSelection(0);
          }
        });
    LinearLayout head = add(body, row(), MATCH, 40);
    pad(head, 17, 0, 5, 0);
    resultLabel = add(head, text("", 13, SUB, true), 0, WRAP, 1);
    Ink star =
        action(head, "star", str(R.string.favorites_only), favoritesOnly ? AMBER : SUB, () -> {});
    star.setOnClickListener(
        v -> {
          favoritesOnly = !favoritesOnly;
          star.style("star", favoritesOnly ? AMBER : SUB);
          filter();
          recentList.setSelection(0);
        });
    action(head, "refresh", str(R.string.refresh_list), SUB, () -> refresh(true));
    recentList = add(body, list(), MATCH, 0, 1);
    rows = new ChatAdapter();
    recentList.setAdapter(rows);
    recentList.setOnItemClickListener(
        (parent, v, i, id) -> {
          JSONObject c = rows.items.get(i);
          open(c, null, ChatIndex.folderOf(c));
        });
    recentList.setOnItemLongClickListener(
        (parent, v, i, id) -> {
          JSONObject c = rows.items.get(i);
          String tid = value(c, "id");
          LinearLayout l = sheet(shortText(value(c, "title"), 70));
          favoriteOption(l, tid);
          if (page == RECENT)
            option(
                l,
                "folder",
                BLUE,
                str(R.string.open_folder),
                folderTitle(ChatIndex.folderOf(c)),
                () -> {
                  folder = ChatIndex.folderOf(c);
                  query = "";
                  favoritesOnly = false;
                  library(FOLDERS);
                });
          option(
              l,
              "copy",
              SUB,
              str(R.string.copy_title),
              "",
              () -> {
                copy(value(c, "title"));
                closeSheet();
              });
          return true;
        });
    TextView none = middle(text("", 15, SUB, false));
    pad(none, 30, 0, 30, 8);
    add(body, none, MATCH, 0, 1);
    recentList.setEmptyView(none);
  }

  abstract static class Change implements TextWatcher {
    public void beforeTextChanged(CharSequence s, int p, int c, int a) {}

    public void afterTextChanged(Editable s) {}

    public void onTextChanged(CharSequence s, int p, int b, int c) {
      changed(s.toString());
    }

    abstract void changed(String s);
  }

  // Keep existing on-device selections, but never promote them above newer chats.
  boolean favorite(String tid) {
    return app.prefs.getBoolean("pin." + tid, false);
  }

  void favoriteOption(LinearLayout l, String tid) {
    boolean saved = favorite(tid);
    option(
        l,
        "star",
        AMBER,
        saved ? str(R.string.remove_from_favorites) : str(R.string.add_to_favorites),
        "",
        () -> {
          app.prefs.edit().putBoolean("pin." + tid, !saved).apply();
          closeSheet();
          filter();
          hint(saved ? str(R.string.removed_from_favorites) : str(R.string.added_to_favorites));
        });
  }

  void redrawLists() {
    if (rows != null) filter();
    if (folderList != null) buildFolders();
  }

  void filter() {
    if (rows == null) return;
    boolean searching = !query.trim().isEmpty();
    chats.updateJobs(array(app.snapshot, "jobs"));
    chats.select(rows.items, folder, query, favoritesOnly ? this::favorite : null);
    rows.notifyDataSetChanged();
    resultLabel.setText(
        (searching
                ? str(R.string.results)
                : favoritesOnly
                    ? str(R.string.favorites)
                    : folder.isEmpty() ? str(R.string.recent_chats) : str(R.string.in_this_folder))
            + "  ·  "
            + rows.getCount());
    TextView none = (TextView) recentList.getEmptyView();
    none.setText(
        !cached
            ? (connectionError.isEmpty() ? str(R.string.loading_chats) : connectionError)
            : searching
                ? str(R.string.no_matches)
                : favoritesOnly ? str(R.string.press_and_hold_a_chat) : str(R.string.no_chats_yet));
  }

  class ChatRow {
    final LinearLayout item = col();
    final Ink icon;
    final TextView title, meta, date;
    final LinearLayout lower;
    final View active;
    int accent;

    ChatRow() {
      LinearLayout r = add(item, row(), MATCH, WRAP);
      pad(r, 16, 13, 16, 13);
      r.setMinimumHeight(dp(78));
      icon = add(r, symbol("chat", MINT, 21), 39, 39);
      space(r, 12);
      LinearLayout c = add(r, col(), 0, WRAP, 1);
      title = limit(label(c, "", 16, TEXT, true), 2);
      lower = add(c, row(), MATCH, WRAP);
      pad(lower, 0, 6, 0, 0);
      active = add(lower, point(MINT), 7, 7);
      inset(active, 0, 0, 6, 0);
      meta = add(lower, limit(text("", 12, SUB, false), 1), 0, WRAP, 1);
      space(lower, 7);
      date = add(lower, text("", 12, FAINT, false), WRAP, WRAP);
      line(item, 67);
      item.setTag(this);
    }

    void bind(JSONObject c) {
      String tid = value(c, "id");
      boolean saved = favorite(tid);
      int color = saved ? AMBER : MINT;
      if (accent != color) {
        accent = color;
        icon.setBackground(bg(faint(accent), 13));
      }
      JSONObject j = app.current(tid, "");
      boolean asks = j != null && j.optJSONObject("question") != null;
      boolean live = j != null || externalTask(c);
      icon.style(
          asks ? "alert" : live ? "activity" : saved ? "star" : "chat", asks ? AMBER : color);
      title.setText(value(c, "title"));
      String model = modelName(value(c, "model")), effort = value(c, "effort");
      String desc = model.equals(str(R.string.auto)) ? "" : model;
      if (!effort.isEmpty()) desc += (desc.isEmpty() ? "" : "  ·  ") + effortName(effort);
      if (live)
        desc =
            (asks ? str(R.string.reply_needed) : str(R.string.working))
                + (desc.isEmpty() ? "" : "  ·  " + desc);
      String when = age(chats.updated(c));
      lower.setVisibility(desc.isEmpty() && when.isEmpty() ? View.GONE : View.VISIBLE);
      meta.setText(desc.isEmpty() ? when : desc);
      meta.setTextColor(live ? (asks ? AMBER : MINT) : SUB);
      active.setVisibility(live ? View.VISIBLE : View.GONE);
      date.setText(desc.isEmpty() ? "" : when);
    }
  }

  final class ChatAdapter extends BaseAdapter {
    final ArrayList<JSONObject> items = new ArrayList<>();

    public int getCount() {
      return items.size();
    }

    public JSONObject getItem(int i) {
      return items.get(i);
    }

    public long getItemId(int i) {
      return i;
    }

    public View getView(int i, View reusable, ViewGroup parent) {
      ChatRow row = reusable == null ? new ChatRow() : (ChatRow) reusable.getTag();
      row.bind(items.get(i));
      return row.item;
    }
  }

  void folderPage() {
    LinearLayout top = bar(body, str(R.string.folders), false, () -> refresh(true));
    newButton(top);
    space(top, 6);
    folderList = scroll(body);
    pad(folderList, 14, 2, 14, 22);
  }

  void buildFolders() {
    LinearLayout p = folderList;
    p.removeAllViews();
    if (folders.isEmpty()) {
      empty(
          p,
          "folder",
          cached ? str(R.string.no_projects) : str(R.string.loading_folders),
          connectionError);
      return;
    }
    TextView subtitle = label(p, str(R.string.projects_on_your_pc), 13, SUB, true);
    pad(subtitle, 4, 5, 0, 12);
    LinearLayout group = card(p);
    int k = 0;
    for (JSONObject f : folders.values()) {
      String fid = value(f, "id");
      int color = tint(fid);
      if (k++ > 0) line(group, 64);
      LinearLayout r = add(group, row(), MATCH, WRAP);
      r.setMinimumHeight(dp(65));
      pad(r, 13, 10, 9, 10);
      Ink symbol = add(r, symbol("folder", color, 22), 38, 38);
      symbol.setBackground(bg(faint(color), 12));
      space(r, 12);
      add(r, text(value(f, "title"), 16, TEXT, true), 0, WRAP, 1);
      space(r, 5);
      add(r, text("" + chats.count(fid), 14, SUB, false), WRAP, WRAP);
      space(r, 8);
      add(r, symbol("next", FAINT, 16), 21, 22);
      touch(
          r,
          0,
          14,
          () -> {
            folder = fid;
            query = "";
            library(FOLDERS);
          });
    }
  }

  final Map<TextView, JSONObject> taskTimes = new HashMap<>();

  void taskPage() {
    bar(
        body,
        str(R.string.tasks),
        false,
        () -> {
          sync();
          refresh(true);
        });
    taskList = scroll(body);
    pad(taskList, 14, 0, 14, 24);
    buildTasks();
  }

  String duration(JSONObject j) {
    long end = j.optLong("ended");
    return timeLength((end == 0 ? app.now() : end) - j.optLong("started", app.now()));
  }

  void refreshTaskTimes() {
    for (Map.Entry<TextView, JSONObject> entry : taskTimes.entrySet())
      entry.getKey().setText(duration(entry.getValue()));
  }

  int colorOf(JSONObject j) {
    String s = value(j, "state");
    if (s.equals("failed")) return RED;
    if (s.equals("question")) return AMBER;
    if (s.equals("stopped") || s.equals("stopping")) return SUB;
    return s.equals("done") ? MINT : BLUE;
  }

  void buildTasks() {
    if (taskList == null) return;
    taskList.removeAllViews();
    taskTimes.clear();
    JSONArray a = array(app.snapshot, "jobs");
    for (boolean active : new boolean[] {true, false}) {
      if (!active) {
        LinearLayout desktop = null;
        for (JSONObject chat : chats.byId.values()) {
          if (!externalTask(chat)) continue;
          if (desktop == null) {
            section(taskList, str(R.string.started_on_your_pc));
            desktop = card(taskList);
          } else line(desktop, 12);
          LinearLayout item = add(desktop, row(), MATCH, WRAP);
          pad(item, 13, 13, 13, 13);
          add(item, symbol("monitor", BLUE, 20), 22, 24);
          space(item, 11);
          LinearLayout info = add(item, col(), 0, WRAP, 1);
          limit(label(info, value(chat, "title"), 15, TEXT, true), 2);
          space(info, 4);
          limit(label(info, folderTitle(ChatIndex.folderOf(chat)), 13, SUB, false), 1);
          space(item, 8);
          if (chat.optLong("started") > 0) {
            TextView time = add(item, text(duration(chat), 13, BLUE, true), WRAP, WRAP);
            taskTimes.put(time, chat);
          }
          touch(item, 0, 13, () -> open(chat, null, ChatIndex.folderOf(chat)));
        }
      }
      LinearLayout panel = null;
      for (int i = 0; i < a.length(); i++) {
        JSONObject j = a.optJSONObject(i);
        if (running(j) != active) continue;
        if (panel == null) {
          section(taskList, active ? str(R.string.in_progress) : str(R.string.recent));
          panel = card(taskList);
        } else line(panel, 12);
        LinearLayout item = add(panel, col(), MATCH, WRAP);
        pad(item, 14, 14, 14, 14);
        int color = colorOf(j);
        LinearLayout r = add(item, row(), MATCH, WRAP);
        add(r, limit(text(value(j, "title"), 15, TEXT, true), 2), 0, WRAP, 1);
        space(r, 8);
        TextView time = add(r, text(duration(j), 13, color, true), WRAP, WRAP);
        if (active) taskTimes.put(time, j);
        space(item, 6);
        LinearLayout status = add(item, row(), MATCH, WRAP);
        add(status, point(color), 7, 7);
        space(status, 7);
        add(status, limit(text(value(j, "phase"), 13, color, false), 2), 0, WRAP, 1);
        if (!active) {
          space(status, 6);
          add(status, text(age(j.optLong("ended")), 12, FAINT, false), WRAP, WRAP);
        }
        touch(
            item,
            0,
            13,
            () -> {
              if (j.optJSONObject("question") != null) goJob(j);
              else detail(j);
            });
      }
    }
    if (taskList.getChildCount() == 0)
      empty(
          taskList, "activity", str(R.string.no_running_tasks), str(R.string.send_a_message_in_a));
  }

  void stop(JSONObject job) {
    LinearLayout l = sheet(str(R.string.stop_this_task));
    description(l, value(job, "title") + str(R.string.stop_keeps_changes));
    add(
        l,
        pill(
            str(R.string.stop_task),
            RED,
            faint(RED),
            () -> {
              closeSheet();
              run(
                  "stop",
                  obj("id", job.optString("id")),
                  r -> {
                    hint(str(R.string.stop_requested));
                    sync();
                  });
            }),
        MATCH,
        49);
    space(l, 4);
    add(l, pill(str(R.string.keep_working), TEXT, 0, this::closeSheet), MATCH, 46);
  }

  void detail(JSONObject job) {
    String id = value(job, "id");
    LinearLayout l = sheet(str(R.string.progress));
    Dialog d = sheet;
    TextView waiting = description(l, str(R.string.loading_details));
    app.request(
        () -> app.api.call("job", obj("id", id)),
        j -> {
          if (d != sheet || !alive()) return;
          l.removeAllViews();
          LinearLayout w = add(l, col(), MATCH, WRAP);
          pad(w, 9, 0, 9, 10);
          label(w, value(j, "title"), 16, TEXT, true);
          space(w, 6);
          label(w, value(j, "phase") + "  ·  " + duration(j), 14, colorOf(j), true);
          String model = modelName(value(j, "model")), effort = value(j, "effort");
          if (!model.equals(str(R.string.auto))) {
            space(w, 5);
            label(
                w, model + (effort.isEmpty() ? "" : "  ·  " + effortName(effort)), 13, SUB, false);
          }
          space(w, 14);
          if (j.optJSONObject("question") != null)
            primary(w, str(R.string.reply_to_codex), () -> showQuestion(j));
          if (page != THREAD && !value(j, "chat").isEmpty()) {
            space(w, 5);
            add(w, pill(str(R.string.open_chat), MINT, GREEN, () -> goJob(j)), MATCH, 46);
          }
          if (running(j)) {
            LinearLayout actions = add(w, row(), MATCH, WRAP);
            space(w, 6);
            add(actions, pill(str(R.string.refresh), SUB, RAISED, () -> detail(j)), 0, 44, 1);
            space(actions, 6);
            add(actions, pill(str(R.string.stop), RED, faint(RED), () -> stop(j)), 0, 44, 1);
          }
          String prompt = value(j, "prompt"), result = value(j, "result");
          if (!prompt.isEmpty()) {
            section(w, str(R.string.prompt));
            TextView body = label(w, shortText(prompt, 3500), 14, TEXT, false);
            body.setTextIsSelectable(true);
            if (!running(j))
              option(w, "copy", SUB, str(R.string.copy_prompt), "", () -> copy(prompt));
          }
          if (!result.isEmpty()) {
            section(w, str(R.string.reply));
            ReplyView body = add(w, new ReplyView(this, 15), MATCH, WRAP);
            body.bind(
                shortText(result, Markdown.hasStructure(result) ? Markdown.PAGE_CHARS : 7500),
                false);
            option(w, "copy", SUB, str(R.string.copy_reply), "", () -> copy(result));
          }
          JSONArray steps = array(j, "plan"), files = array(j, "changes"), logs = array(j, "logs");
          if (steps.length() > 0) {
            section(w, str(R.string.plan_steps));
            for (int i = 0; i < steps.length(); i++) {
              JSONObject step = steps.optJSONObject(i);
              String status = value(step, "status");
              LinearLayout item = add(w, row(), MATCH, WRAP);
              pad(item, 0, 5, 0, 5);
              boolean done = status.equals("completed"), active = status.equals("inProgress");
              add(
                  item,
                  symbol(
                      done ? "check" : active ? "activity" : "clock",
                      done ? MINT : active ? BLUE : FAINT,
                      18),
                  20,
                  22);
              space(item, 10);
              add(item, text(value(step, "step"), 14, active ? TEXT : SUB, active), 0, WRAP, 1);
            }
          }
          if (files.length() > 0) {
            section(w, str(R.string.changed_files));
            for (int i = 0; i < files.length(); i++) {
              JSONObject file = files.optJSONObject(i);
              String path = value(file, "name");
              String kind = value(file, "action");
              option(
                  w,
                  "file",
                  BLUE,
                  new File(path).getName(),
                  kind.equals("add")
                      ? str(R.string.added)
                      : kind.equals("delete") ? str(R.string.deleted) : str(R.string.modified),
                  () -> diff(file, j));
            }
          }
          if (logs.length() > 0) {
            section(w, str(R.string.activity));
            for (int i = logs.length() - 1; i >= 0; i--) {
              JSONObject log = logs.optJSONObject(i);
              LinearLayout row = add(w, row(), MATCH, WRAP);
              pad(row, 0, 6, 0, 6);
              add(
                  row,
                  text(timeLength(log.optLong("at") - j.optLong("started")), 12, FAINT, false),
                  52,
                  WRAP);
              add(row, text(value(log, "text"), 13, SUB, false), 0, WRAP, 1);
            }
          }
        },
        e -> {
          if (d == sheet) waiting.setText(explain(e));
        });
  }

  void diff(JSONObject file, JSONObject j) {
    LinearLayout p = sheet(str(R.string.changes));
    description(p, value(file, "name")).setTextIsSelectable(true);
    String diff = value(file, "diff");
    if (diff.isEmpty()) diff = str(R.string.codex_did_not_return_a);
    SpannableStringBuilder s = new SpannableStringBuilder();
    for (String line : diff.split("\n")) {
      int start = s.length();
      s.append(line).append('\n');
      int color =
          line.startsWith("+")
              ? MINT
              : line.startsWith("-") ? RED : line.startsWith("@@") ? BLUE : SUB;
      span(s, new ForegroundColorSpan(color), start);
    }
    TextView t = label(p, "", 13, TEXT, false);
    t.setTypeface(Typeface.MONOSPACE);
    t.setText(s);
    t.setTextIsSelectable(true);
    t.setBackground(bg(WALL, 12));
    pad(t, 10, 10, 10, 10);
    if (diff.length() >= 8000) description(p, str(R.string.showing_the_first_part_of));
    space(p, 10);
    add(p, pill(str(R.string.back_to_task), MINT, GREEN, () -> detail(j)), MATCH, 46);
  }

  void orientation() {
    setRequestedOrientation(
        app.prefs.getInt("orientation", ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED));
  }

  void more() {
    bar(body, str(R.string.more), false, null);
    LinearLayout p = scroll(body);
    pad(p, 14, 0, 14, 24);
    LinearLayout link = card(p);
    LinearLayout head = add(link, row(), MATCH, WRAP);
    pad(head, 14, 15, 12, 15);
    Ink computer = add(head, symbol("monitor", MINT, 23), 39, 39);
    computer.setBackground(bg(GREEN, 12));
    space(head, 12);
    LinearLayout titles = add(head, col(), 0, WRAP, 1);
    label(titles, app.api.address(), 15, TEXT, true);
    space(titles, 5);
    status(titles);
    action(head, "refresh", str(R.string.refresh), SUB, () -> refresh(true));
    line(link, 60);
    option(
        link,
        "activity",
        MINT,
        str(R.string.codex_limits),
        str(R.string.remaining_usage_and_reset_times),
        this::limits);
    section(p, str(R.string.replies_and_questions));
    String mode = app.prefs.getString("alerts", "all");
    LinearLayout notifications = card(p);
    option(
        notifications,
        "bell",
        AMBER,
        str(R.string.notifications),
        alertName(mode),
        this::alertPicker);
    line(notifications, 60);
    boolean pop = app.prefs.getBoolean("pop", true);
    option(
        notifications,
        "chat",
        BLUE,
        str(R.string.open_questions),
        pop ? str(R.string.immediately_in_the_current_chat) : str(R.string.when_you_tap_the_card),
        () -> {
          LinearLayout w = sheet(str(R.string.codex_questions));
          description(w, str(R.string.codex_can_offer_choices_or));
          choice(
              w,
              str(R.string.show_immediately),
              str(R.string.in_the_open_chat),
              pop,
              () -> pref("pop", true));
          choice(
              w,
              str(R.string.open_on_tap),
              str(R.string.keep_a_card_above_the),
              !pop,
              () -> pref("pop", false));
        });
    section(p, str(R.string.app));
    LinearLayout settings = card(p);
    option(
        settings,
        "activity",
        MINT,
        str(R.string.data_transfer),
        app.api.mobile ? str(R.string.small_chunks) : str(R.string.whole_files),
        () -> {
          LinearLayout panel = sheet(str(R.string.data_transfer));
          choice(
              panel,
              str(R.string.small_chunks),
              str(R.string.recommended_for_mobile_networks_and),
              app.api.mobile,
              () -> network(true));
          choice(
              panel,
              str(R.string.whole_files),
              str(R.string.fast_network),
              !app.api.mobile,
              () -> network(false));
        });
    line(settings, 60);
    int sz = app.prefs.getInt("size", 16);
    option(
        settings,
        "text",
        PURPLE,
        str(R.string.text_size),
        sz == 14 ? str(R.string.compact) : sz == 18 ? str(R.string.large) : str(R.string.standard),
        () -> {
          LinearLayout w = sheet(str(R.string.message_text));
          for (int s : new int[] {14, 16, 18})
            choice(
                w,
                s == 14
                    ? str(R.string.compact)
                    : s == 18 ? str(R.string.large) : str(R.string.standard),
                "",
                sz == s,
                () -> pref("size", s));
        });
    line(settings, 60);
    int rot = app.prefs.getInt("orientation", -1);
    String[] rotations = {
      str(R.string.system_default), str(R.string.portrait), str(R.string.landscape)
    };
    int[] values = {-1, 1, 0};
    option(
        settings,
        "monitor",
        BLUE,
        str(R.string.screen_rotation),
        rotations[rot < 0 ? 0 : rot == 1 ? 1 : 2],
        () -> {
          LinearLayout w = sheet(str(R.string.screen_rotation));
          for (int i = 0; i < 3; i++) {
            int v = values[i];
            choice(
                w,
                rotations[i],
                "",
                v == rot,
                () -> {
                  pref("orientation", v);
                  orientation();
                });
          }
        });
    line(settings, 60);
    option(
        settings,
        "refresh",
        MINT,
        str(R.string.check_for_updates),
        "Codex Droid  " + installedVersion(),
        updates::check);
    line(settings, 60);
    option(settings, "alert", BLUE, str(R.string.report_a_bug), "", this::reportBug);
    line(settings, 60);
    option(
        settings,
        "exit",
        RED,
        str(R.string.disconnect_phone),
        "",
        () -> {
          LinearLayout w = sheet(str(R.string.disconnect_this_phone));
          description(w, str(R.string.unpair_notice));
          add(
              w,
              pill(
                  str(R.string.disconnect_phone),
                  RED,
                  faint(RED),
                  () -> {
                    app.request(
                        () -> app.api.call("unpair", obj()),
                        data -> app.disconnect(),
                        e -> {
                          if (!alive()) return;
                          LinearLayout l = sheet(str(R.string.pc_unavailable));
                          description(l, str(R.string.offline_unpair));
                          add(
                              l,
                              pill(
                                  str(R.string.clear_local_data), RED, faint(RED), app::disconnect),
                              MATCH,
                              48);
                        });
                  }),
              MATCH,
              48);
        });
  }

  String installedVersion() {
    return app.releases.installed.versionName;
  }

  void pref(String key, Object value) {
    SharedPreferences.Editor edit = app.prefs.edit();
    if (value instanceof Integer) edit.putInt(key, (Integer) value);
    else if (value instanceof Boolean) edit.putBoolean(key, (Boolean) value);
    else edit.putString(key, String.valueOf(value));
    edit.apply();
    library(MORE);
  }

  void network(boolean mobile) {
    app.api.mobile = mobile;
    pref("mobile", mobile);
  }

  String alertName(String mode) {
    return mode.equals("questions")
        ? str(R.string.questions_only)
        : mode.equals("quiet")
            ? str(R.string.silent)
            : mode.equals("off") ? str(R.string.off) : str(R.string.questions_and_replies);
  }

  void alertPicker() {
    LinearLayout p = sheet(str(R.string.notifications));
    description(p, str(R.string.notification_summary));
    for (String mode : new String[] {"all", "questions", "quiet", "off"})
      choice(
          p,
          alertName(mode),
          "",
          mode.equals(app.prefs.getString("alerts", "all")),
          () -> pref("alerts", mode));
    option(
        p,
        "bell",
        BLUE,
        str(R.string.android_settings),
        str(R.string.sounds_and_pop_up_banners),
        this::notificationSettings);
  }

  void notificationSettings() {
    try {
      startActivity(
          new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
              .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
    } catch (Exception e) {
      hint(str(R.string.open_android_notification_settings));
    }
  }

  void limits() {
    LinearLayout p = sheet(str(R.string.codex_limits));
    Dialog d = sheet;
    TextView wait = description(p, str(R.string.checking_subscription));
    app.request(
        () -> app.api.call("limits", obj()),
        data -> {
          if (sheet != d || !alive()) return;
          p.removeAllViews();
          for (String s : value(data, "text").split("\n")) {
            if (s.isEmpty()) continue;
            java.util.regex.Matcher m =
                java.util.regex.Pattern.compile("(\\d{1,3})(?:[.,]\\d+)?%").matcher(s);
            if (m.find()) {
              int n = Math.min(100, Integer.parseInt(m.group(1)));
              LinearLayout c = add(p, col(), MATCH, WRAP);
              pad(c, 10, 9, 10, 16);
              label(c, s, 15, TEXT, true);
              space(c, 10);
              LinearLayout track = add(c, row(), MATCH, 8);
              track.setBackground(bg(EDGE, 5));
              if (n > 0) {
                View v = add(track, new View(this), 0, MATCH, n);
                v.setBackground(bg(n > 20 ? MINT : AMBER, 5));
              }
              if (n < 100) add(track, new Space(this), 0, 0, 100 - n);
            } else description(p, s);
          }
          space(p, 10);
          add(p, pill(str(R.string.refresh), MINT, GREEN, this::limits), MATCH, 46);
        },
        e -> {
          if (sheet == d) wait.setText(explain(e));
        });
  }

  void showUpdate() {
    if (updatePrompt == null) return;
    JSONObject v = updates.best();
    updatePrompt.setVisibility(v != null ? View.VISIBLE : View.GONE);
    if (v != null)
      updatePrompt.setText(str(R.string.update_prefix) + v.optString("version") + "  →");
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (updates != null) updates.result(requestCode, resultCode);
  }
}
