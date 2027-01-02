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

public final class MainActivity extends LibraryActivity {
  private static final int PICK = 20, AUDIO = 22;
  final ArrayList<Uri> sharedUris = new ArrayList<>();
  String sharedText = "";
  FileExport pendingSave;
  Draft picking;
  String tid = "",
      fid = "",
      jid = "",
      older = "",
      lastQuestion = "",
      seenDone = "",
      model = "",
      effort = "",
      nativeModel = "",
      nativeEffort = "";
  String provisional = "", currentTitle = "";
  String pendingJob = "", pendingTurn = "";
  HistoryState threadState = new HistoryState();
  TextView historyNotice;
  ViewTreeObserver.OnGlobalLayoutListener fitComposer;
  private boolean openedNewChat;
  boolean loadingModels, wantModels, wantEffort, remoteChecking, answered, modeChosen, compact;
  String mode = "";
  long checkedLive;
  JSONObject settings, localJob, external;
  TextView title,
      subhead,
      earlier,
      modelView,
      effortView,
      planView,
      accessView,
      jobText,
      jobTimer,
      jobAction,
      helper,
      emptyInfo;
  Ink stopButton, send, microphone, clip, endButton;
  LinearLayout tracker, jobBox, composer, modelRow, attachRail, chatEmpty;
  HorizontalScrollView attachScroll;
  ListView history;
  MessageAdapter feed;
  final ArrayList<JSONObject> messages = new ArrayList<>();
  JSONArray documents = new JSONArray();
  EditText input;
  MediaRecorder recorder;
  long recordingStarted;
  File sound;
  Draft draft;
  Dialog questionDialog;
  final Map<String, Draft> drafts = new HashMap<>();
  final Set<String> checkedDrafts = new HashSet<>();
  JSONObject restoring;

  static final class Draft {
    String tag, text = "", retry = "", signature = "", error = "";
    JSONObject submitted;
    String model = "", effort = "", mode = "";
    boolean override, fullAccess;
    int transfers;
    boolean submitting, loaded, recordingUpload;
    final ArrayList<JSONObject> files = new ArrayList<>();

    Draft(String tag) {
      this.tag = tag;
    }
  }

  void saveDraft(Draft d) {
    if (!authorized || !d.loaded) return;
    if (d.tag.startsWith("new.")) {
      preview(d, System.currentTimeMillis() / 1000);
      if (rows != null) filter();
    }
    app.cache(d.tag, packDraft(d));
  }

  private void preview(Draft d, long time) {
    String text = shortText(d.text.trim(), 105).replace('\n', ' ').replace('\r', ' ');
    if (text.isEmpty() && !d.files.isEmpty()) text = str(R.string.attachments);
    newChats.draft(d.tag.substring(4), text, d.retry, d.submitting, time);
  }

  // Include drafts written before the list existed. The encrypted files remain the only
  // persistent copy. Check each catalog folder (and the default directory) once per session.
  @Override
  void setIndex(JSONObject data) {
    super.setIndex(data);
    if (!authorized || demoSession) return;
    List<String> missing = new ArrayList<>();
    if (newChats.scan("")) missing.add("");
    for (String id : folders.keySet()) if (newChats.scan(id)) missing.add(id);
    if (missing.isEmpty()) return;
    int auth = app.authGeneration;
    app.disk.execute(
        () -> {
          Map<Draft, Long> found = new LinkedHashMap<>();
          for (String id : missing) {
            if (auth != app.authGeneration || app.api.token.isEmpty()) return;
            try {
              Draft d = new Draft(DraftStore.key("", "", id));
              if (readDraft(d)) found.put(d, app.api.modified(d.tag) / 1000);
            } catch (Exception ignored) {
              // Opening the draft retries the read and reports an error without overwriting it.
            }
          }
          if (found.isEmpty()) return;
          app.ui.post(
              () -> {
                if (auth != app.authGeneration || !alive()) return;
                for (Map.Entry<Draft, Long> entry : found.entrySet()) {
                  Draft d = entry.getKey();
                  if (drafts.containsKey(d.tag)) continue;
                  preview(d, entry.getValue());
                  if (d.submitted != null) {
                    drafts.put(d.tag, d);
                    confirmFromSync(d);
                  }
                }
                filter();
              });
        });
  }

  String packDraft(Draft d) {
    return d.text.isEmpty()
            && d.files.isEmpty()
            && !d.override
            && (!d.fullAccess || d.submitted == null)
        ? ""
        : obj(
                "text",
                d.text,
                "files",
                new JSONArray(d.files),
                "retry",
                d.retry,
                "signature",
                d.signature,
                "submitted",
                d.submitted,
                "override",
                d.override,
                "fullAccess",
                d.fullAccess,
                "model",
                d.model,
                "effort",
                d.effort,
                "mode",
                d.mode)
            .toString();
  }

  void accepted(Draft d, String id, String chat) {
    String source = d.tag;
    String target = DraftStore.accept(source, d.retry, id, chat);
    d.retry = d.signature = d.error = "";
    d.submitted = null;
    if (source.equals(target)) {
      saveDraft(d);
      return;
    }
    String saved = packDraft(d);
    if (source.startsWith("new.")) newChats.draft(source.substring(4), "", "", false, 0);
    drafts.remove(source, d);
    d.tag = target;
    drafts.putIfAbsent(target, d);
    int auth = app.authGeneration;
    app.disk.execute(
        () -> {
          if (auth != app.authGeneration || app.api.token.isEmpty()) return;
          try {
            DraftStore.transfer(app.api, id, source, target, saved);
          } catch (Exception e) {
            app.ui.post(
                () -> {
                  if (auth == app.authGeneration && alive()) hint(str(R.string.draft_not_saved));
                });
          }
        });
  }

  private boolean saveScheduled;

  final Runnable saveLater =
      () -> {
        saveScheduled = false;
        if (page == THREAD && draft != null) saveDraft(draft);
      };

  // Disk executor only. A read failure must never become an empty draft on pause.
  private boolean readDraft(Draft d) throws Exception {
    String saved = app.api.demo == null ? app.api.read(d.tag) : "";
    if (!saved.isEmpty()) {
      JSONObject data = new JSONObject(saved);
      d.text = value(data, "text");
      d.retry = value(data, "retry");
      d.signature = value(data, "signature");
      d.submitted = data.optJSONObject("submitted");
      d.override = data.optBoolean("override");
      d.fullAccess = data.optBoolean("fullAccess");
      d.mode = value(data, "mode");
      d.model = value(data, "model");
      d.effort = value(data, "effort");
      JSONArray fs = array(data, "files");
      for (int i = 0; i < fs.length(); i++) d.files.add(fs.optJSONObject(i));
    }
    d.loaded = true;
    return !saved.isEmpty();
  }

  void loadDraft(String tag) {
    draft = drafts.get(tag);
    if (draft != null && draft.loaded) {
      applyDraft();
      return;
    }
    draft = new Draft(tag);
    drafts.put(tag, draft);
    Draft d = draft;
    int g = generation;
    app.disk.execute(
        () -> {
          Draft saved = new Draft(tag);
          try {
            readDraft(saved);
          } catch (Exception ignored) {
            app.ui.post(
                () -> {
                  if (here(g) && d == draft) message(str(R.string.draft_read_failed), true);
                });
            return;
          }
          app.ui.post(
              () -> {
                if (!here(g) || d != draft) return;
                if (!tag.equals(d.tag)) {
                  loadDraft(d.tag);
                  return;
                }
                draft = saved;
                drafts.put(tag, draft);
                applyDraft();
              });
        });
  }

  void applyDraft() {
    if (restoring != null && jid.equals(value(restoring, "id"))) {
      JSONObject failed = restoring;
      restoring = null;
      if (draft.submitting
          || draft.transfers != 0
          || !draft.text.isEmpty()
          || !draft.files.isEmpty()
          || draft.override) {
        hint(str(R.string.draft_occupied));
      } else {
        draft.text = value(failed, "prompt");
        draft.model = value(failed, "model");
        draft.effort = value(failed, "effort");
        draft.mode = value(failed, "mode");
        draft.override = true;
        draft.fullAccess = tid.isEmpty() && "full".equals(value(failed, "access"));
        draft.retry = draft.signature = "";
        draft.submitted = null;
        JSONArray files = array(failed, "recoverFiles");
        for (int i = 0; i < files.length(); i++) draft.files.add(files.optJSONObject(i));
        if (failed.optBoolean("expired")) draft.error = str(R.string.restore_expired);
        saveDraft(draft);
      }
    }
    if (draft.override) {
      modeChosen = true;
      mode = draft.mode;
      model = draft.model;
      effort = draft.effort;
      updateModel();
    }
    input.setEnabled(!draft.submitting);
    input.setText(draft.text);
    input.setSelection(input.length());
    renderFiles();
    renderControls();
    if (!confirmFromSync(draft) && hasShared() && !draft.submitting) confirmShare();
  }

  @Override
  void restoreDraft(JSONObject job) {
    closeSheet();
    String chat = value(job, "chat"), folder = value(job, "folder");
    JSONObject row = chats.byId.get(chat);
    if (!chat.isEmpty() && row == null) row = obj("id", chat, "title", value(job, "title"));
    restoring = job;
    open(row, "draft".equals(value(job, "state")) ? null : job, folder);
  }

  @Override
  void reconcileDrafts(JSONObject snapshot) {
    for (Draft pending : new ArrayList<>(drafts.values())) confirmFromSync(pending);
    JSONArray jobs = array(snapshot, "jobs");
    for (int i = 0; i < jobs.length(); i++) bindDraft(jobs.optJSONObject(i));
  }

  void bindDraft(JSONObject job) {
    String id = value(job, "id"), chat = value(job, "chat");
    if (id.isEmpty() || chat.isEmpty() || app.api.demo != null) return;
    String source = "task." + id, target = "draft." + chat;
    Draft waiting = drafts.get(source);
    if (waiting != null && waiting.submitting) return;
    if (waiting == null && !checkedDrafts.add(id)) return;
    if (waiting != null) {
      checkedDrafts.add(id);
      saveDraft(waiting);
      drafts.remove(source);
      waiting.tag = target;
      drafts.putIfAbsent(target, waiting);
    }
    int auth = app.authGeneration;
    app.disk.execute(
        () -> {
          if (auth != app.authGeneration || app.api.token.isEmpty()) return;
          try {
            if (!DraftStore.migrate(app.api, id, chat)) return;
            app.ui.post(
                () -> {
                  if (auth != app.authGeneration || !alive()) return;
                  Draft d = drafts.get(target);
                  if (d == null
                      || !d.loaded
                      || d.submitting
                      || d.transfers != 0
                      || !d.text.isEmpty()
                      || !d.files.isEmpty()
                      || d.override) return;
                  drafts.remove(target);
                  if (page == THREAD && draft == d) loadDraft(target);
                });
          } catch (Exception e) {
            app.ui.post(
                () -> {
                  if (auth == app.authGeneration && alive()) {
                    checkedDrafts.remove(id);
                    hint(str(R.string.draft_not_saved));
                  }
                });
          }
        });
  }

