package io.ccgui.mobile.preview;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.PersistableBundle;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.view.OneShotPreDrawListener;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class ChatPanel {
    private static final int SAVED_CONVERSATIONS = 8;
    private static final int PROCESS_PREVIEW_PER_ITEM = 4 * 1024;
    private static final int PROCESS_PREVIEW_CHARS = 16 * 1024;
    private final MainActivity activity;
    private final View panel;
    private final View chat;
    private final View landing;
    private final WorkspaceDrawer drawer;
    private final SessionTabs tabs;
    private final TextView title;
    private final TextView subtitle;
    private final View sessionHeader;
    private final TextView notice;
    private final View runStatus;
    private final View runProgress;
    private final TextView runStatusText;
    private final View historyLoading;
    private final ImageButton send;
    private final HistoryRecyclerView messages;
    private final LinearLayoutManager messageLayout;
    private final EditText prompt;
    private final ComposerBar composer;
    private final ArrayList<Conversation> open = new ArrayList<>();
    private final HistoryEdge historyEdge = new HistoryEdge();
    private final MessageAdapter messageRows = new MessageAdapter();
    private final Runnable frame = this::drawFrame;
    private boolean online;
    private boolean initialized;
    private boolean queued;
    private boolean follow;
    private int sendIcon;
    private Conversation.Phase renderedPhase = Conversation.Phase.IDLE;
    private long viewSequence;
    private int tailRequest;
    private Conversation current;

    ChatPanel(MainActivity activity) {
        this.activity = activity;
        panel = activity.findViewById(R.id.conversations);
        chat = activity.findViewById(R.id.chat_panel);
        landing = activity.findViewById(R.id.conversation_landing);
        title = activity.findViewById(R.id.view_title);
        subtitle = activity.findViewById(R.id.view_subtitle);
        sessionHeader = activity.findViewById(R.id.session_header);
        notice = activity.findViewById(R.id.view_notice);
        runStatus = activity.findViewById(R.id.run_status);
        runProgress = activity.findViewById(R.id.run_progress);
        runStatusText = activity.findViewById(R.id.run_status_text);
        historyLoading = activity.findViewById(R.id.history_loading);
        send = activity.findViewById(R.id.send_prompt);
        messages = activity.findViewById(R.id.message_list);
        messageLayout = new LinearLayoutManager(activity);
        messageLayout.setStackFromEnd(true);
        messages.setLayoutManager(messageLayout);
        messages.setItemAnimator(null);
        prompt = activity.findViewById(R.id.prompt);
        composer = new ComposerBar(activity, () -> activity.rememberConversation(workspaceName(current), current));
        drawer = new WorkspaceDrawer(activity, panel, new WorkspaceDrawer.Actions() {
            @Override public boolean selected(String engine, String session) { return lookup(engine, session) == current && current != null; }
            @Override public boolean running(String engine, String session) {
                Conversation item = lookup(engine, session);
                return item != null && item.active != null;
            }
            @Override public void open(Conversation conversation, String workspaceName) {
                openSession(conversation, workspaceName);
            }
            @Override public void create(String path, String workspaceName) { chooseEngine(path, workspaceName); }
        });
        tabs = new SessionTabs(activity, panel, this::show);
        prompt.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        messages.setAdapter(messageRows);
        messages.addOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override public void onScrollStateChanged(RecyclerView view, int state) {
                if (historyEdge.scrollState(state != RecyclerView.SCROLL_STATE_IDLE, atHistoryStart())) pageAtTop();
            }

            @Override public void onScrolled(RecyclerView view, int horizontal, int vertical) {
                if (historyEdge.approach(nearHistoryStart(), vertical < 0)) pageAtTop();
            }
        });
        messages.observeTouch(event -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                tailRequest++;
                historyEdge.begin(event.getY(), atHistoryStart());
            } else if (action == MotionEvent.ACTION_MOVE && historyEdge.pull(event.getY(), atHistoryStart(), dp(28))) pageAtTop();
            else if (action == MotionEvent.ACTION_UP) historyEdge.release();
            else if (action == MotionEvent.ACTION_CANCEL) historyEdge.reset();
        });
        activity.findViewById(R.id.open_sidebar).setOnClickListener(view -> drawer.open());
        activity.findViewById(R.id.browse_workspaces).setOnClickListener(view -> drawer.open());
        Drawable indicator = activity.getDrawable(R.drawable.ic_nav_chevron);
        if (indicator != null) {
            indicator.setBounds(0, 0, dp(12), dp(12));
            subtitle.setCompoundDrawablesRelative(null, null, indicator, null);
            subtitle.setCompoundDrawablePadding(dp(4));
        }
        sessionHeader.setOnClickListener(view -> showSessionInfo());
        sessionHeader.setClickable(false);
        sessionHeader.setFocusable(false);
        send.setOnClickListener(view -> {
            if (current == null) return;
            if (current.active != null) stop(current, current.active);
            else sendPrompt();
        });
    }

    void showLanding() {
        panel.setVisibility(View.VISIBLE);
        drawer.open();
    }

    void online(boolean ready) {
        boolean reconnected = ready && !online;
        if (!ready && online) {
            activity.historyCache().composer().cancelRequests();
            for (Conversation item : open) {
                item.invalidatePages();
                if (item.active != null) item.active.verifying = true;
            }
        }
        online = ready;
        if (reconnected) for (Conversation item : open) item.offlineCacheMiss = null;
        drawer.online(ready);
        if (ready && !initialized) {
            initialized = true;
            if (panel.getVisibility() != View.VISIBLE) showLanding();
            if (current != null) readRecentHistory(current);
        }
        tabs.render(open, current, online);
        updateControls();
        if (reconnected) {
            drawer.loadDirectory();
            if (current != null) refreshSessionInfo(current, null);
        }
    }

    void workspaceScope(String scope) { drawer.scope(scope); }

    void reset() {
        online = false;
        initialized = false;
        queued = false;
        current = null;
        composer.render(null, false);
        viewSequence = 0;
        messages.removeCallbacks(frame);
        historyEdge.reset();
        for (Conversation target : open) target.invalidatePages();
        open.clear();
        drawer.reset();
        tabs.render(open, null, false);
        prompt.setText("");
        title.setText(R.string.conversations_title);
        subtitle.setVisibility(View.GONE);
        sessionHeader.setContentDescription(null);
        sessionHeader.setClickable(false);
        sessionHeader.setFocusable(false);
        chat.setVisibility(View.GONE);
        landing.setVisibility(View.VISIBLE);
        updateRunStatus();
        notice(0);
        messageRows.refresh();
        panel.setVisibility(View.GONE);
    }

    void discardCachedPreview() {
        drawer.discardCached();
        boolean redraw = false;
        for (Conversation target : open) if (target.discardCachedPreview() && target == current) redraw = true;
        if (redraw) {
            messageRows.refresh();
            notice(0);
            updateControls();
        }
    }

    boolean back() { return drawer.back(); }

    private void openSession(Conversation conversation, String workspace) {
        Conversation existing = lookup(conversation.engine, conversation.sessionId);
        Conversation target = existing == null ? conversation : existing;
        target.workspaceLabel = workspace;
        show(target);
    }

    private void retainCurrentView() {
        if (current == null) return;
        current.draft = prompt.getText().toString();
        saveViewport(current);
    }

    private void pauseTimeline() {
        messages.removeCallbacks(frame);
        queued = false;
        historyEdge.reset();
    }

    private void chooseEngine(String workspace, String workspaceName) {
        if (!online || !drawer.isOpen()) return;
        int ticket = drawer.navigation();
        drawer.choosingEngine(true);
        activity.invoke("list_engines", RemoteClient.object(), (data, error, uncertain) -> {
            if (ticket != drawer.navigation() || !drawer.isOpen()) return;
            drawer.choosingEngine(false);
            if (!online) return;
            if (!(data instanceof JSONArray)) {
                drawer.setStatus(R.string.error_list);
                return;
            }
            JSONArray available = (JSONArray) data;
            ArrayList<String> engines = new ArrayList<>();
            ArrayList<String> names = new ArrayList<>();
            for (int index = 0; index < available.length(); index++) {
                JSONObject row = available.optJSONObject(index);
                if (row == null || !row.optBoolean("available") || !row.optBoolean("enabled", true)) continue;
                String id = Conversation.text(row, "id");
                if (id == null) continue;
                engines.add(id);
                names.add(engineName(id));
            }
            if (engines.isEmpty()) {
                drawer.setStatus(R.string.no_engine);
                return;
            }
            new AlertDialog.Builder(activity).setTitle(R.string.choose_engine)
                    .setItems(names.toArray(new String[0]), (dialog, index) -> {
                        if (ticket != drawer.navigation() || !drawer.isOpen() || !online) return;
                        String engine = engines.get(index);
                        Conversation target = new Conversation(engine, workspace, null, engineName(engine), null, null, null, null);
                        target.workspaceLabel = workspaceName;
                        show(target);
                    }).show();
        });
    }

    private void show(Conversation target) {
        if (target == current) {
            drawer.close();
            return;
        }
        retainCurrentView();
        rememberOpen(target, false);
        pauseTimeline();
        drawer.close();
        current = target;
        target.lastViewed = ++viewSequence;
        if (target.workspaceLabel == null) target.workspaceLabel = drawer.name(target.workspace);
        activity.restoreComposer(target);
        activity.rememberConversation(workspaceName(target), target);
        landing.setVisibility(View.GONE);
        chat.setVisibility(View.VISIBLE);
        title.setText(conversationName(target));
        subtitle.setText(activity.getString(R.string.conversation_subtitle,
                workspaceName(target), engineName(target.engine)));
        subtitle.setVisibility(View.VISIBLE);
        sessionHeader.setContentDescription(activity.getString(R.string.session_info_open, conversationName(target)));
        sessionHeader.setClickable(true);
        sessionHeader.setFocusable(true);
        prompt.setText(target.draft);
        prompt.setSelection(prompt.length());
        messageRows.refresh();
        if (target.unbound) notice(R.string.send_unknown);
        else if (target.active == null && target.sessionId == null) notice(R.string.new_conversation_help);
        else notice(0);
        updateControls();
        tabs.render(open, current, online);
        restoreViewport(target);
        readRecentHistory(target);
        if (target.mobilePermissionMode == null) refreshSessionInfo(target, null);
    }

    private boolean rememberOpen(Conversation target, boolean background) {
        if (open.contains(target)) return true;
        if (open.size() >= SAVED_CONVERSATIONS) {
            Conversation oldest = null;
            for (Conversation candidate : open) {
                if (candidate == current || candidate.active != null || candidate.historyLoading() || !candidate.draft.isEmpty()
                        || candidate.sessionId == null && candidate.size() != 0) continue;
                if (oldest == null || candidate.lastViewed < oldest.lastViewed) oldest = candidate;
            }
            if (oldest != null) open.remove(oldest);
            else if (background) return false;
        }
        open.add(target);
        return true;
    }

    private boolean nearHistoryStart() {
        int first = messageLayout.findFirstVisibleItemPosition();
        return first > 0 && first <= 6 || first == 0 && firstVisibleTop() >= -messages.getHeight();
    }

    private boolean atHistoryStart() {
        return messageLayout.findFirstVisibleItemPosition() <= 0 && firstVisibleTop() >= 0;
    }

    private void pageAtTop() {
        if (current == null) return;
        Conversation.HistoryRequest request = current.historyRequestAtTop();
        if (request != null) loadPage(current, request.before, request.force);
    }

    private void readRecentHistory(Conversation target) {
        if (target.shouldReadLatest()) {
            loadPage(target, null, target.needsSync);
            return;
        }
        if (!target.hasHistoryGap()) return;
        Conversation.HistoryRead reading = target.beginHistoryRead(null);
        Long before = reading.next(target, 0);
        if (before != null) loadPage(target, before, false, reading, activity.historyCache().revision());
    }

    private void saveViewport(Conversation target) {
        target.followLatest = nearEnd();
        target.scrollAnchor = firstVisibleLine();
        target.scrollOffset = firstVisibleTop();
    }

    private void showSessionInfo() {
        Conversation target = current;
        if (target == null) return;
        LinearLayout details = new LinearLayout(activity);
        details.setOrientation(LinearLayout.VERTICAL);
        details.setPadding(dp(24), dp(12), dp(24), dp(12));
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(details);
        renderSessionInfo(details, target);
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(R.string.session_info)
                .setView(scroll).setPositiveButton(android.R.string.ok, null).show();
        refreshSessionInfo(target, () -> {
            if (dialog.isShowing()) renderSessionInfo(details, target);
        });
    }

    private void refreshSessionInfo(Conversation target, Runnable updated) {
        if (!online) return;
        String session = target.sessionId;
        String key = ComposerCache.key(target, activity.hostVersion(), "info");
        activity.historyCache().composer().load(key, ComposerCache.INFO_AGE,
                reply -> activity.invoke("get_mobile_session_info", RemoteClient.object("engine", target.engine, "sessionId", session),
                        (data, error, uncertain) -> {
                            if (!uncertain && "unknown command: get_mobile_session_info".equals(error)) {
                                reply.complete(new JSONObject(), null, false);
                            } else reply.complete(data, error, uncertain);
                        }),
                (data, error, uncertain) -> {
                    if (!(data instanceof JSONObject) || !TextUtils.equals(session, target.sessionId)) return;
                    target.updateInfo((JSONObject) data);
                    if (target == current) updateControls();
                    if (updated != null) updated.run();
                });
    }

    private void renderSessionInfo(LinearLayout details, Conversation target) {
        details.removeAllViews();
        addInfoRow(details, R.string.session_info_cli, engineName(target.engine));
        addInfoRow(details, R.string.session_info_model, target.displayModel());
        addInfoRow(details, R.string.session_info_effort, target.displayEffort());
        addInfoRow(details, R.string.session_info_permission, permissionLabel(activity,
                Conversation.first(target.sendOptions().permission, target.mobilePermissionMode)));
    }

    private void addInfoRow(LinearLayout details, int name, String value) {
        TextView field = label(12, R.color.text_secondary);
        field.setText(name);
        details.addView(field);
        TextView content = label(14, R.color.text_primary);
        content.setText(Conversation.first(value, activity.getString(R.string.session_info_unknown)));
        content.setTextIsSelectable(value != null);
        LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        position.bottomMargin = dp(10);
        details.addView(content, position);
    }

    static String permissionLabel(MainActivity activity, String mode) {
        if (mode == null) return null;
        switch (mode) {
            case "auto": return activity.getString(R.string.session_permission_auto);
            case "manual": return activity.getString(R.string.session_permission_manual);
            case "plan": return activity.getString(R.string.session_permission_plan);
            case "bypass": return activity.getString(R.string.session_permission_bypass);
            default: return mode;
        }
    }

    private void restoreViewport(Conversation target) {
        int position = target.followLatest ? -1 : messageRows.timeline.indexOf(target.scrollAnchor);
        if (position >= 0) messageLayout.scrollToPositionWithOffset(position, target.scrollOffset);
        else scrollToEnd(target);
    }

    private Conversation.Line firstVisibleLine() {
        View visible = firstVisibleView();
        if (visible == null) return null;
        RecyclerView.ViewHolder holder = messages.getChildViewHolder(visible);
        if (!(holder instanceof MessageHolder)) return null;
        ConversationTimeline.Row bound = ((MessageHolder) holder).row;
        return bound == null ? null : bound.line;
    }

    private int firstVisibleTop() {
        View row = firstVisibleView();
        return row == null ? 0 : messageLayout.getDecoratedTop(row) - messages.getPaddingTop();
    }

    private View firstVisibleView() { return messageLayout.findViewByPosition(messageLayout.findFirstVisibleItemPosition()); }

    private void loadPage(Conversation target, Long before, boolean force) {
        loadPage(target, before, force, target.beginHistoryRead(before), activity.historyCache().revision());
    }

    private void loadPage(Conversation target, Long before, boolean force, Conversation.HistoryRead reading, int cacheRevision) {
        boolean useCache = before != null || !target.loaded && !target.triedCachedLatest;
        if (target.pageLoading(before) || target.sessionId == null || (before == null && target.active != null)
                || (!online && !useCache) || (!online && before != null && before.equals(target.offlineCacheMiss))) return;
        int ticket = target.beginPage(before);
        if (target == current) {
            if (!target.loaded && !useCache) notice(R.string.loading);
            updateControls();
        }
        if (!useCache) {
            requestHistory(target, before, force, reading, ticket, cacheRevision);
            return;
        }
        activity.historyCache().read(target, before, cacheRevision, page -> {
            if (!target.isCurrentPage(before, ticket)) return;
            if (before == null) {
                target.triedCachedLatest = true;
                if (page != null) installHistory(target, page, null, true);
                if (online && target.active == null) {
                    if (!target.loaded && target == current) notice(R.string.loading);
                    requestHistory(target, null, force, target.beginHistoryRead(null), ticket, cacheRevision);
                    return;
                }
            } else if (page != null) {
                completeHistory(target, before, reading, installHistory(target, page, before, false), cacheRevision);
                return;
            } else if (online) {
                requestHistory(target, before, force, reading, ticket, cacheRevision);
                return;
            } else target.offlineCacheMiss = before;
            completeHistory(target, before, reading, 0, cacheRevision);
        });
    }

    private void requestHistory(Conversation target, Long before, boolean force, Conversation.HistoryRead reading,
                                int ticket, int cacheRevision) {
        String command = target.remotePath == null ? "load_session_page" : "load_remote_session_page";
        activity.invoke(command, target.pageArgs(before, force), (data, error, uncertain) -> {
            if (!target.isCurrentPage(before, ticket)) return;
            JSONObject page = data instanceof JSONObject ? (JSONObject) data : null;
            boolean unchanged = page != null && page.optBoolean("historyUnchanged");
            if (page == null || page.optJSONArray("messages") == null
                    || (unchanged && (before != null || !target.confirmLatestHistory(page)))) {
                target.endPage(before);
                if (uncertain && online && target.historyPageLimit > 1) {
                    target.historyPageLimit = 1;
                    loadPage(target, before, force, reading, cacheRevision);
                    return;
                }
                if (before == null) target.needsSync = true;
                if (target == current) {
                    failure(error, R.string.error_history);
                    updateControls();
                }
                return;
            }
            int added = unchanged ? 0 : installHistory(target, page, before, false);
            if (!unchanged && (before != null || target.active == null)) {
                activity.historyCache().write(target, before, page, cacheRevision);
            }
            if (before == null) target.needsSync = target.active != null || target.hasUnreconciledHistory();
            completeHistory(target, before, reading, added, cacheRevision);
        });
    }

    private int installHistory(Conversation target, JSONObject page, Long before, boolean cachedLatest) {
        boolean visible = target == current;
        Conversation.Line anchor = visible ? firstVisibleLine() : null;
        int top = visible ? firstVisibleTop() : 0;
        boolean wasFollowing = visible && nearEnd();
        int added = 0;
        if (cachedLatest) {
            if (!target.installCachedLatest(page)) return 0;
        } else added = target.installPage(page, before);
        if (visible) {
            messageRows.refresh();
            int position = messageRows.timeline.indexOf(anchor);
            if (before == null && wasFollowing) scrollToEnd(target);
            else if (position >= 0) messageLayout.scrollToPositionWithOffset(position, top);
            if (cachedLatest) notice(0);
        }
        return added;
    }

    private void completeHistory(Conversation target, Long before, Conversation.HistoryRead reading, int added, int cacheRevision) {
        target.endPage(before);
        if (target != current && !target.hasHistoryGap()) return;
        Long continuation = reading.next(target, added);
        if (continuation != null && (online || !continuation.equals(target.offlineCacheMiss))) {
            loadPage(target, continuation, false, reading, cacheRevision);
            return;
        }
        if (target != current) return;
        if (before != null && online && target.cachedPreview && target.shouldReadLatest()) {
            loadPage(target, null, true);
            return;
        }
        if (target.active == null && !target.unbound) {
            notice(target.loaded && target.size() == 0 ? R.string.empty_history : 0);
        }
        updateControls();
    }

    private void sendPrompt() {
        if (!online || current == null || !current.canSend()) return;
        Conversation target = current;
        String text = prompt.getText().toString();
        if (text.trim().isEmpty()) {
            prompt.requestFocus();
            return;
        }
        if (text.length() > 65_536) {
            notice(R.string.prompt_too_long);
            return;
        }
        String id = UUID.randomUUID().toString();
        Conversation.Run run = target.begin(id, text);
        prompt.setText("");
        target.draft = "";
        activity.hideKeyboard();
        messageRows.refresh();
        scrollToEnd(target);
        notice(0);
        updateControls();
        title.setText(conversationName(target));
        refreshTabStates();
        activity.invoke("send_message", target.sendArgs(id, text), (data, error, uncertain) -> {
            run.awaitingAck = false;
            if (data instanceof JSONObject) {
                JSONObject result = (JSONObject) data;
                bind(target, Conversation.text(result, "sessionId"));
                if (target.active == run) {
                    run.id = Conversation.first(Conversation.text(result, "runId"), run.id);
                    ArrayList<JSONObject> early = new ArrayList<>(run.early);
                    run.early.clear();
                    for (JSONObject event : early) {
                        if (run.id.equals(Conversation.text(event, "runId")) && target.active == run) apply(target, event);
                    }
                    if (target.active == run && run.stopRequested) stop(target, run);
                }
            } else if (target.active == run) {
                if (uncertain) {
                    target.needsSync = true;
                    if (target == current && !run.seen) notice(R.string.send_unknown);
                    if (online) resync();
                } else if (!run.seen) {
                    target.abandon(run);
                    if (target == current) {
                        if (prompt.length() == 0) prompt.setText(text);
                        messageRows.refresh();
                        if ("MOBILE_COMPOSER_PERMISSION_UNAVAILABLE".equals(error)) notice(R.string.composer_permission_unavailable);
                        else failure(error, R.string.error_send);
                    } else if (target.draft.isEmpty()) {
                        target.draft = text;
                    }
                }
            }
            if (target == current) updateControls();
            refreshTabStates();
        });
    }

    private void stop(Conversation target, Conversation.Run run) {
        if (!online || !run.owned || target.active != run || run.stopping) return;
        if (run.awaitingAck && !run.seen) {
            run.stopRequested = true;
            if (target == current) updateControls();
            return;
        }
        run.stopRequested = false;
        run.stopping = true;
        if (target == current) updateControls();
        activity.invoke("interrupt_session", RemoteClient.object("sessionId", run.id), (data, error, uncertain) -> {
            if (target.active != run || Boolean.TRUE.equals(data)) return;
            run.stopping = false;
            if (run.awaitingAck) run.stopRequested = true;
            else if (target == current) failure(error, R.string.error_stop);
            if (target == current) updateControls();
        });
    }

    void events(JSONArray events) {
        for (int index = 0; index < events.length(); index++) {
            JSONObject event = events.optJSONObject(index);
            if (event == null) continue;
            String runId = Conversation.text(event, "runId");
            String engine = Conversation.text(event, "engine");
            if (runId == null || engine == null) continue;
            Conversation target = null;
            for (Conversation candidate : open) {
                if (candidate.active != null && runId.equals(candidate.active.id) && engine.equals(candidate.engine)) {
                    target = candidate;
                    break;
                }
            }
            if (target == null) {
                String kind = event.optString("kind");
                String session = Conversation.first(Conversation.text(event, "sessionId"),
                        "session".equals(kind) ? Conversation.text(event, "data") : null);
                if (session != null) {
                    target = lookup(engine, session);
                    if (target == null && "done".equals(kind)) drawer.invalidate();
                    if (target == null && isLiveActivity(kind)) {
                        JSONObject indexed = drawer.session(engine, session);
                        if (indexed != null) {
                            target = Conversation.fromSession(indexed);
                            target.workspaceLabel = drawer.name(target.workspace);
                        }
                    }
                }
            }
            if (target != null) apply(target, event);
        }
    }

    private static boolean isLiveActivity(String kind) {
        switch (kind) {
            case "launch":
            case "turn_resumed":
            case "local_task_prompt":
            case "delta":
            case "thinking":
            case "message": return true;
            default: return false;
        }
    }

    private void apply(Conversation target, JSONObject event) {
        boolean wasActive = target.active != null;
        String oldSession = target.sessionId;
        if (!target.acceptEvent(event)) return;
        if (!rememberOpen(target, true)) return;
        if (oldSession == null && target.sessionId != null) {
            drawer.invalidate();
            if (target == current) activity.rememberConversation(workspaceName(target), target);
        }
        if (wasActive != (target.active != null)) refreshTabStates();
        String kind = event.optString("kind");
        switch (kind) {
            case "local_task_prompt":
            case "delta":
            case "thinking":
            case "message":
                if (target == current) {
                    scheduleFrame();
                    if (!wasActive) notice(0);
                }
                break;
            case "error":
            case "done":
                if (target == current) {
                    scheduleFrame();
                    if ("error".equals(kind)) failure(Conversation.text(event, "data"), R.string.error_send);
                    else notice(target.unbound ? R.string.send_unknown : 0);
                    updateControls();
                }
                drawer.invalidate();
                if (target == current && target.shouldReadLatest()) loadPage(target, null, target.needsSync);
                return;
            case "turn_resumed":
            case "launch":
                if (target == current) notice(0);
                break;
            default:
                break;
        }
        if (target.active != null && target.active.stopRequested) stop(target, target.active);
        if (target == current) updateControls();
    }

    void resync() {
        if (!online) return;
        drawer.refresh(true);
        ArrayList<Conversation> owners = new ArrayList<>();
        ArrayList<Conversation.Run> runs = new ArrayList<>();
        ArrayList<String> queried = new ArrayList<>();
        JSONArray ids = new JSONArray();
        for (Conversation target : open) {
            if (target.sessionId != null || target.active != null) target.needsSync = true;
            if (target.active == null) continue;
            owners.add(target);
            runs.add(target.active);
            queried.add(target.active.id);
            ids.put(target.active.id);
        }
        if (current != null && current.shouldReadLatest()) loadPage(current, null, true);
        if (ids.length() == 0) return;
        activity.invoke("live_runs", RemoteClient.object("runIds", ids), (data, error, uncertain) -> {
            if (!(data instanceof JSONArray)) return;
            JSONArray remaining = (JSONArray) data;
            Set<String> active = new HashSet<>();
            for (int index = 0; index < remaining.length(); index++) active.add(remaining.optString(index));
            for (int index = 0; index < owners.size(); index++) {
                Conversation target = owners.get(index);
                Conversation.Run run = runs.get(index);
                if (target.active != run || run.awaitingAck || !queried.get(index).equals(run.id)) continue;
                if (active.contains(run.id)) {
                    if (run.verifying) run.phase = Conversation.Phase.RUNNING;
                    run.verifying = false;
                    continue;
                }
                target.finish(run);
                target.lastPhase = Conversation.Phase.FINISHED;
                if (target.sessionId == null) target.unbound = true;
                if (target == current) {
                    scheduleFrame();
                    notice(target.unbound ? R.string.send_unknown : 0);
                    updateControls();
                }
                if (target == current && target.shouldReadLatest()) loadPage(target, null, true);
            }
            refreshTabStates();
            updateControls();
        });
    }

    void directoryChanged() { drawer.changed(); }

    private void bind(Conversation target, String session) {
        if (session != null && target.sessionId == null) {
            target.sessionId = session;
            target.unbound = false;
            drawer.invalidate();
            if (target == current) activity.rememberConversation(workspaceName(target), target);
        }
    }

    private Conversation lookup(String engine, String session) {
        for (Conversation target : open) if (engine.equals(target.engine) && session.equals(target.sessionId)) return target;
        return null;
    }

    private void updateControls() {
        historyLoading.setVisibility(current != null && current.loadingEarlier ? View.VISIBLE : View.GONE);
        composer.render(current, online);
        updateRunStatus();
        if (current == null) return;
        Conversation.Run run = current.active;
        int icon = run == null ? R.drawable.ic_send_prompt : R.drawable.ic_stop_prompt;
        if (sendIcon != icon) {
            sendIcon = icon;
            send.setImageResource(icon);
        }
        send.setContentDescription(activity.getString(run == null ? R.string.send_prompt : !run.owned ? R.string.stop_other_device
                : run.stopping || run.stopRequested ? R.string.stopping : R.string.stop_prompt));
        boolean canSubmit = run == null ? current.canSend() : current.canStop();
        send.setEnabled(online && canSubmit);
        send.setAlpha(send.isEnabled() ? 1f : 0.45f);
    }

    private void updateRunStatus() {
        Conversation.Phase phase = online && current != null ? current.phase() : Conversation.Phase.IDLE;
        if (renderedPhase == phase) return;
        renderedPhase = phase;
        int label;
        boolean busy = true;
        switch (phase) {
            case SENDING: label = R.string.sending; break;
            case RUNNING: label = R.string.run_in_progress; break;
            case STREAMING: label = R.string.streaming_reply; break;
            case STOPPING: label = R.string.stopping; break;
            case VERIFYING: label = R.string.verifying_run; break;
            case DESKTOP_ACTION: label = R.string.desktop_action; busy = false; break;
            case FINISHED: label = R.string.run_finished; busy = false; break;
            case FAILED: label = R.string.run_failed; busy = false; break;
            default: runStatus.setVisibility(View.GONE); return;
        }
        String message = activity.getString(label);
        if (!TextUtils.equals(runStatusText.getText(), message)) runStatusText.setText(message);
        runProgress.setVisibility(busy ? View.VISIBLE : View.GONE);
        runStatus.setVisibility(View.VISIBLE);
    }

    private void refreshTabStates() {
        tabs.render(open, current, online);
        drawer.selectionChanged();
    }

    private void notice(int message) {
        setNotice(notice, message);
    }

    private void setNotice(TextView view, int message) {
        if (message == 0) view.setVisibility(View.GONE);
        else {
            view.setText(message);
            view.setVisibility(View.VISIBLE);
        }
    }

    private void failure(String text, int fallback) {
        failure(notice, text, fallback);
    }

    private void failure(TextView view, String text, int fallback) {
        if (text == null || text.trim().isEmpty()) setNotice(view, fallback);
        else {
            view.setText(text.substring(0, Math.min(220, text.length())));
            view.setVisibility(View.VISIBLE);
        }
    }

    private void scheduleFrame() {
        if (queued || current == null) return;
        follow = nearEnd();
        queued = true;
        messages.postOnAnimation(frame);
    }

    private void drawFrame() {
        queued = false;
        if (current == null) return;
        if (messageRows.timeline.needsRebuild(current)) messageRows.refresh();
        else {
            for (int index = 0; index < messages.getChildCount(); index++) {
                RecyclerView.ViewHolder holder = messages.getChildViewHolder(messages.getChildAt(index));
                if (holder instanceof MessageHolder) ((MessageHolder) holder).bindCurrent();
            }
        }
        if (follow) scrollToEnd(current);
    }

    private boolean nearEnd() {
        if (messageRows.getItemCount() == 0 || messages.getChildCount() == 0) return true;
        View last = messageLayout.findViewByPosition(messageLayout.findLastVisibleItemPosition());
        return last != null && messages.getChildAdapterPosition(last) == messageRows.getItemCount() - 1
                && messageLayout.getDecoratedBottom(last) <= messages.getHeight() - messages.getPaddingBottom() + dp(48);
    }

    private void scrollToEnd(Conversation target) {
        int position = messageRows.getItemCount() - 1;
        if (position < 0) return;
        int ticket = ++tailRequest;
        if (messageLayout.findLastVisibleItemPosition() != position) messages.scrollToPosition(position);
        OneShotPreDrawListener.add(messages, () -> {
            if (current != target || ticket != tailRequest || position != messageRows.getItemCount() - 1) return;
            View last = messageLayout.findViewByPosition(position);
            if (last == null) return;
            int hidden = messageLayout.getDecoratedBottom(last) - (messages.getHeight() - messages.getPaddingBottom());
            if (hidden > 0) messages.scrollBy(0, hidden);
        });
    }

    static String conversationName(Conversation item) {
        return Conversation.first(item.title, Conversation.first(item.sessionId, engineName(item.engine)));
    }

    static String workspaceName(Conversation item) {
        if (item.workspaceLabel != null) return item.workspaceLabel;
        if (item.workspace == null) return engineName(item.engine);
        String path = item.workspace.replace('\\', '/');
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') end--;
        int slash = path.lastIndexOf('/', end - 1);
        return slash >= end - 1 ? item.workspace : path.substring(slash + 1, end);
    }

    static String engineName(String id) {
        if ("codex".equals(id)) return "Codex";
        if ("claude".equals(id)) return "Claude Code";
        if ("opencode".equals(id)) return "OpenCode";
        if ("omp".equals(id)) return "OMP";
        if ("pi".equals(id)) return "Pi";
        return id;
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }

    private TextView label(int size, int color) {
        TextView view = new TextView(activity);
        view.setTextSize(size);
        view.setTextColor(activity.getColor(color));
        return view;
    }

    private final class MessageAdapter extends RecyclerView.Adapter<MessageHolder> {
        final ConversationTimeline timeline = new ConversationTimeline();
        private ArrayList<RowState> states = new ArrayList<>();
        private Conversation owner;

        void refresh() {
            timeline.rebuild(current);
            ArrayList<RowState> previous = states;
            ArrayList<RowState> updated = new ArrayList<>(timeline.size());
            for (int index = 0; index < timeline.size(); index++) updated.add(new RowState(timeline.get(index)));
            states = updated;
            if (owner != current) {
                owner = current;
                notifyDataSetChanged();
                return;
            }
            DiffUtil.calculateDiff(new DiffUtil.Callback() {
                @Override public int getOldListSize() { return previous.size(); }
                @Override public int getNewListSize() { return updated.size(); }
                @Override public boolean areItemsTheSame(int oldPosition, int newPosition) {
                    return ConversationTimeline.sameLine(previous.get(oldPosition).row.line, updated.get(newPosition).row.line);
                }
                @Override public boolean areContentsTheSame(int oldPosition, int newPosition) {
                    return previous.get(oldPosition).sameContent(updated.get(newPosition));
                }
            }, false).dispatchUpdatesTo(this);
        }

        @Override public int getItemCount() { return timeline.size(); }
        ConversationTimeline.Row getItem(int position) { return timeline.get(position); }

        @Override public MessageHolder onCreateViewHolder(ViewGroup parent, int viewType) { return new MessageHolder(); }

        @Override public void onBindViewHolder(MessageHolder holder, int position) { holder.bind(getItem(position)); }

        private final class RowState {
            final ConversationTimeline.Row row;
            final long revision;
            final boolean expanded;
            final boolean copying;
            final boolean streaming;

            RowState(ConversationTimeline.Row row) {
                this.row = row;
                revision = row.revision();
                expanded = row.expanded();
                copying = timeline.canCopy(row);
                streaming = isStreaming(row.line);
            }

            boolean sameContent(RowState other) {
                return row.line == other.row.line && revision == other.revision && expanded == other.expanded
                        && copying == other.copying && streaming == other.streaming && row.toolCount == other.row.toolCount
                        && (!expanded || row.details.equals(other.row.details));
            }
        }
    }

    private final class MessageHolder extends RecyclerView.ViewHolder {
        final FrameLayout view;
        final LinearLayout card = new LinearLayout(activity);
        final LinearLayout header = new LinearLayout(activity);
        final TextView role = label(11, R.color.accent);
        final ImageView chevron = new ImageView(activity);
        final TextView body = label(14, R.color.text_primary);
        final ChatMarkdownView markdown = new ChatMarkdownView(activity);
        final LinearLayout actions = new LinearLayout(activity);
        final Button full = new Button(activity, null, 0, R.style.ActionButton);
        final ImageButton copy = new ImageButton(activity, null, 0, R.style.IconAction_Inline);
        ConversationTimeline.Row row;
        long rendered = -1;
        boolean showingTail;
        boolean showingBody;
        boolean showingCopy;

        MessageHolder() {
            super(new FrameLayout(ChatPanel.this.activity));
            view = (FrameLayout) itemView;
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            view.setPadding(0, dp(3), 0, dp(3));
            card.setOrientation(LinearLayout.VERTICAL);
            view.addView(card, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            header.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(header, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            role.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            role.setMaxLines(2);
            role.setEllipsize(TextUtils.TruncateAt.END);
            header.addView(role, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            chevron.setImageResource(R.drawable.ic_nav_chevron);
            chevron.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            header.addView(chevron, new LinearLayout.LayoutParams(dp(16), dp(16)));
            header.setOnClickListener(button -> {
                ConversationTimeline.Row selected = currentRow();
                if (selected == null || !selected.isProcess()) return;
                selected.toggle();
                bind(selected);
            });
            body.setLineSpacing(dp(2), 1f);
            body.setTextIsSelectable(true);
            body.setTextColor(activity.getColor(R.color.text_primary));
            body.setLinkTextColor(activity.getColor(R.color.link));
            card.addView(body, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            card.addView(markdown, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            full.setTextSize(12);
            full.setOnClickListener(button -> {
                ConversationTimeline.Row selected = currentRow();
                if (selected != null) showFull(selected);
            });
            actions.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams actionPlacement = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            actionPlacement.gravity = Gravity.END;
            card.addView(actions, actionPlacement);
            actions.addView(full, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            copy.setImageResource(R.drawable.ic_copy_content);
            copy.setPadding(dp(10), dp(5), dp(10), dp(5));
            copy.setOnClickListener(button -> copyMessage(currentRow()));
            actions.addView(copy, new LinearLayout.LayoutParams(dp(36), dp(26)));
        }

        private ConversationTimeline.Row currentRow() {
            int position = getBindingAdapterPosition();
            return position >= 0 && position < messageRows.getItemCount() ? messageRows.getItem(position) : null;
        }

        void bindCurrent() {
            ConversationTimeline.Row selected = currentRow();
            if (selected != null) bind(selected);
        }

        void bind(ConversationTimeline.Row next) {
            boolean contentChanged = row == null || row.line != next.line || next.isProcess() && row != next;
            row = next;
            if (contentChanged) {
                rendered = -1;
                boolean user = "user".equals(next.line.role);
                boolean process = next.isProcess();
                FrameLayout.LayoutParams placement = (FrameLayout.LayoutParams) card.getLayoutParams();
                placement.width = process ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;
                placement.gravity = user ? Gravity.END : Gravity.START;
                placement.setMarginStart(user ? dp(40) : 0);
                placement.setMarginEnd(user || process ? 0 : dp(40));
                card.setLayoutParams(placement);
                card.setBackgroundResource(process ? R.drawable.bg_composer : user ? R.drawable.bg_chat_user : R.drawable.bg_chat_assistant);
                card.setPadding(dp(10), dp(process ? 0 : 6), dp(10), dp(process ? 0 : 7));
                header.setVisibility(process ? View.VISIBLE : View.GONE);
                header.setMinimumHeight(dp(48));
                header.setClickable(process);
                header.setFocusable(process);
                TypedValue background = new TypedValue();
                if (process) activity.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, background, true);
                header.setBackgroundResource(background.resourceId);
                if (process && next.toolCount > 0) role.setText(activity.getResources().getQuantityString(
                        R.plurals.process_with_tools, next.toolCount, next.toolCount));
                else role.setText(R.string.process_title);
                role.setTextSize(12);
                chevron.setVisibility(process ? View.VISIBLE : View.GONE);
                body.setTextSize(process ? 13 : 14);
                body.getLayoutParams().width = process ? ViewGroup.LayoutParams.MATCH_PARENT : ViewGroup.LayoutParams.WRAP_CONTENT;
                body.setPadding(0, dp(process ? 4 : 0), 0, dp(process ? 10 : 0));
                full.setText(process ? R.string.full_process : R.string.full_message);
                String copyLabel = activity.getString("user".equals(next.line.role) ? R.string.copy_message : R.string.copy_reply);
                copy.setContentDescription(copyLabel);
                copy.setTooltipText(copyLabel);
            }
            update();
        }

        void update() {
            if (row == null) return;
            boolean process = row.isProcess();
            Conversation.Line line = row.line;
            boolean visible = !process || row.expanded();
            boolean tail = isStreaming(line);
            boolean canCopy = messageRows.timeline.canCopy(row);
            long revision = row.revision();
            if (rendered == revision && tail == showingTail && visible == showingBody && canCopy == showingCopy) return;
            showingBody = visible;
            showingTail = tail;
            showingCopy = canCopy;
            rendered = revision;
            if (process) {
                chevron.setRotation(row.expanded() ? 90f : 0f);
                header.setContentDescription(activity.getString(row.expanded() ? R.string.collapse_detail : R.string.expand_detail, role.getText()));
            } else header.setContentDescription(null);
            body.setVisibility(process && visible ? View.VISIBLE : View.GONE);
            markdown.setVisibility(process ? View.GONE : View.VISIBLE);
            boolean emptyMessage = !process && line.displayLength(tail) == 0;
            card.setVisibility(emptyMessage ? View.GONE : View.VISIBLE);
            view.setPadding(0, dp(emptyMessage ? 0 : 3), 0, dp(emptyMessage ? 0 : 3));
            boolean clipped = false;
            if (!visible) body.setText("");
            else if (process) clipped = renderProcess(body, row.details);
            else {
                String preview = line.markdownPreview(tail);
                markdown.setMarkdown(preview);
                clipped = preview.length() < line.displayLength(tail);
            }
            full.setVisibility(clipped ? View.VISIBLE : View.GONE);
            copy.setVisibility(canCopy ? View.VISIBLE : View.GONE);
            actions.setVisibility(clipped || canCopy ? View.VISIBLE : View.GONE);
        }
    }

    private boolean isStreaming(Conversation.Line line) {
        return current != null && current.active != null && current.active.streaming == line;
    }

    private void copyMessage(ConversationTimeline.Row row) {
        String text = messageRows.timeline.copyText(row);
        if (TextUtils.isEmpty(text)) return;
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        if (clipboard == null) {
            Toast.makeText(activity, R.string.copy_error, Toast.LENGTH_SHORT).show();
            return;
        }
        ClipData clip = ClipData.newPlainText("", text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        try {
            clipboard.setPrimaryClip(clip);
        } catch (RuntimeException unavailable) {
            Toast.makeText(activity, R.string.copy_error, Toast.LENGTH_SHORT).show();
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            Toast.makeText(activity, R.string.copy_done, Toast.LENGTH_SHORT).show();
        }
    }

    private boolean renderProcess(TextView body, List<Conversation.Line> details) {
        SpannableStringBuilder preview = new SpannableStringBuilder();
        boolean clipped = false;
        boolean wasThinking = false;
        int remaining = PROCESS_PREVIEW_CHARS;
        for (Conversation.Line detail : details) {
            boolean thinking = "thinking".equals(detail.role);
            if (remaining == 0 && thinking && wasThinking) {
                clipped = true;
                continue;
            }
            if (preview.length() > 0) preview.append(thinking && wasThinking ? "\n" : "\n\n");
            if (!thinking || !wasThinking) {
                int start = preview.length();
                preview.append(detailTitle(detail)).append('\n');
                preview.setSpan(new StyleSpan(Typeface.BOLD), start, preview.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            int limit = Math.min(PROCESS_PREVIEW_PER_ITEM, remaining);
            String part = detail.part(0, Math.min(limit, detail.length()));
            preview.append(part);
            remaining -= part.length();
            if (part.length() < detail.length()) {
                preview.append('…');
                clipped = true;
            }
            wasThinking = thinking;
        }
        body.setText(preview);
        return clipped;
    }

    private String detailTitle(Conversation.Line line) {
        if ("thinking".equals(line.role)) return activity.getString(R.string.thinking_detail);
        String label = activity.getString("tool_result".equals(line.role) ? R.string.tool_result_detail : R.string.tool_detail);
        return line.detailName == null ? label : activity.getString(R.string.tool_named_detail, label, line.detailName);
    }

    private void showFull(ConversationTimeline.Row row) {
        boolean process = row.isProcess();
        List<Conversation.Line> sections = process ? row.details : Collections.singletonList(row.line);
        TextView text = process ? label(14, R.color.text_primary) : null;
        ChatMarkdownView markdown = process ? null : new ChatMarkdownView(activity);
        View content = process ? text : markdown;
        content.setPadding(dp(16), dp(8), dp(16), dp(12));
        if (process) text.setTextIsSelectable(true);
        ScrollView body = new ScrollView(activity);
        body.addView(content);
        ArrayList<DetailPage> pages = new ArrayList<>();
        pages.add(new DetailPage(0, 0));
        int[] page = {0};
        int[] nextOffset = {0};
        AlertDialog dialog = new AlertDialog.Builder(activity).setTitle(process ? R.string.full_process : R.string.full_message).setView(body)
                .setNegativeButton(android.R.string.cancel, null).setNeutralButton(R.string.previous_part, null)
                .setPositiveButton(R.string.next_part, null).create();
        Runnable render = () -> {
            DetailPage cursor = pages.get(page[0]);
            Conversation.Line line = sections.get(cursor.section);
            int length = line.displayLength(isStreaming(line));
            int start = Math.min(cursor.offset, length);
            int end = process ? Math.min(length, start + Conversation.DETAIL_CHARS)
                    : line.markdownPageEnd(start, length, Conversation.DETAIL_CHARS);
            String part = line.part(start, end);
            nextOffset[0] = start + part.length();
            if (process) {
                text.setText(part);
                dialog.setTitle(detailTitle(line));
            } else markdown.setMarkdown(part);
            body.scrollTo(0, 0);
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setEnabled(page[0] != 0);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(nextOffset[0] < length || cursor.section + 1 < sections.size());
        };
        dialog.setOnShowListener(unused -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(button -> { page[0]--; render.run(); });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                DetailPage cursor = pages.get(page[0]);
                Conversation.Line line = sections.get(cursor.section);
                int length = line.displayLength(isStreaming(line));
                int next = nextOffset[0];
                if (next >= length && cursor.section + 1 >= sections.size()) {
                    render.run();
                    return;
                }
                if (++page[0] == pages.size()) {
                    pages.add(next < length ? new DetailPage(cursor.section, next)
                            : new DetailPage(cursor.section + 1, 0));
                }
                render.run();
            });
            render.run();
        });
        dialog.show();
    }

    private static final class DetailPage {
        final int section;
        final int offset;

        DetailPage(int section, int offset) {
            this.section = section;
            this.offset = offset;
        }
    }
}