  void rememberSelection() {
    if (draft != null && draft.loaded) {
      draft.override = true;
      draft.model = model;
      draft.effort = effort;
      draft.mode = mode;
      saveDraft(draft);
    }
    updateModel();
  }

  @Override
  void disconnected() {
    super.disconnected();
    drafts.clear();
    checkedDrafts.clear();
    restoring = null;
    picking = null;
    if (pendingSave != null) pendingSave.cancel();
    thumbnails.evictAll();
    documents = new JSONArray();
    settings = localJob = external = null;
  }

  @Override
  void beforeLeave() {
    if (fitComposer != null && body.getViewTreeObserver().isAlive())
      body.getViewTreeObserver().removeOnGlobalLayoutListener(fitComposer);
    fitComposer = null;
    timer.removeCallbacks(saveLater);
    saveScheduled = false;
    if (draft != null) {
      if (draft.text.isEmpty() && draft.files.isEmpty() && draft.submitted == null)
        draft.fullAccess = false;
      saveDraft(draft);
    }
    cancelRecording(false);
    messages.clear();
    previews.clear();
    previewBusy = false;
    questionDialog = null;
    if (history != null) history.setAdapter(null);
    history = null;
    feed = null;
    input = null;
    composer = null;
    chatEmpty = null;
    draft = null;
  }

  @Override
  public void onBackPressed() {
    if (page == THREAD && recorder != null) {
      cancelRecording(true);
      return;
    }
    if (page == THREAD && openedNewChat && draft != null
        && (!tid.isEmpty() || !jid.isEmpty() || !draft.text.trim().isEmpty()
            || !draft.files.isEmpty() || draft.transfers > 0 || draft.submitting)) {
      // A new draft or sent request lives at the top, even if New was tapped far down a list.
      listStart = listOffset = 0;
      query = "";
      favoritesOnly = false;
      if (origin != FOLDERS || folder.isEmpty() || !folder.equals(fid)) {
        origin = RECENT;
        folder = "";
      }
    }
    super.onBackPressed();
  }

  @Override
  protected void onPause() {
    timer.removeCallbacks(saveLater);
    saveScheduled = false;
    if (page == THREAD && draft != null) saveDraft(draft);
    super.onPause();
  }

  @Override
  protected void onStop() {
    if (recorder != null) cancelRecording(true);
    super.onStop();
  }

  @Override
  boolean hasShared() {
    return !sharedText.isEmpty() || !sharedUris.isEmpty();
  }

  @Override
  void dropShared() {
    sharedUris.clear();
    sharedText = "";
  }

  void addUri(ArrayList<Uri> uris, Uri uri) {
    // Keep one extra distinct URI so a multi-share can fail visibly instead of dropping a file.
    if (uri != null
        && "content".equals(uri.getScheme())
        && uris.size() <= InputLimits.FILES
        && !uris.contains(uri)) uris.add(uri);
  }

  @Override
  void receive(Intent in) {
    if (in == null) return;
    try {
      String act = in.getAction();
      if (Intent.ACTION_SEND.equals(act) || Intent.ACTION_SEND_MULTIPLE.equals(act)) {
        if (app.api.demo != null) {
          hint(str(R.string.demo_hint));
          setIntent(new Intent(this, MainActivity.class));
          return;
        }
        dropShared();
        CharSequence raw = in.getCharSequenceExtra(Intent.EXTRA_TEXT);
        if (raw != null) sharedText = raw.toString();
        if (Intent.ACTION_SEND.equals(act))
          addUri(sharedUris, in.getParcelableExtra(Intent.EXTRA_STREAM));
        else {
          ArrayList<Uri> uris = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
          if (uris != null) for (Uri u : uris) addUri(sharedUris, u);
        }
        ClipData clips = in.getClipData();
        if (clips != null)
          for (int i = 0; i < clips.getItemCount(); i++)
            addUri(sharedUris, clips.getItemAt(i).getUri());
        if (sharedUris.size() > InputLimits.FILES
            || InputLimits.tooLong(sharedText, InputLimits.MESSAGE)) {
          hint(
              str(
                  sharedUris.size() > InputLimits.FILES
                      ? R.string.up_to_files_per_message
                      : R.string.too_long_share));
          dropShared();
        } else if (authorized && hasShared()) switchPage(RECENT);
        else if (!hasShared()) hint(str(R.string.open_a_chat_and_use));
      } else if (act != null && act.startsWith("io.github.codexdroid.JOB.")) {
        String job = in.getStringExtra("job");
        if (job != null && (job.isEmpty() || job.matches("[a-z0-9-]{16,64}"))) {
          openJob = job;
          if (authorized) {
            maybeOpen();
            sync();
          }
        }
      }
    } catch (RuntimeException ignored) {
      hint(str(R.string.cannot_open_attachment));
    }
    setIntent(new Intent(this, MainActivity.class));
  }

  void confirmShare() {
    LinearLayout l = sheet(str(R.string.add_to_draft));
    description(
        l,
        (sharedUris.isEmpty() ? "" : str(R.string.files_prefix) + sharedUris.size() + "\n")
            + shortText(sharedText, 240)
            + (sharedText.isEmpty() ? "" : "\n\n")
            + str(R.string.share_title_prefix)
            + currentTitle
            + str(R.string.share_title_suffix));
    primary(
        l,
        str(R.string.add),
        () -> {
          if (draft == null || draft.submitting) return;
          if (draft.files.size() + draft.transfers + sharedUris.size() > InputLimits.FILES) {
            hint(str(R.string.up_to_files_per_message));
            return;
          }
          if (!sharedText.isEmpty()
              && InputLimits.length(sharedText)
                      + InputLimits.length(draft.text)
                      + (draft.text.isEmpty() ? 0 : 1)
                  > InputLimits.MESSAGE) {
            hint(str(R.string.too_long_share));
            return;
          }
          closeSheet();
          if (!sharedText.isEmpty()) appendText(sharedText);
          if (!sharedUris.isEmpty()) attach(new ArrayList<>(sharedUris), draft);
          dropShared();
        });
    space(l, 4);
    add(
        l,
        pill(
            str(R.string.another_chat),
            SUB,
            0,
            () -> {
              closeSheet();
              switchPage(RECENT);
            }),
        MATCH,
        WRAP);
  }

  @Override
  void enterChat(JSONObject chat, JSONObject job, String target) {
    openedNewChat = chat == null && job == null;
    tid = value(chat, "id");
    fid = target;
    jid = value(job, "id");
    if (restoring != null && !jid.equals(value(restoring, "id"))) restoring = null;
    reconcileDrafts(app.snapshot);
    if (job != null) bindDraft(job);
    localJob = job;
    external = settings = null;
    older = lastQuestion = seenDone = provisional = "";
    nativeModel = value(chat, "model");
    nativeEffort = value(chat, "effort");
    model = effort = "";
    loadingModels =
        wantModels = wantEffort = remoteChecking = answered = modeChosen = compact = false;
    checkedLive = 0;
    mode = value(job, "mode");
    documents = new JSONArray();
    messages.clear();
    threadState = new HistoryState();
    pendingJob = pendingTurn = "";
    currentTitle =
        chat == null
            ? job == null ? str(R.string.new_chat) : value(job, "title")
            : value(chat, "title");
    LinearLayout top = add(body, row(), MATCH, 61);
    pad(top, 3, 0, 5, 0);
    action(top, "back", str(R.string.back), TEXT, this::onBackPressed);
    LinearLayout labels = add(top, col(), 0, WRAP, 1);
    title = limit(label(labels, currentTitle, 16, TEXT, true), 1);
    space(labels, 4);
    String project = folderTitle(fid);
    subhead = limit(label(labels, project, 12, SUB, false), 1);
    touch(labels, 0, 8, this::chatMenu);
    action(top, "file", str(R.string.chat_files), SUB, this::showChatFiles);
    action(top, "more", str(R.string.chat_settings), TEXT, this::chatMenu);
    line(body, 0);
    historyNotice = middle(add(body, text("", 13, AMBER, true), MATCH, WRAP));
    historyNotice.setMinHeight(dp(48));
    historyNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    pad(historyNotice, 12, 6, 12, 6);
    touch(
        historyNotice,
        PANEL,
        0,
        () -> {
          if (threadState.loading) return;
          if (threadState.earlier && !threadState.expired && !older.isEmpty())
            readHistory(older, false);
          else readHistory("", true);
        });
    FrameLayout center = add(body, new FrameLayout(this), MATCH, 0, 1);
    history = list();
    history.setStackFromBottom(true);
    history.setSelector(new ColorDrawable(0));
    history.setTranscriptMode(ListView.TRANSCRIPT_MODE_NORMAL);
    center.addView(history, new FrameLayout.LayoutParams(MATCH, MATCH));
    earlier = middle(text("", 14, MINT, true));
    pad(earlier, 12, 16, 12, 16);
    touch(
        earlier,
        0,
        15,
        () -> {
          if (threadState.expired) readHistory("", true);
          else if (!older.isEmpty()) readHistory(older, false);
        });
    history.addHeaderView(earlier, null, false);
    feed = new MessageAdapter();
    history.setAdapter(feed);
    chatEmpty = col();
    chatEmpty.setGravity(Gravity.CENTER_HORIZONTAL | Gravity.CENTER_VERTICAL);
    pad(chatEmpty, 24, 0, 24, 0);
    center.addView(chatEmpty, new FrameLayout.LayoutParams(MATCH, MATCH));
    Ink mark = add(chatEmpty, symbol("droid", MINT, 30), 61, 61);
    mark.setBackground(bg(GREEN, 21));
    space(chatEmpty, 16);
    TextView headline =
        middle(
            label(
                chatEmpty,
                tid.isEmpty() ? str(R.string.where_shall_we_start) : str(R.string.opening_chat),
                21,
                TEXT,
                true));
    space(chatEmpty, 10);
    emptyInfo =
        middle(
            label(chatEmpty, tid.isEmpty() ? str(R.string.empty_chat_help) : "", 14, SUB, false));
    emptyInfo.setLineSpacing(dp(3), 1f);
    chatEmpty.setTag(headline);
    endButton = icon("end", str(R.string.jump_to_latest), TEXT, 21, this::toBottom);
    endButton.setElevation(dp(4));
    touch(endButton, RAISED, 22, this::toBottom);
    FrameLayout.LayoutParams floating =
        new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END | Gravity.BOTTOM);
    floating.setMargins(0, 0, dp(14), dp(10));
    center.addView(endButton, floating);
    endButton.setVisibility(View.GONE);
    history.setOnScrollListener(
        new AbsListView.OnScrollListener() {
          public void onScrollStateChanged(AbsListView v, int state) {}

          public void onScroll(AbsListView v, int first, int visible, int total) {
            if (v != history) return;
            View child = v.getChildAt(visible - 1);
            boolean past =
                first + visible < total
                    || child != null && child.getBottom() > v.getHeight() + dp(120);
            endButton.setVisibility(total > 1 && past ? View.VISIBLE : View.GONE);
          }
        });
    tracker = add(body, row(), MATCH, WRAP);
    pad(tracker, 11, 4, 8, 4);
    jobBox = add(tracker, row(), 0, WRAP, 1);
    jobBox.setMinimumHeight(dp(48));
    pad(jobBox, 11, 7, 10, 7);
    jobAction = add(jobBox, text("●", 13, MINT, true), WRAP, WRAP);
    space(jobBox, 8);
    jobText = add(jobBox, limit(text("", 13, TEXT, true), 2), 0, WRAP, 1);
    space(jobBox, 7);
    jobTimer = add(jobBox, text("", 13, MINT, true), WRAP, WRAP);
    stopButton =
        action(
            tracker,
            "stop",
            str(R.string.stop_running_task),
            RED,
            () -> {
              JSONObject j = job();
              if (running(j)) stop(j);
            });
    tracker.setVisibility(View.GONE);
    helper = middle(label(body, "", 13, AMBER, false));
    pad(helper, 16, 5, 16, 7);
    helper.setVisibility(View.GONE);
    helper.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
    limit(helper, 2);
    composer = inset(add(body, col(), MATCH, WRAP), 10, 3, 10, 9);
    composer.setBackground(bg(INPUT, 22));
    pad(composer, 5, 2, 5, 5);
    attachScroll = add(composer, new HorizontalScrollView(this), MATCH, WRAP);
    attachScroll.setHorizontalScrollBarEnabled(false);
    attachRail = row();
    pad(attachRail, 4, 7, 4, 2);
    attachScroll.addView(attachRail);
    attachScroll.setVisibility(View.GONE);
    accessView = add(composer, middle(text("", 13, SUB, true)), MATCH, 48);
    accessView.setVisibility(View.GONE);
    modelRow = add(composer, row(), MATCH, 50);
    pad(modelRow, 2, 1, 2, 1);
    modelView = add(modelRow, limit(text("", 13, MINT, true), 1), 0, MATCH, 1);
    pad(modelView, 7, 1, 4, 1);
    touch(modelView, 0, 14, () -> selector(false));
    modelView.setContentDescription(str(R.string.model));
    planView = add(modelRow, middle(text(str(R.string.plan), 13, SUB, true)), WRAP, 48);
    planView.setMinimumWidth(dp(48));
    pad(planView, 9, 0, 9, 0);
    effortView = add(modelRow, limit(middle(text("", 13, SUB, true)), 1), 0, MATCH, 1);
    pad(effortView, 5, 1, 5, 1);
    touch(effortView, 0, 14, () -> selector(true));
    effortView.setContentDescription("Effort");
    LinearLayout field = add(composer, row(), MATCH, WRAP);
    field.setMinimumHeight(dp(49));
    pad(field, 0, 0, 3, 0);
    clip =
        action(
            field,
            "plus",
            str(R.string.photos_and_files),
            TEXT,
            () -> {
              if (app.api.demo == null) pickFiles();
              else hint(str(R.string.demo_hint));
            });
    input = add(field, input(str(R.string.message_codex), 16, true), 0, WRAP, 1);
    input.setEnabled(false);
    input.setMinHeight(dp(48));
    input.setMinWidth(0);
    // Preserve an oversized paste for editing. The encrypted draft owns this state.
    input.setSaveEnabled(false);
    input.addTextChangedListener(
        new Change() {
          public void changed(String s) {
            if (draft == null || !draft.loaded || s.equals(draft.text)) return;
            draft.text = s;
            // Keep a bounded save interval even while the user is continuously typing.
            if (!saveScheduled) {
              saveScheduled = true;
              timer.postDelayed(saveLater, 400);
            }
            renderControls(true);
          }
        });
    microphone =
        action(
            field,
            "mic",
            str(R.string.record_audio),
            SUB,
            () -> {
              if (app.api.demo == null) voice();
              else hint(str(R.string.demo_hint));
            });
    send = add(field, icon("send", str(R.string.send), INK, 22, this::submit), 48, 48);
    touch(send, MINT, 24, this::submit);
    int screenId = generation;
    fitComposer =
        () -> {
          if (!here(screenId) || page != THREAD || input == null || draft == null) return;
          int height = body.getHeight();
          if (height <= 0) return;
          float scale = getResources().getConfiguration().fontScale;
          boolean small = height < dp(scale >= 1.25f ? 350 : 295);
          if (compact != small) {
            compact = small;
            top.setVisibility(small ? View.GONE : View.VISIBLE);
            modelRow.setVisibility(small ? View.GONE : View.VISIBLE);
            renderControls();
            attachScroll.setVisibility(small || draft.files.isEmpty() ? View.GONE : View.VISIBLE);
          }
          // Budget for the actual line height, the keyboard and any visible status rows.
          // Moving inside the same size class must still recalculate the number of lines.
          int available = height - dp(34) - Math.min(dp(75), height / 4);
          for (View part :
              new View[] {top, historyNotice, tracker, helper, accessView, modelRow, attachScroll})
            if (part.getVisibility() == View.VISIBLE) available -= part.getHeight();
          int lines =
              Math.max(
                  1,
                  Math.min(
                      5,
                      (available - input.getPaddingTop() - input.getPaddingBottom())
                          / Math.max(1, input.getLineHeight())));
          if (input.getMaxLines() != lines) {
            input.setMaxLines(lines);
            EditText editor = input;
            editor.post(
                () -> {
                  if (editor == input && editor.hasFocus() && editor.getSelectionEnd() >= 0)
                    editor.bringPointIntoView(editor.getSelectionEnd());
                });
          }
        };
    body.getViewTreeObserver().addOnGlobalLayoutListener(fitComposer);
    loadDraft(DraftStore.key(tid, jid, fid));
    updateModel();
    showHistory();
    if (!tid.isEmpty()) readHistory("", false);
    if (job == null || !running(job)) loadSettings();
    chatJobs(obj(), app.snapshot);
    if (!tid.isEmpty() && !running(job())) checkDesktop();
    if (job != null && running(job)) getProvisional(job);
  }

  void chatMenu() {
    LinearLayout l = sheet(str(R.string.chat));
    description(l, currentTitle + "\n" + subhead.getText());
    if (!tid.isEmpty())
      option(
          l,
          "refresh",
          MINT,
          str(R.string.refresh_chat),
          "",
          () -> {
            closeSheet();
            readHistory("", true);
            loadSettings();
            checkDesktop();
          });
    option(
        l,
        "spark",
        MINT,
        str(R.string.model_and_effort),
        modelView.getText() + "  " + effortView.getText(),
        () -> {
          closeSheet();
          selector(false);
        });
    option(
        l,
        "file",
        BLUE,
        str(R.string.chat_files),
        "",
        () -> {
          closeSheet();
          showChatFiles();
        });
    JSONObject j = job();
    if (j != null)
      option(l, "activity", colorOf(j), str(R.string.progress), value(j, "phase"), () -> detail(j));
    if (draft != null && !draft.submitting && !draft.retry.isEmpty()) {
      String retry = draft.retry;
      option(
          l,
          "activity",
          AMBER,
          str(R.string.check_submission),
          str(R.string.check_submission_hint),
          () -> detail(obj("id", retry)));
    }
    option(l, "activity", PURPLE, str(R.string.codex_limits), "", this::limits);
    option(l, "alert", BLUE, str(R.string.report_a_bug), "", this::reportBug);
    if (!tid.isEmpty()) {
      favoriteOption(l, tid);
      option(
          l,
          "plus",
          MINT,
          str(R.string.new_chat),
          "",
          () -> {
            if (folders.containsKey(fid) && folders.get(fid).optBoolean("create"))
              open(null, null, fid);
            else chooseProject();
          });
    }
  }

  @Override
  void reportBug() {
    String diagnostics = bugReportDiagnostics();
    LinearLayout panel = sheet(str(R.string.report_a_bug));
    description(panel, str(R.string.bug_report_privacy));
    CheckBox include = add(panel, new CheckBox(this), MATCH, WRAP);
    include.setMinHeight(dp(48));
    include.setTextColor(TEXT);
    include.setText(R.string.bug_report_include_details);
    include.setChecked(true);
    TextView preview = description(panel, diagnostics);
    preview.setTypeface(Typeface.MONOSPACE);
    preview.setTextIsSelectable(true);
    preview.setBackground(bg(WALL, 13));
    pad(preview, 12, 9, 12, 9);
    include.setOnCheckedChangeListener(
        (v, checked) -> preview.setVisibility(checked ? View.VISIBLE : View.GONE));
    space(panel, 12);
    primary(
        panel,
        str(R.string.bug_report_continue),
        () -> {
          Uri.Builder url =
              Uri.parse("https://github.com/ArtyomKlimenko/codex_droid/issues/new")
                  .buildUpon()
                  .appendQueryParameter("template", "bug_report.yml");
          if (include.isChecked()) url.appendQueryParameter("diagnostics", diagnostics);
          try {
            startActivity(
                new Intent(Intent.ACTION_VIEW, url.build()).addCategory(Intent.CATEGORY_BROWSABLE));
          } catch (ActivityNotFoundException e) {
            hint(str(R.string.cannot_open_link_in_a));
          }
        });
  }

  private String bugReportDiagnostics() {
    // Keep the report limited to build info and fixed status labels.
    String screen = page == CONNECT ? "Setup" : page == THREAD ? "Chat" : "More";
    String connection;
    if (app.api.demo != null) connection = "Offline demo";
    else if (!app.api.connected()) connection = "Not paired";
    else if (online) connection = "Online";
    else connection = connectionError.isEmpty() ? "Checking" : "Offline";

    String report =
        "Codex Droid "
            + installedVersion()
            + "\nAndroid API "
            + Build.VERSION.SDK_INT
            + "\nScreen: "
            + screen
            + "\nConnection: "
            + connection;
    return page == THREAD ? report + "\nCodex turn: " + bugReportTurn() : report;
  }

  private String bugReportTurn() {
    if (external != null && external.optBoolean("active")) return "Running on desktop";
    JSONObject current = job();
    if (current == null) return "Idle";
    switch (current.optString("state")) {
      case "run":
        return "Running";
      case "question":
        return "Waiting for input";
      case "stopping":
        return "Stopping";
      case "done":
        return "Completed";
      case "stopped":
        return "Stopped";
      case "failed":
        return "Failed";
      default:
        return "Unknown";
    }
  }

  void message(String s, boolean error) {
    helper.setText(s);
    helper.setTextColor(error ? AMBER : SUB);
    helper.setVisibility(s.isEmpty() ? View.GONE : View.VISIBLE);
  }

  void appendText(String s) {
    if (input == null) return;
    if (input.length() > 0) input.append("\n");
    input.append(s);
    input.setSelection(input.length());
  }

  void updateModel() {
    JSONObject live = job();
    boolean inTurn = running(live);
    String m =
        inTurn && !value(live, "model").isEmpty()
            ? value(live, "model")
            : model.isEmpty() ? nativeModel : model;
    String e =
        inTurn && !value(live, "effort").isEmpty()
            ? value(live, "effort")
            : effort.isEmpty() ? nativeEffort : effort;
    modelView.setText(modelName(m) + "  ⌄");
    boolean narrow =
        getResources().getConfiguration().screenWidthDp < 355
            || getResources().getConfiguration().fontScale > 1.15f;
    effortView.setText((narrow ? "" : "Effort  ") + effortName(e) + "  ⌄");
    modelView.setContentDescription(str(R.string.model_prefix) + modelName(m));
    effortView.setContentDescription("Effort " + effortName(e));
    boolean plan = (inTurn ? value(live, "mode") : mode).equals("plan");
    planView.setText(plan ? str(R.string.plan_selected) : str(R.string.plan));
    planView.setTextColor(plan ? MINT : SUB);
    planView.setSelected(plan);
    planView.setContentDescription(str(plan ? R.string.plan_on : R.string.plan_off));
    planView.setVisibility(
        settings != null && !settings.optBoolean("canPlan", true) && !plan
            ? View.GONE
            : View.VISIBLE);
    touch(planView, plan ? GREEN : RAISED, 12, this::chooseMode);
  }

  void chooseMode() {
    if (running(job())) {
      hint(str(R.string.wait_for_the_task_to));
      return;
    }
    LinearLayout l = sheet(str(R.string.mode));
    boolean plan = mode.equals("plan");
    choice(
        l,
        str(R.string.standard),
        str(R.string.codex_uses_the_permissions_on),
        !plan,
        () -> {
          mode = plan ? "default" : mode;
          modeChosen = true;
          closeSheet();
          rememberSelection();
        });
    choice(
        l,
        str(R.string.plan),
        str(R.string.discuss_details_and_make_a),
        plan,
        () -> {
          mode = "plan";
          modeChosen = true;
          closeSheet();
          rememberSelection();
        });
  }

  private boolean supportsNewChatAccess() {
    return settings != null && settings.optBoolean("new_chat_access");
  }

  private void updateAccess() {
    boolean full = draft != null && draft.fullAccess;
    boolean visible = tid.isEmpty() && !running(job()) && (supportsNewChatAccess() || full);
    accessView.setVisibility(visible ? View.VISIBLE : View.GONE);
    if (!visible) return;
    accessView.setText(
        str(full ? R.string.chat_access_full : R.string.chat_access_default) + "  ⌄");
    accessView.setTextColor(full ? AMBER : SUB);
    touch(accessView, full ? PANEL : RAISED, 12, this::chooseAccess);
    accessView.setEnabled(draft != null && draft.loaded && !draft.submitting);
  }

  private void chooseAccess() {
    if (draft == null || !draft.loaded || draft.submitting || !tid.isEmpty() || running(job()))
      return;
    LinearLayout l = sheet(str(R.string.chat_access));
    choice(
        l,
        str(R.string.chat_access_default),
        str(R.string.chat_access_default_hint),
        !draft.fullAccess,
        () -> selectAccess(false));
    if (supportsNewChatAccess())
      choice(
          l,
          str(R.string.chat_access_full),
          str(R.string.chat_access_full_hint),
          draft.fullAccess,
          () -> selectAccess(true));
  }

  private void selectAccess(boolean full) {
    if (draft == null || draft.submitting || !tid.isEmpty() || running(job())) return;
    draft.fullAccess = full;
    saveDraft(draft);
    closeSheet();
    updateAccess();
  }

  void loadSettings() {
    if (loadingModels) return;
    int g = generation;
    String key = tid, target = fid;
    loadingModels = true;
    app.request(
        () -> app.api.call("settings", obj("chat", key, "folder", target)),
        data -> {
          if (!here(g)) return;
          loadingModels = false;
          if (!tid.equals(key)) {
            if (!running(job())) loadSettings();
            return;
          }
          settings = data;
          nativeModel = value(data, "model");
          nativeEffort = value(data, "current");
          JSONObject prefs = data.optJSONObject("preferences");
          if (!data.optBoolean("canPlan", true)) mode = "";
          else if (!modeChosen) mode = value(prefs, "mode");
          if ((draft == null || !draft.override)
              && model.isEmpty()
              && effort.isEmpty()
              && array(data, "models").length() > 0) {
            String m = value(prefs, "model"), e = value(prefs, "effort");
            JSONObject selected = modelEntry(m.isEmpty() ? nativeModel : m);
            if (selected != null) {
              model = m;
              if (hasLevel(selected, e)) effort = e;
            }
          }
          updateModel();
          updateAccess();
          if (wantModels) {
            wantModels = false;
            selector(wantEffort);
          }
        },
        e -> {
          if (here(g)) {
            loadingModels = false;
            if (wantModels) {
              wantModels = false;
              issue(e);
            }
          }
        });
  }

  boolean hasLevel(JSONObject entry, String e) {
    JSONArray levels = array(entry, "levels");
    for (int i = 0; i < levels.length(); i++) if (levels.optString(i).equals(e)) return true;
    return false;
  }

  JSONObject modelEntry(String name) {
    JSONArray all = array(settings, "models");
    for (int i = 0; i < all.length(); i++) {
      JSONObject c = all.optJSONObject(i);
      if (name.equals(c.optString("model"))) return c;
    }
    return null;
  }

  void selector(boolean level) {
    if (running(job())) {
      hint(str(R.string.wait_until_the_task_finishes));
      return;
    }
    if (settings == null) {
      wantModels = true;
      wantEffort = level;
      loadSettings();
      hint(str(R.string.checking_available_models));
      return;
    }
    JSONArray all = array(settings, "models");
    if (all.length() == 0) {
      LinearLayout l = sheet(str(R.string.codex_settings));
      String note = value(settings, "note");
      description(
          l,
          note.isEmpty()
              ? str(R.string.models_are_currently_unavailable)
              : note.replace("/model", str(R.string.model_picker)));
      add(
          l,
          pill(
              str(R.string.check_again),
              MINT,
              GREEN,
              () -> {
                closeSheet();
                settings = null;
                selector(level);
              }),
          MATCH,
          WRAP);
      return;
    }
    String chosen = model.isEmpty() ? nativeModel : model;
    JSONObject selected = modelEntry(chosen);
    if (level && selected != null) {
      levels(selected, false);
      return;
    }
    LinearLayout l = sheet(str(R.string.model));
    description(l, str(R.string.your_selection_applies_to_future));
    choice(
        l,
        str(R.string.use_pc_settings),
        modelName(nativeModel) + "   ·   " + effortName(nativeEffort),
        model.isEmpty() && effort.isEmpty(),
        () -> {
          model = effort = "";
          closeSheet();
          rememberSelection();
        });
    for (int i = 0; i < all.length(); i++) {
      JSONObject m = all.optJSONObject(i);
      String key = value(m, "model"), name = value(m, "label");
      choice(
          l,
          name.isEmpty() ? modelName(key) : name,
          "",
          !model.isEmpty() && chosen.equals(key),
          () -> levels(m, true));
    }
  }

  String levelInfo(String e) {
    switch (e) {
      case "minimal":
      case "none":
        return str(R.string.minimal_reasoning);
      case "low":
        return str(R.string.quick_simple_tasks);
      case "medium":
        return str(R.string.everyday_tasks);
      case "high":
        return str(R.string.more_time_for_analysis);
      case "xhigh":
        return str(R.string.in_depth_analysis_of_complex);
      case "max":
        return str(R.string.especially_challenging_tasks);
      case "ultra":
        return str(R.string.most_thorough_reasoning);
      default:
        return "";
    }
  }

  void levels(JSONObject m, boolean newModel) {
    String key = value(m, "model");
    JSONArray options = array(m, "levels");
    if (options.length() == 0) {
      if (newModel) {
        model = key;
        effort = "";
        rememberSelection();
        closeSheet();
      } else hint(str(R.string.this_model_has_no_effort));
      return;
    }
    String current =
        key.equals(model.isEmpty() ? nativeModel : model)
            ? (effort.isEmpty() ? nativeEffort : effort)
            : value(m, "current");
    LinearLayout l = sheet(str(R.string.reasoning_effort));
    description(l, modelName(key) + str(R.string.effort_description));
    for (int i = 0; i < options.length(); i++) {
      String e = options.optString(i);
      choice(
          l,
          effortName(e),
          levelInfo(e),
          current.equals(e),
          () -> {
            model = key;
            effort = e;
            closeSheet();
            rememberSelection();
          });
    }
  }

  // The bridge cuts long replies into 4,800-character pieces, sometimes mid-row.
  // Reassemble structured replies within the size of one history page, including
  // the boundary with an already loaded continuation. Keep plain logs paged.
  int prependMessages(JSONArray items) {
    int previous = messages.size();
    ArrayList<JSONObject> fresh = new ArrayList<>();
    for (int i = 0; i < items.length(); i++) fresh.add(items.optJSONObject(i));
    if (!messages.isEmpty() && messages.get(0).optBoolean("continuation"))
      fresh.add(messages.remove(0));
    for (int i = 0; i < fresh.size() - 1; i++) {
      JSONObject first = fresh.get(i);
      if (!"bot".equals(value(first, "role")) || !fresh.get(i + 1).optBoolean("continuation"))
        continue;
      StringBuilder text = new StringBuilder(value(first, "text"));
      int end = i + 1;
      while (end < fresh.size()) {
        JSONObject next = fresh.get(end);
        if (!next.optBoolean("continuation")
            || !"bot".equals(value(next, "role"))
            || next.has("images")) break;
        String part = value(next, "text");
        if (text.length() + part.length() > Markdown.PAGE_CHARS) break;
        text.append(part);
        end++;
      }
      if (end > i + 1 && Markdown.hasStructure(text)) {
        JSONArray attachments = new JSONArray();
        boolean structured = false, missing = false;
        for (int k = i; k < end; k++) {
          JSONObject fragment = fresh.get(k);
          structured |= fragment.has("attachments");
          missing |= fragment.optBoolean("missing");
          JSONArray ids = array(fragment, "attachments");
          for (int h = 0; h < ids.length(); h++) attachments.put(ids.optString(h));
        }
        fresh.set(
            i,
            obj(
                "role",
                "bot",
                "text",
                text.toString(),
                "continuation",
                first.optBoolean("continuation"),
                "images",
                first.optJSONArray("images"),
                "turnId",
                value(first, "turnId"),
                "missing",
                missing,
                "attachments",
                structured ? attachments : null));
        fresh.subList(i + 1, end).clear();
      } else i = end - 1;
    }
    messages.addAll(0, fresh);
    return messages.size() - previous;
  }

  void readHistory(String cursor, boolean force) {
    if (tid.isEmpty() || threadState.loading && !force) return;
    final boolean prepend = !cursor.isEmpty();
    int g = generation, request = threadState.begin(app.authGeneration, prepend);
    String key = tid;
    showHistory();
    if (!prepend && messages.isEmpty()) {
      app.disk.execute(
          () -> {
            try {
              JSONObject cachedPage = new JSONObject(app.api.get("lastThread"));
              if (!key.equals(value(cachedPage, "id"))) return;
              app.ui.post(
                  () -> {
                    if (!here(g)
                        || !key.equals(tid)
                        || !messages.isEmpty()
                        || !threadState.cache(request, app.authGeneration)) return;
                    documents = array(cachedPage, "files");
                    prependMessages(array(cachedPage, "messages"));
                    reconcilePending();
                    showHistory();
                    toBottom();
                  });
            } catch (JSONException ignored) {
            }
          });
    }
    app.request(
        () -> app.api.call("thread", obj("chat", key, "force", force, "cursor", cursor)),
        data -> {
          if (!here(g) || !key.equals(tid) || !threadState.success(request, app.authGeneration))
            return;
          int first = history.getFirstVisiblePosition(),
              scroll = history.getChildCount() > 0 ? history.getChildAt(0).getTop() : 0;
          JSONArray items = array(data, "messages");
          older = value(data, "older");
          if (!prepend) {
            documents = array(data, "files");
            messages.clear();
            app.cache(
                "lastThread", obj("id", key, "messages", items, "files", documents).toString());
          }
          int inserted = prependMessages(items);
          reconcilePending();
          showHistory();
          renderControls();
          if (prepend && first >= 0 && first + inserted > 0 && first > 0)
            history.setSelectionFromTop(first + inserted, scroll);
          else if (prepend) history.setSelection(0);
          else toBottom();
        },
        e -> {
          if (!here(g)
              || !key.equals(tid)
              || !threadState.fail(
                  request,
                  app.authGeneration,
                  explain(e),
                  e instanceof Api.Error && ((Api.Error) e).status == 409)) return;
          showHistory();
        });
  }

  void showHistory() {
    if (feed == null) return;
    HistoryState state = threadState;
    boolean failed = !state.error.isEmpty();
    String notice = state.saved ? str(R.string.saved_history) + " · " : "";
    if (state.expired) notice += str(R.string.history_refresh_needed);
    else if (failed) notice += str(R.string.history_unavailable) + " · " + str(R.string.retry);
    else if (state.saved || state.loading && !messages.isEmpty() && !state.earlier)
      notice += str(R.string.refreshing_chat);
    historyNotice.setVisibility(notice.isEmpty() ? View.GONE : View.VISIBLE);
    historyNotice.setText(notice);
    historyNotice.setEnabled(!state.loading);
    if (older.isEmpty()) {
      earlier.setText("");
      earlier.setHeight(0);
      pad(earlier, 0, 0, 0, 0);
    } else {
      earlier.setHeight(dp(52));
      earlier.setText(
          state.expired
              ? R.string.refresh_chat
              : state.earlier && state.loading
                  ? R.string.loading
                  : state.earlier && failed
                      ? R.string.retry_loading
                      : R.string.load_earlier_messages);
    }
    feed.notifyDataSetChanged();
    boolean empty = feed.getCount() == 0 && older.isEmpty();
    chatEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
    history.setVisibility(empty ? View.GONE : View.VISIBLE);
    if (empty && !tid.isEmpty()) {
      ((TextView) chatEmpty.getTag())
          .setText(
              failed
                  ? R.string.history_unavailable
                  : state.loading ? R.string.opening_chat : R.string.start_the_conversation);
      emptyInfo.setText(failed ? state.error : "");
    }
  }

  void toBottom() {
    if (history == null || feed == null) return;
    ListView list = history;
    int last = feed.getCount();
    list.setSelection(last);
    list.post(
        () -> {
          if (history != list || feed == null || feed.getCount() != last) return;
          View child = list.getChildAt(last - list.getFirstVisiblePosition());
          if (child != null && child.getBottom() > list.getHeight() + dp(3))
            list.setSelectionFromTop(last, list.getHeight() - child.getHeight());
        });
  }

  final android.util.LruCache<String, Bitmap> thumbnails =
      new android.util.LruCache<String, Bitmap>(3 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap image) {
          return image.getByteCount();
        }
      };

  static boolean imageName(String name) {
    return name.toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g|gif|webp)");
  }

  // Keep the shared network pool available to the composer and history requests.
  final ArrayDeque<Runnable> previews = new ArrayDeque<>();
  boolean previewBusy;

  void nextPreview() {
    while (!previewBusy && !previews.isEmpty()) previews.removeFirst().run();
  }

  String imageKey(JSONObject request) {
    return value(request, "chat")
        + ":"
        + request.optBoolean("photo")
        + ":"
        + value(request, "file");
  }

  void loadImage(JSONObject request, ImageView image, TextView status, boolean large) {
    int g = generation;
    String key = imageKey(request);
    Bitmap cached = thumbnails.get(key);
    if (cached != null) {
      image.setImageBitmap(cached);
      if (!large) {
        status.setVisibility(View.GONE);
        return;
      }
    }
    if (!large) previewBusy = true;
    Dialog showing = large ? sheet : null;
    Bitmap[] result = new Bitmap[1];
    app.request(
        () -> {
          JSONObject args = new JSONObject(request.toString()).put("large", large);
          String encoded = app.api.call("preview", args).getString("jpeg");
          byte[] data = android.util.Base64.decode(encoded, android.util.Base64.DEFAULT);
          result[0] = BitmapFactory.decodeByteArray(data, 0, data.length);
          if (result[0] == null) throw new IOException();
          return obj();
        },
        ignored -> {
          if (!here(g) || large && showing != sheet) return;
          if (!large) {
            thumbnails.put(key, result[0]);
            previewBusy = false;
            nextPreview();
          }
          image.setImageBitmap(result[0]);
          status.setVisibility(View.GONE);
        },
        error -> {
          if (!here(g) || large && showing != sheet) return;
          status.setText(large ? explain(error) : str(R.string.tap_to_open));
          if (cached == null) image.setVisibility(View.GONE);
          if (!large) {
            previewBusy = false;
            nextPreview();
          }
        });
  }

  void picture(JSONObject data) {
    String name = value(data, "name");
    LinearLayout l = viewer(name.isEmpty() ? str(R.string.image) : name);
    ZoomImage image = add(l, new ZoomImage(this), MATCH, 0, 1);
    image.setContentDescription(name);
    TextView status = middle(description(l, str(R.string.loading_image)));
    LinearLayout tools = add(l, row(), MATCH, 50);
    tools.setBackgroundColor(PANEL);
    action(
        tools,
        "search",
        str(R.string.toggle_zoom),
        MINT,
        () -> image.toggle(image.getWidth() / 2f, image.getHeight() / 2f));
    add(
        tools,
        pill(
            str(R.string.save_original),
            MINT,
            0,
            () -> {
              closeSheet();
              saveTo(name, data);
            }),
        0,
        MATCH,
        1);
    loadImage(data, image, status, true);
  }

  View thumbnail(LinearLayout parent, JSONObject file, boolean photo) {
    String name = value(file, "name");
    JSONObject data =
        obj(
            "chat",
            tid,
            "file",
            value(file, "id"),
            "name",
            name,
            "size",
            file.optLong("size", -1),
            "photo",
            photo);
    LinearLayout tile = inset(add(parent, col(), MATCH, WRAP), 0, 8, 2, 0);
    pad(tile, 10, 5, 3, 5);
    LinearLayout header = add(tile, row(), MATCH, WRAP);
    add(header, symbol("image", BLUE, 20), 26, 28);
    space(header, 8);
    LinearLayout caption = add(header, col(), 0, WRAP, 1);
    limit(label(caption, name, 14, TEXT, true), 2);
    TextView status = label(caption, str(R.string.load_image), 13, BLUE, false);
    action(header, "download", str(R.string.save_original), MINT, () -> saveTo(name, data));
    ImageView image = add(tile, new ImageView(this), MATCH, 158);
    image.setVisibility(View.GONE);
    image.setScaleType(ImageView.ScaleType.FIT_CENTER);
    image.setContentDescription(str(R.string.open_prefix) + name);
    int g = generation;
    Runnable reveal =
        () -> {
          if (!here(g) || !tile.isAttachedToWindow()) return;
          touch(tile, INPUT, 12, () -> picture(data));
          image.setVisibility(View.VISIBLE);
          status.setText(R.string.loading_image);
          previews.add(
              () -> {
                if (here(g) && tile.isAttachedToWindow()) loadImage(data, image, status, false);
              });
          nextPreview();
        };
    touch(
        tile,
        INPUT,
        12,
        () -> {
          // A manual tap often expands the last message below the composer.
          // Scroll only on that tap, never as automatic previews arrive.
          image.addOnLayoutChangeListener(
              new View.OnLayoutChangeListener() {
                public void onLayoutChange(
                    View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                  if (b <= t) return;
                  v.removeOnLayoutChangeListener(this);
                  v.post(
                      () -> {
                        if (!here(g) || !v.isShown()) return;
                        Rect rect = new Rect();
                        v.getDrawingRect(rect);
                        v.requestRectangleOnScreen(rect, true);
                      });
                }
              });
          reveal.run();
        });
    if (thumbnails.get(imageKey(data)) != null || app.prefs.getBoolean("autoImages", false)) {
      image.setVisibility(View.VISIBLE);
      status.setText(R.string.loading_image);
      tile.post(reveal);
    }
    return tile;
  }

  final class MessageView {
    LinearLayout wrapper = col(), bubble, head, links;
    TextView from;
    ReplyView content;
    Ink copy;
    JSONObject previous;

    MessageView() {
      bubble = add(wrapper, col(), MATCH, WRAP);
      head = add(bubble, row(), MATCH, 48);
      from = add(head, text("", 13, MINT, true), 0, WRAP, 1);
      copy =
          add(
              head,
              icon(
                  "copy",
                  str(R.string.copy),
                  FAINT,
                  16,
                  () -> MainActivity.this.copy(value(previous, "text"))),
              48,
              48);
      content =
          add(bubble, new ReplyView(MainActivity.this, app.prefs.getInt("size", 16)), MATCH, WRAP);
      links = add(bubble, col(), MATCH, WRAP);
      wrapper.setTag(this);
    }

    void bind(JSONObject j) {
      if (j == previous) return;
      previous = j;
      String role = value(j, "role");
      boolean me = role.equals("me");
      boolean personal = me;
      boolean continuation = j.optBoolean("continuation");
      pad(
          wrapper,
          personal ? 43 : 17,
          continuation ? 2 : 10,
          personal ? 13 : 15,
          continuation ? 0 : 8);
      pad(bubble, personal ? 14 : 0, personal ? 6 : 0, personal ? 10 : 0, personal ? 13 : 0);
      bubble.setBackground(personal ? bg(0xff1a352f, 18) : null);
      from.setText(
          (me ? str(R.string.you) : "Codex") + (continuation ? str(R.string.continued) : ""));
      from.setTextColor(me ? 0xff9ecab9 : MINT);
      String raw = value(j, "text");
      Map<String, View> fileCards = new LinkedHashMap<>();
      links.removeAllViews();
      JSONArray images = array(j, "images");
      for (int i = 0; i < images.length(); i++) {
        JSONObject file = images.optJSONObject(i);
        thumbnail(links, file, true);
      }
      if (!personal && j.optBoolean("missing"))
        label(links, str(R.string.missing_document), 13, AMBER, false);
      if (!personal && documents.length() > 0) {
        HashSet<String> ids = new HashSet<>();
        JSONArray linked = array(j, "attachments");
        for (int i = 0; i < linked.length(); i++) ids.add(linked.optString(i));
        HashSet<String> seen = new HashSet<>();
        for (int i = 0; i < documents.length(); i++) {
          JSONObject file = documents.optJSONObject(i);
          String name = value(file, "name");
          boolean linkedHere =
              j.has("attachments")
                  ? ids.contains(value(file, "id"))
                  : raw.contains("File · " + name) || raw.contains("Файл · " + name);
          if (!linkedHere || !seen.add(name)) continue;
          int count = 0;
          for (int k = 0; k < documents.length(); k++)
            if (name.equals(value(documents.optJSONObject(k), "name"))) count++;
          boolean multiple = count > 1;
          if (!multiple && imageName(name)) {
            fileCards.put(name, thumbnail(links, file, false));
            if (seen.size() >= 4) break;
            continue;
          }
          LinearLayout l = inset(add(links, row(), MATCH, WRAP), 0, 8, 2, 0);
          fileCards.put(name, l);
          pad(l, 12, 10, 12, 10);
          l.setMinimumHeight(dp(52));
          add(l, symbol("file", BLUE, 20), 26, 28);
          space(l, 8);
          LinearLayout c = add(l, col(), 0, WRAP, 1);
          limit(label(c, name, 14, TEXT, true), 2);
          space(c, 3);
          label(
              c,
              multiple
                  ? str(R.string.choose_a_version)
                  : str(R.string.save_prefix) + bytes(file.optLong("size")),
              12,
              BLUE,
              false);
          add(l, symbol("next", SUB, 16), 21, 24);
          touch(
              l,
              INPUT,
              14,
              () -> {
                if (multiple) showChatFiles();
                else
                  saveTo(
                      name,
                      obj(
                          "chat",
                          tid,
                          "file",
                          value(file, "id"),
                          "name",
                          name,
                          "size",
                          file.optLong("size", -1)));
              });
          if (seen.size() >= 4) break;
        }
      }
      content.bind(raw, personal, fileCards);
    }
  }

  final class MessageAdapter extends BaseAdapter {
    public int getCount() {
      return messages.size() + (provisional.isEmpty() ? 0 : 1);
    }

    public JSONObject getItem(int i) {
      return i < messages.size() ? messages.get(i) : obj("role", "me", "text", provisional);
    }

    public long getItemId(int i) {
      return i;
    }

    public View getView(int i, View old, ViewGroup p) {
      MessageView view = old == null ? new MessageView() : (MessageView) old.getTag();
      view.bind(getItem(i));
      return view.wrapper;
    }
  }

  void getProvisional(JSONObject j) {
    String key = value(j, "id");
    run(
        "job",
        obj("id", key),
        full -> {
          if (!jid.equals(key) || !running(job())) return;
          String text = value(full, "prompt");
          pendingJob = key;
          pendingTurn = value(full, "turnId");
          provisional = shortText(text, 4800);
          reconcilePending();
          showHistory();
          toBottom();
        });
  }

  void reconcilePending() {
    if (provisional.isEmpty() || !pendingJob.equals(jid)) return;
    // Old bridges have no IDs. Match only a trailing user block in that case.
    boolean trailing = true;
    for (int i = messages.size() - 1; i >= 0; i--) {
      JSONObject row = messages.get(i);
      if (!"me".equals(value(row, "role"))) {
        trailing = false;
        continue;
      }
      if (HistoryState.represented(
          pendingJob,
          pendingTurn,
          jid,
          value(row, "turnId"),
          trailing && value(row, "text").trim().equals(provisional.trim()))) {
        provisional = "";
        return;
      }
    }
  }

  JSONObject job() {
    JSONObject j = app.current(tid, jid);
    if (j != null
        && localJob != null
        && !jid.equals(value(j, "id"))
        && running(localJob)
        && !running(j)) return localJob;
    return j != null ? j : localJob;
  }

  boolean lookingAt(JSONObject j) {
    if (page != THREAD) return false;
    return value(j, "id").equals(jid) || !tid.isEmpty() && tid.equals(value(j, "chat"));
  }

  @Override
  void chatJobs(JSONObject old, JSONObject next) {
    if (page != THREAD || draft == null) return;
    JSONObject j = job();
    if (j == null) {
      renderControls();
      return;
    }
    localJob = j;
    jid = value(j, "id");
    if (jid.equals(pendingJob) && !value(j, "turnId").isEmpty()) {
      pendingTurn = value(j, "turnId");
      boolean visible = !provisional.isEmpty();
      reconcilePending();
      if (visible && provisional.isEmpty()) showHistory();
    }
    String chat = value(j, "chat");
    if (tid.isEmpty() && !chat.isEmpty()) {
      tid = chat;
      bindDraft(j);
      currentTitle = value(j, "title");
      title.setText(currentTitle);
      if (provisional.isEmpty() && running(j)) getProvisional(j);
    }
    external = null;
    if (!running(j) && !jid.equals(seenDone)) {
      seenDone = jid;
      if (j.optString("state").equals("done")) provisional = "";
      if (jid.equals(pendingJob)
          && "desktop_idle".equals(value(j, "reason"))
          && sheet == null
          && app.active == this) {
        provisional = "";
        detail(j);
      }
      if (!tid.isEmpty()) readHistory("", true);
      settings = null;
      loadSettings();
    }
    updateModel();
    renderControls();
    showQuestionWhenReady(j);
  }

  void showQuestionWhenReady(JSONObject j) {
    JSONObject q = j == null ? null : j.optJSONObject("question");
    if (q == null) {
      if (questionDialog != null && sheet == questionDialog) closeSheet();
      questionDialog = null;
      lastQuestion = "";
      return;
    }
    if (!value(q, "id").equals(lastQuestion)
        && sheet == null
        && recorder == null
        && app.prefs.getBoolean("pop", true)
        && app.active == this
        && !hasShared()
        && draft.loaded) showQuestion(j);
  }

  private boolean canQueue(JSONObject j) {
    return j != null
        && !tid.isEmpty()
        && "run".equals(value(j, "state"))
        && !j.optBoolean("steer")
        && j.optBoolean("canQueue");
  }

  void renderControls() {
    renderControls(false);
  }

  private void renderControls(boolean textChangedOnly) {
    if (page != THREAD || draft == null || send == null) return;
    JSONObject j = job();
    boolean active = running(j), question = active && j.optJSONObject("question") != null;
    boolean desktop = !active && external != null && external.optBoolean("active");
    boolean steering =
        active && !question && j.optBoolean("steer") && j.optString("state").equals("run");
    boolean voice = recorder != null;
    int limit = steering ? InputLimits.FOLLOW_UP : InputLimits.MESSAGE;
    boolean overflow = !question && InputLimits.tooLong(draft.text, limit);
    boolean blocked = !draft.loaded || draft.transfers > 0 || draft.submitting || voice || overflow;
    boolean can =
        !blocked
            && (!active || steering || question || canQueue(j))
            && (!draft.text.trim().isEmpty() || !draft.files.isEmpty() || question);
    send.setEnabled(can);
    send.setAlpha(can ? 1f : .38f);
    if (overflow) {
      helper.setTag(Boolean.TRUE);
      message(getString(R.string.too_many_characters, InputLimits.length(draft.text), limit), true);
    } else if (Boolean.TRUE.equals(helper.getTag())) {
      helper.setTag(null);
      message("", false);
    }
    if (!overflow) {
      if (!draft.error.isEmpty()) message(draft.error, true);
      else if (draft.recordingUpload) message(str(R.string.transcribing_on_pc), false);
      else if (draft.transfers > 0) message(str(R.string.sending_files) + draft.transfers, false);
    }
    // Keep task views and listeners intact while typing.
    if (textChangedOnly) return;
    updateAccess();
    clip.setEnabled(!active && !draft.submitting && !voice && draft.loaded);
    clip.setAlpha(clip.isEnabled() ? 1f : .4f);
    microphone.setEnabled(!draft.recordingUpload && !draft.submitting && !question && draft.loaded);
    microphone.style(voice ? "stop" : "mic", voice ? RED : SUB);
    microphone.setContentDescription(
        voice ? str(R.string.finish_recording) : str(R.string.record_audio));
    String hint =
        draft.submitting
            ? str(R.string.sending_to_pc)
            : question
                ? str(R.string.open_the_question)
                : steering
                    ? str(R.string.steer_this_task)
                    : desktop || canQueue(j)
                        ? str(R.string.queue_on_pc)
                        : active
                            ? str(R.string.wait_until_the_task_finishes)
                            : app.api.demo != null
                                ? str(R.string.demo_message)
                                : str(R.string.message_codex);
    if (!TextUtils.equals(input.getHint(), hint)) input.setHint(hint);
    input.setEnabled(!draft.submitting && draft.loaded && !voice);
    boolean visible = j != null || desktop;
    tracker.setVisibility(visible && (!compact || question) ? View.VISIBLE : View.GONE);
    if (!visible) return;
    JSONObject task = desktop ? external : j;
    int accent = desktop ? BLUE : colorOf(task);
    boolean files =
        !desktop && !active && documents.length() > 0 && value(j, "state").equals("done");
    String label =
        question
            ? (j.optJSONObject("question").optBoolean("approval")
                ? str(R.string.approval_needed)
                : str(R.string.choose_a_reply))
            : (desktop ? str(R.string.pc_prefix) : "") + value(task, "phase");
    jobText.setText(label);
    jobBox.setContentDescription(
        (question ? str(R.string.reply_to_codex) : str(R.string.progress)) + " · " + label);
    jobTimer.setText(duration(task));
    jobTimer.setTextColor(accent);
    jobAction.setText(question ? "?" : !active && !desktop ? "✓" : "●");
    jobAction.setTextColor(accent);
    if (!desktop && !active && !"done".equals(value(j, "state"))) jobAction.setText("!");
    touch(
        jobBox,
        faint(accent),
        15,
        () -> {
          if (question) showQuestion(task);
          else if (desktop) {
            readHistory("", true);
            checkDesktop();
          } else detail(task);
        });
    stopButton.setVisibility(active || files ? View.VISIBLE : View.GONE);
    stopButton.style(files ? "file" : "stop", files ? BLUE : RED);
    stopButton.setContentDescription(
        files ? str(R.string.chat_files) : str(R.string.stop_running_task));
    stopButton.setTooltipText(stopButton.getContentDescription());
    stopButton.setOnClickListener(
        v -> {
          if (files) showChatFiles();
          else stop(task);
        });
  }

  @Override
  void chatTick() {
    JSONObject j = job();
    if (recorder != null) {
      long seconds = (SystemClock.elapsedRealtime() - recordingStarted) / 1000;
      message(
          str(R.string.recording_prefix) + timeLength(seconds) + str(R.string.recording_suffix),
          false);
      if (seconds >= 300) finishVoice();
    }
    if (running(j)) {
      jobTimer.setText(duration(j));
      showQuestionWhenReady(j);
    } else if (!tid.isEmpty()) {
      boolean busy = external != null && external.optBoolean("active");
      if (busy) jobTimer.setText(duration(external));
      if (SystemClock.elapsedRealtime() - checkedLive > (busy ? 12000 : 37000)) checkDesktop();
    }
  }

  void checkDesktop() {
    if (tid.isEmpty() || remoteChecking || running(job())) return;
    checkedLive = SystemClock.elapsedRealtime();
    remoteChecking = true;
    int g = generation;
    String key = tid;
    app.request(
        () -> app.api.call("live", obj("chat", key)),
        data -> {
          if (!here(g)) return;
          remoteChecking = false;
          if (running(job()) || !tid.equals(key)) return;
          boolean was = external != null && external.optBoolean("active");
          external = data;
          renderControls();
          if (was && !data.optBoolean("active")) {
            readHistory("", true);
            loadSettings();
            refresh(false);
          }
        },
        e -> {
          if (here(g)) remoteChecking = false;
        });
  }

  @Override
  void showQuestion(JSONObject job) {
    JSONObject q = job.optJSONObject("question");
    if (q == null) {
      hint(str(R.string.question_closed));
      return;
    }
    boolean permission = q.optBoolean("approval");
    String header = value(q, "header");
    LinearLayout p =
        sheet(
            permission
                ? str(R.string.allow_this_action)
                : header.isEmpty() ? str(R.string.codex_question) : header);
    questionDialog = sheet;
    lastQuestion = value(q, "id");
    answered = false;
    TextView prompt = description(p, value(q, "prompt"));
    prompt.setTextSize(16);
    prompt.setTextColor(TEXT);
    prompt.setTextIsSelectable(true);
    if (permission) description(p, str(R.string.approval_once));
    JSONArray choices = array(q, "choices"), descs = array(q, "descriptions");
    for (int i = 0; i < choices.length(); i++) {
      int index = i;
      LinearLayout container = inset(add(p, col(), MATCH, WRAP), 3, 3, 3, 4);
      container.setBackground(bg(RAISED, 14));
      choice(
          container,
          choices.optString(i),
          descs.optString(i, ""),
          false,
          () -> answer(job, q, index, ""));
    }
    if (q.optBoolean("custom") && !permission) {
      EditText field = add(p, input(str(R.string.your_own_reply), 16, true), MATCH, WRAP);
      field.setMinHeight(dp(53));
      field.setBackground(bg(WALL, 14));
      pad(field, 13, 11, 13, 11);
      space(p, 10);
      primary(
          p,
          str(R.string.send_reply),
          () -> {
            String s = field.getText().toString();
            if (s.trim().isEmpty()) {
              field.setError(str(R.string.type_a_reply));
              return;
            }
            if (InputLimits.tooLong(s, InputLimits.ANSWER)) {
              field.setError(
                  getString(
                      R.string.too_many_characters, InputLimits.length(s), InputLimits.ANSWER));
              field.requestFocus();
              return;
            }
            answer(job, q, -1, s);
          });
    }
  }

  void answer(JSONObject job, JSONObject q, int index, String text) {
    if (answered) return;
    answered = true;
    Dialog d = sheet;
    JSONObject data =
        obj("id", value(job, "id"), "question", value(q, "id"), "choice", index, "text", text);
    app.command(
        () -> app.api.call("answer", data),
        r -> {
          if (!alive()) return;
          if (sheet == d) closeSheet();
          sync();
        },
        e -> {
          if (!alive()) return;
          if (sheet == d) answered = false;
          issue(e);
          sync();
        });
  }

  void submit() {
    if (draft == null
        || draft.submitting
        || !draft.loaded
        || draft.transfers > 0
        || recorder != null) return;
    final Draft d = draft;
    final String submittedText = d.text;
    final String raw = d.text.trim().isEmpty() ? "" : d.text;
    JSONObject j = job();
    boolean enqueue = canQueue(j);
    if (running(j) && !enqueue) {
      if (j.optJSONObject("question") != null) {
        showQuestion(j);
        return;
      }
      if (!d.files.isEmpty()) {
        hint(str(R.string.attach_files_after_the_current));
        return;
      }
      if (!j.optBoolean("steer")
          || raw.isEmpty()
          || InputLimits.tooLong(raw, InputLimits.FOLLOW_UP)) return;
      d.submitting = true;
      d.error = "";
      renderControls();
      app.command(
          () -> app.api.call("steer", obj("id", j.optString("id"), "text", raw)),
          success -> {
            d.submitting = false;
            if (submittedText.equals(d.text)) d.text = "";
            saveDraft(d);
            if (draft == d && alive()) {
              input.setText(d.text);
              if (hasShared()) confirmShare();
              renderControls();
              hideKeyboard();
              hint(str(R.string.follow_up_sent));
              if (!tid.isEmpty()) readHistory("", true);
            }
          },
          e -> {
            d.submitting = false;
            d.error = explain(e);
            if (draft == d && alive()) renderControls();
          });
      return;
    }
    if ((raw.isEmpty() && d.files.isEmpty()) || InputLimits.tooLong(raw, InputLimits.MESSAGE))
      return;
    JSONArray uploads = new JSONArray();
    for (JSONObject file : d.files) uploads.put(value(file, "id"));
    final String key;
    String m = model, e = effort;
    boolean useOwnerSettings =
        enqueue
            || (external != null && external.optBoolean("active") && !d.override)
            || (settings != null && array(settings, "models").length() == 0);
    if (useOwnerSettings) {
      m = "";
      e = "";
    }
    JSONObject payload =
        obj(
            "chat",
            tid,
            "folder",
            fid,
            "text",
            raw,
            "model",
            m,
            "effort",
            e,
            "mode",
            useOwnerSettings ? "" : mode,
            "uploads",
            uploads);
    boolean fullAccess = tid.isEmpty() && d.fullAccess;
    try {
      if (enqueue) payload.put("after", value(j, "id"));
      if (fullAccess) payload.put("access", "full");
    } catch (JSONException impossible) {
      throw new AssertionError(impossible);
    }
    String signature = digest(payload.toString());
    // Store just enough to acknowledge a lost start response from a later sync.
    // Text, settings and individual attachments can all change independently.
    d.submitted =
        obj(
            "text",
            digest(submittedText),
            "mode",
            d.mode,
            "model",
            d.model,
            "effort",
            d.effort,
            "uploads",
            uploads);
    if (!signature.equals(d.signature) || d.retry.isEmpty()) {
      d.retry = UUID.randomUUID().toString();
      d.signature = signature;
    }
    key = d.retry;
    try {
      payload.put("id", key);
    } catch (Exception x) {
      return;
    }
    d.submitting = true;
    saveDraft(d);
    hideKeyboard();
    d.error = "";
    message(str(R.string.sending_request_to_pc), false);
    renderControls();
    app.prefs.edit().putLong("tracking." + key, System.currentTimeMillis() / 1000).apply();
    app.submitting++;
    app.beginWatch();
    app.command(
        () -> app.api.call(fullAccess ? "start_full" : "start", payload),
        result -> {
          app.submitting = Math.max(0, app.submitting - 1);
          if (!key.equals(d.retry)) return; // A sync already confirmed this request.
          confirmStart(d, key, result);
        },
        ex -> {
          app.submitting = Math.max(0, app.submitting - 1);
          if (!key.equals(d.retry)) return;
          d.submitting = false;
          if (confirmFromSync(d)) return;
          d.error = explain(ex);
          if (!(ex instanceof Api.Error) || ((Api.Error) ex).status >= 500)
            d.error += " " + str(R.string.check_submission_hint);
          saveDraft(d);
          if (ex instanceof Api.Error && ((Api.Error) ex).status < 500)
            app.prefs.edit().remove("tracking." + key).apply();
          if (!alive()) return;
          if (draft == d) {
            message(d.error, true);
            renderControls();
          } else issue(ex);
          sync();
        });
  }

  private static String digest(String text) {
    try {
      return hex(
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError(impossible);
    }
  }

  private boolean confirmFromSync(Draft d) {
    // An authenticated job with the same request ID also acknowledges a slow /start.
    if (!d.loaded || d.submitted == null || d.retry.isEmpty() || app.api.demo != null) return false;
    JSONObject result = app.current("", d.retry);
    if (result == null) return false;
    confirmStart(d, d.retry, result);
    return true;
  }

  private void confirmStart(Draft d, String key, JSONObject result) {
    JSONObject sent = d.submitted;
    if (sent == null || !key.equals(d.retry) || !key.equals(value(result, "id"))) return;
    d.submitting = false;
    String old = d.tag;
    boolean sameText = digest(d.text).equals(value(sent, "text"));
    String raw = sameText ? d.text : "";
    if (sameText) d.text = "";
    if (d.mode.equals(value(sent, "mode"))
        && d.model.equals(value(sent, "model"))
        && d.effort.equals(value(sent, "effort"))) d.override = false;
    Set<String> used = new HashSet<>();
    JSONArray sentFiles = array(sent, "uploads");
    for (int i = 0; i < sentFiles.length(); ++i) used.add(sentFiles.optString(i));
    d.files.removeIf(file -> used.contains(value(file, "id")));
    d.fullAccess = false;
    accepted(d, key, value(result, "chat"));
    if (!alive()) return;
    if (!old.startsWith("draft.")) trackNewChat(result);
    if (draft == d && page == THREAD) {
      jid = key;
      localJob = result;
      seenDone = "";
      external = null;
      lastQuestion = "";
      if (!old.startsWith("draft.")) {
        title.setText(currentTitle = value(result, "title"));
      }
      pendingJob = key;
      pendingTurn = value(result, "turnId");
      provisional =
          sameText ? shortText(raw.trim().isEmpty() ? str(R.string.attachments) : raw, 4800) : "";
      if (!input.getText().toString().equals(d.text)) {
        input.setText(d.text);
        input.setSelection(input.length());
      }
      renderFiles();
      message("", false);
      showHistory();
      toBottom();
      chatJobs(obj(), app.snapshot);
      if (draft == d && drafts.get(d.tag) != d) loadDraft(d.tag);
      else if (hasShared()) confirmShare();
    } else if (running(result)) hint(str(R.string.task_started));
    if (!app.watching) app.beginWatch();
    if (value(result, "chat").isEmpty() || !chats.byId.containsKey(value(result, "chat")))
      timer.postDelayed(() -> refresh(false), 2300);
    timer.postDelayed(
        () -> {
          if (!app.watching) sync();
        },
        1500);
  }

  void renderFiles() {
    attachRail.removeAllViews();
    attachScroll.setVisibility(compact || draft.files.isEmpty() ? View.GONE : View.VISIBLE);
    for (JSONObject f : draft.files) {
      LinearLayout chip = add(attachRail, row(), WRAP, 48);
      chip.setBackground(bg(RAISED, 12));
      pad(chip, 9, 0, 0, 0);
      String name = value(f, "name");
      add(chip, symbol(imageName(name) ? "image" : "file", BLUE, 17), 19, 20);
      space(chip, 5);
      TextView t = add(chip, limit(text(name, 13, TEXT, false), 1), WRAP, WRAP);
      t.setMaxWidth(dp(143));
      t.setEllipsize(TextUtils.TruncateAt.MIDDLE);
      add(
          chip,
          icon(
              "x",
              str(R.string.remove_prefix) + name,
              SUB,
              16,
              () -> {
                if (draft.submitting) return;
                draft.files.remove(f);
                draft.error = "";
                saveDraft(draft);
                renderFiles();
                renderControls();
                message("", false);
                app.request(
                    () -> app.api.call("discard", obj("id", f.optString("id"))), j -> {}, e -> {});
              }),
          48,
          48);
      space(attachRail, 6);
    }
  }

  void pickFiles() {
    if (draft == null || draft.submitting || running(job())) return;
    LinearLayout l = sheet(str(R.string.add_to_message));
    option(l, "image", MINT, str(R.string.photos_and_images), "", () -> chooseFile("image/*"));
    option(l, "file", BLUE, str(R.string.documents_and_other_files), "", () -> chooseFile("*/*"));
    description(l, str(R.string.choose_up_to_files_mb));
  }

  void chooseFile(String type) {
    closeSheet();
    picking = draft;
    Intent picker =
        new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .setType(type)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    try {
      startActivityForResult(picker, PICK);
    } catch (Exception e) {
      hint(str(R.string.system_file_picker_unavailable));
      picking = null;
    }
  }

  void attach(ArrayList<Uri> uris, Draft d) {
    if (uris.size() + d.files.size() + d.transfers > InputLimits.FILES) {
      hint(str(R.string.up_to_files_per_message));
      return;
    }
    d.error = "";
    d.transfers += uris.size();
    renderControls();
    // Keep only one attachment stream open at a time on low-memory devices.
    uploadNext(new ArrayDeque<>(uris), d);
  }

  void uploadNext(ArrayDeque<Uri> queue, Draft d) {
    Uri uri = queue.pollFirst();
    if (uri == null) return;
    app.request(
        () -> {
          String name = str(R.string.default_file_name);
          long size = -1;
          try (Cursor c =
              getContentResolver()
                  .query(
                      uri,
                      new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE},
                      null,
                      null,
                      null)) {
            if (c != null && c.moveToFirst()) {
              int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME),
                  s = c.getColumnIndex(OpenableColumns.SIZE);
              if (n >= 0 && !c.isNull(n)) name = c.getString(n);
              if (s >= 0 && !c.isNull(s)) size = c.getLong(s);
            }
          }
          if (size > 25L * 1024 * 1024) throw new Api.Error(413, str(R.string.file_exceeds_mb));
          try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new FileNotFoundException();
            JSONObject result =
                app.api.upload(
                    in,
                    shortText(name, 180),
                    size,
                    false,
                    transferProgress(d, str(R.string.to_pc)));
            result.put("name", shortText(name, 180));
            return result;
          }
        },
        f -> {
          d.transfers--;
          d.files.add(f);
          saveDraft(d);
          if (draft == d && alive()) {
            renderFiles();
            message("", false);
            renderControls();
            attachScroll.post(() -> attachScroll.fullScroll(View.FOCUS_RIGHT));
          }
          uploadNext(queue, d);
        },
        e -> {
          d.transfers--;
          d.error = explain(e);
          if (draft == d && alive()) renderControls();
          else issue(e);
          uploadNext(queue, d);
        });
  }

  void showChatFiles() {
    if (tid.isEmpty()) {
      hint(str(R.string.completed_files_appear_here));
      return;
    }
    String chat = tid;
    LinearLayout p = sheet(str(R.string.chat_files));
    Dialog d = sheet;
    TextView waiting = description(p, str(R.string.checking_files_on_pc));
    app.request(
        () -> app.api.call("files", obj("chat", chat)),
        data -> {
          if (sheet != d || !alive()) return;
          documents = array(data, "files");
          p.removeAllViews();
          if (data.optInt("unavailable") > 0) description(p, str(R.string.file_missing));
          if (documents.length() == 0 && data.optInt("unavailable") == 0) {
            empty(p, "file", str(R.string.no_files_yet), str(R.string.ask_codex_to_send_a));
          } else if (documents.length() > 0) {
            description(p, str(R.string.tap_a_file_to_choose));
            for (int i = 0; i < documents.length(); i++) {
              JSONObject file = documents.optJSONObject(i);
              String name = value(file, "name");
              option(
                  p,
                  "file",
                  BLUE,
                  name,
                  bytes(file.optLong("size")) + "  ·  " + age(file.optLong("updated")),
                  () -> {
                    closeSheet();
                    saveTo(
                        name,
                        obj(
                            "chat",
                            chat,
                            "file",
                            value(file, "id"),
                            "name",
                            name,
                            "size",
                            file.optLong("size", -1)));
                  });
            }
          }
        },
        e -> {
          if (sheet == d) waiting.setText(explain(e));
        });
  }

  void saveTo(String name, JSONObject data) {
    if (pendingSave != null) pendingSave.cancel();
    pendingSave = new FileExport(this, name, data);
    pendingSave.start();
  }

  @Override
  protected void onDestroy() {
    if (pendingSave != null) pendingSave.cancel();
    super.onDestroy();
  }

  @Override
  protected void onActivityResult(int requestCode, int resultCode, Intent data) {
    super.onActivityResult(requestCode, resultCode, data);
    if (requestCode == FileExport.SAVE) {
      if (pendingSave != null) pendingSave.result(resultCode, data);
      else if (resultCode == RESULT_OK) hint(str(R.string.export_interrupted));
      return;
    }
    if (resultCode != RESULT_OK || data == null || !authorized) {
      if (requestCode == PICK) picking = null;
      return;
    }
    if (requestCode == PICK && picking != null) {
      ArrayList<Uri> uris = new ArrayList<>();
      addUri(uris, data.getData());
      ClipData clipData = data.getClipData();
      if (clipData != null) {
        if (clipData.getItemCount() > InputLimits.FILES) {
          picking = null;
          hint(str(R.string.select_up_to_files_at));
          return;
        }
        for (int i = 0; i < clipData.getItemCount(); i++)
          addUri(uris, clipData.getItemAt(i).getUri());
      }
      Draft d = picking;
      picking = null;
      if (d == draft && !uris.isEmpty()) attach(uris, d);
      else hint(str(R.string.select_your_files_again));
    }
  }

  void voice() {
    if (recorder != null) {
      finishVoice();
      return;
    }
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
        != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, AUDIO);
      return;
    }
    if (draft == null || draft.submitting || draft.recordingUpload) return;
    try {
      sound = File.createTempFile("voice-", ".m4a", getCacheDir());
      recorder = new MediaRecorder();
      recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
      recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
      recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
      recorder.setAudioChannels(1);
      recorder.setAudioEncodingBitRate(64000);
      recorder.setAudioSamplingRate(44100);
      recorder.setOutputFile(sound.getAbsolutePath());
      recorder.setMaxDuration(302000);
      recorder.prepare();
      recorder.start();
      recordingStarted = SystemClock.elapsedRealtime();
      draft.error = "";
      message(str(R.string.recording_initial), false);
      renderControls();
    } catch (Exception e) {
      cancelRecording(true);
      hint(str(R.string.cannot_start_the_microphone));
    }
  }

  @Override
  public void onRequestPermissionsResult(int code, String[] p, int[] result) {
    super.onRequestPermissionsResult(code, p, result);
    if (code == AUDIO && page == THREAD) {
      if (result.length > 0 && result[0] == PackageManager.PERMISSION_GRANTED) voice();
      else hint(str(R.string.allow_microphone_access_to_dictate));
    }
  }

  void cancelRecording(boolean redraw) {
    if (recorder == null) return;
    try {
      recorder.stop();
    } catch (Exception ignored) {
    }
    recorder.release();
    recorder = null;
    if (sound != null) sound.delete();
    sound = null;
    if (redraw && draft != null) {
      message("", false);
      renderControls();
    }
  }

  void finishVoice() {
    File path = sound;
    Draft d = draft;
    try {
      recorder.stop();
    } catch (Exception e) {
      cancelRecording(true);
      hint(str(R.string.recording_too_short));
      return;
    }
    recorder.release();
    recorder = null;
    sound = null;
    d.recordingUpload = true;
    d.transfers++;
    renderControls();
    app.request(
        () -> {
          try (InputStream stream = new FileInputStream(path)) {
            return app.api.upload(
                stream,
                "voice.m4a",
                path.length(),
                true,
                transferProgress(d, str(R.string.sending_voice_note)));
          } finally {
            path.delete();
          }
        },
        r -> {
          d.transfers--;
          d.recordingUpload = false;
          String words = value(r, "text");
          if (draft == d && alive()) {
            appendText(words);
            message("", false);
            renderControls();
            keyboard(input);
          } else d.text += (d.text.isEmpty() ? "" : "\n") + words;
          saveDraft(d);
        },
        e -> {
          d.transfers--;
          d.recordingUpload = false;
          d.error = explain(e);
          if (draft == d && alive()) renderControls();
          else issue(e);
        });
  }

  String percent(String name, long size, long total) {
    return name
        + "  ·  "
        + (total > 0 ? (100 * size / total) + "%  ·  " + bytes(total) : bytes(size));
  }

  Wire.Progress transferProgress(Draft owner, String label) {
    return new Wire.Progress() {
      long last;

      public void reconnecting() {
        app.ui.post(
            () -> {
              if (draft == owner && alive() && owner.transfers > 0)
                message(str(R.string.transfer_reconnecting), false);
            });
      }

      public void update(long n, long total) {
        if (SystemClock.elapsedRealtime() - last < 360 && n < total) return;
        last = SystemClock.elapsedRealtime();
        app.ui.post(
            () -> {
              if (draft == owner && alive() && owner.transfers > 0)
                message(
                    owner.recordingUpload && n == total
                        ? str(R.string.transcribing_on_pc)
                        : percent(label, n, total),
                    false);
            });
      }
    };
  }
}
