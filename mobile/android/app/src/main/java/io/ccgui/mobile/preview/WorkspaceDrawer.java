package io.ccgui.mobile.preview;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

final class WorkspaceDrawer {
    interface Actions {
        boolean selected(String engine, String session);
        boolean running(String engine, String session);
        void open(Conversation conversation, String workspaceName);
        void create(String path, String workspaceName);
    }

    private final MainActivity activity;
    private final Actions actions;
    private final View sheet;
    private final View drawer;
    private final View chatContent;
    private final View back;
    private final Button create;
    private final TextView title;
    private final TextView subtitle;
    private final TextView status;
    private final ListView list;
    private final DirectoryAdapter adapter = new DirectoryAdapter();
    private final WorkspaceFolds folds;
    private final HashMap<String, SessionDirectory.Pages> browsed = new HashMap<>();
    private SessionDirectory directory = new SessionDirectory(null, null);
    private JSONArray locations;
    private JSONArray sessions;
    private String scopedPath;
    private SessionDirectory.Pages scopedPages;
    private boolean pagePending;
    private boolean pageFailed;
    private boolean online;
    private boolean choosingEngine;
    private SessionDirectory.Refresh pending;
    private boolean fetchFailed;
    private boolean catalogFresh;
    private boolean directoryFresh;
    private boolean readCache;
    private boolean readingCache;
    private boolean cachedDirectory;
    private int invalidations;
    private int navigation;
    private int connection;
    private int overviewPosition;
    private int overviewOffset;
    private int overviewRecentRows;
    private int recentRows;

    WorkspaceDrawer(MainActivity activity, View root, Actions actions) {
        this.activity = activity;
        this.actions = actions;
        SharedPreferences preferences = activity.getSharedPreferences("workspace_drawer", Context.MODE_PRIVATE);
        folds = new WorkspaceFolds(new WorkspaceFolds.Store() {
            @Override public Set<String> read(String scope) { return preferences.getStringSet(scope, Collections.emptySet()); }
            @Override public void write(String scope, Set<String> collapsed) {
                preferences.edit().putStringSet(scope, collapsed).apply();
            }
        });
        drawer = root.findViewById(R.id.navigation_drawer);
        sheet = root.findViewById(R.id.sidebar_sheet);
        chatContent = root.findViewById(R.id.conversation_content);
        back = root.findViewById(R.id.nav_back);
        create = root.findViewById(R.id.new_conversation);
        title = root.findViewById(R.id.sidebar_title);
        subtitle = root.findViewById(R.id.sidebar_subtitle);
        status = root.findViewById(R.id.directory_notice);
        list = root.findViewById(R.id.directory_list);
        list.setItemsCanFocus(true);
        list.setAdapter(adapter);
        back.setOnClickListener(view -> overview());
        create.setOnClickListener(view -> {
            SessionDirectory.Workspace workspace = directory.workspace(scopedPath);
            if (workspace != null && online && !choosingEngine) actions.create(workspace.path, workspace.name);
        });
        root.findViewById(R.id.close_sidebar).setOnClickListener(view -> close());
        root.findViewById(R.id.sidebar_scrim).setOnClickListener(view -> close());
        root.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int maxWidth = activity.getResources().getDimensionPixelSize(R.dimen.workspace_drawer_max_width);
            int width = Math.min(maxWidth, right - left - dp(34));
            ViewGroup.LayoutParams params = sheet.getLayoutParams();
            if (width > 0 && params.width != width) {
                params.width = width;
                sheet.setLayoutParams(params);
            }
        });
    }

    void open() {
        if (isOpen()) return;
        scopedPath = null;
        directoryFresh = false;
        navigation++;
        activity.hideKeyboard();
        restoreCached();
        refresh(false);
        drawer.setVisibility(View.VISIBLE);
        chatContent.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        render();
        list.setSelectionFromTop(0, 0);
    }

    void close() {
        if (!isOpen()) return;
        clearScope();
        navigation++;
        choosingEngine = false;
        drawer.setVisibility(View.GONE);
        chatContent.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
    }

    boolean back() {
        if (!isOpen()) return false;
        if (scopedPath == null) close();
        else overview();
        return true;
    }

    void reset() {
        close();
        connection++;
        online = false;
        pending = null;
        fetchFailed = false;
        locations = null;
        sessions = null;
        folds.scope(null);
        browsed.clear();
        overviewPosition = 0;
        overviewOffset = 0;
        overviewRecentRows = 0;
        catalogFresh = false;
        directoryFresh = false;
        readCache = false;
        readingCache = false;
        cachedDirectory = false;
        invalidations++;
        directory = new SessionDirectory(null, null);
        adapter.rows.clear();
        adapter.notifyDataSetChanged();
    }

    void scope(String value) {
        folds.scope(value);
        if (isOpen()) renderAtCurrentPosition();
    }

    void online(boolean ready) {
        if (!ready && online) {
            connection++;
            navigation++;
            pending = null;
            if (readingCache) readCache = false;
            readingCache = false;
            pagePending = false;
            catalogFresh = false;
            directoryFresh = false;
            choosingEngine = false;
        }
        online = ready;
        if (isOpen()) renderAtCurrentPosition();
    }

    void loadDirectory() {
        restoreCached();
        refresh(false);
    }

    void refresh(boolean force) {
        if (!online || pending != null || !force && directoryFresh) return;
        SessionDirectory.Refresh request = new SessionDirectory.Refresh();
        boolean reloadCatalog = force || !catalogFresh;
        int version = invalidations;
        int cacheRevision = activity.historyCache().revision();
        pending = request;
        fetchFailed = false;
        if (isOpen()) renderAtCurrentPosition();
        for (SessionDirectory.Source source : SessionDirectory.Source.values()) {
            if (!reloadCatalog && source == SessionDirectory.Source.WORKSPACES) {
                request.received(source, locations);
                continue;
            }
            if (!reloadCatalog && source == SessionDirectory.Source.SESSIONS) {
                request.received(source, sessions);
                continue;
            }
            activity.invoke(source.command, RemoteClient.object(), (data, error, uncertain) -> {
                if (pending == request && request.received(source, data)) received(request, version, cacheRevision, reloadCatalog);
            });
        }
    }

    private void received(SessionDirectory.Refresh request, int version, int cacheRevision, boolean reloadCatalog) {
        pending = null;
        if (version != invalidations) {
            if (isOpen()) list.post(() -> refresh(false));
            return;
        }
        SessionDirectory snapshot = request.directory();
        catalogFresh = snapshot != null;
        fetchFailed = snapshot == null || !request.hasVisibility();
        directoryFresh = !fetchFailed;
        if (snapshot != null) {
            locations = request.workspaces();
            sessions = request.sessions();
            cachedDirectory = false;
            if (reloadCatalog) activity.historyCache().writeDirectory(locations, sessions, cacheRevision);
            replaceDirectory(snapshot);
        } else if (isOpen()) renderAtCurrentPosition();
    }

    private void restoreCached() {
        if (readCache || directoryFresh) return;
        readCache = true;
        readingCache = true;
        int ticket = connection;
        activity.historyCache().readDirectory(data -> {
            if (ticket != connection) return;
            readingCache = false;
            if (data == null || (locations != null && sessions != null)) {
                if (isOpen()) renderAtCurrentPosition();
                return;
            }
            locations = data.optJSONArray("workspaces");
            sessions = data.optJSONArray("sessions");
            cachedDirectory = true;
            replaceDirectory(new SessionDirectory(locations, sessions));
        });
    }

    void discardCached() {
        if (!cachedDirectory) return;
        locations = null;
        sessions = null;
        cachedDirectory = false;
        browsed.clear();
        clearScope();
        replaceDirectory(new SessionDirectory(null, null));
    }

    private void replaceDirectory(SessionDirectory snapshot) {
        directory = snapshot;
        browsed.entrySet().removeIf(entry -> directory.workspace(entry.getKey()) == null);
        for (String path : browsed.keySet()) browsed.get(path).updateCached(directory.workspace(path));
        if (isOpen()) renderAtCurrentPosition();
    }

    void invalidate() {
        invalidations++;
        catalogFresh = false;
        directoryFresh = false;
    }

    void changed() {
        invalidate();
        if (!isOpen()) return;
        if (pending == null) refresh(false);
        else renderAtCurrentPosition();
    }

    boolean isOpen() { return drawer.getVisibility() == View.VISIBLE; }

    int navigation() { return navigation; }

    void choosingEngine(boolean busy) {
        choosingEngine = busy;
        if (isOpen()) render();
    }

    void selectionChanged() { if (isOpen()) render(); }

    String name(String path) {
        SessionDirectory.Workspace workspace = directory.workspace(path);
        return workspace == null ? null : workspace.name;
    }

    JSONObject session(String engine, String id) { return directory.session(engine, id); }

    private void saveOverviewPosition() {
        overviewPosition = list.getFirstVisiblePosition();
        View first = list.getChildAt(0);
        overviewOffset = first == null ? 0 : first.getTop() - list.getPaddingTop();
        overviewRecentRows = recentRows;
    }

    private void overview() {
        clearScope();
        navigation++;
        choosingEngine = false;
        render();
        restoreListPosition(overviewPosition, overviewOffset, overviewRecentRows);
    }

    private void clearScope() {
        scopedPath = null;
        scopedPages = null;
        pagePending = false;
        pageFailed = false;
    }

    private void toggleWorkspace(SessionDirectory.Workspace workspace) {
        folds.toggle(workspace.path);
        renderAtCurrentPosition();
    }

    private void showWorkspace(SessionDirectory.Workspace workspace) {
        saveOverviewPosition();
        scopedPath = workspace.path;
        scopedPages = browsed.computeIfAbsent(SessionDirectory.pathKey(workspace.path), path -> new SessionDirectory.Pages());
        pageFailed = false;
        pagePending = false;
        navigation++;
        choosingEngine = false;
        render();
        list.setSelection(0);
        if (scopedPages.rows.isEmpty()) loadScoped(workspace);
    }

    private void renderAtCurrentPosition() {
        int position = list.getFirstVisiblePosition();
        View first = list.getChildAt(0);
        int offset = first == null ? 0 : first.getTop() - list.getPaddingTop();
        int previousRecentRows = recentRows;
        render();
        restoreListPosition(position, offset, previousRecentRows);
    }

    private void restoreListPosition(int position, int offset, int previousRecentRows) {
        if (scopedPath == null && position > 0 && position >= previousRecentRows) position += recentRows - previousRecentRows;
        if (!adapter.rows.isEmpty()) list.setSelectionFromTop(Math.max(0, Math.min(position, adapter.rows.size() - 1)), offset);
    }

    private void loadScoped(SessionDirectory.Workspace workspace) {
        SessionDirectory.Pages pages = scopedPages;
        if (pages == null || pagePending || !pages.hasMore) return;
        if (pages.usingCache() || sessions != null && pages.after == null && pages.rows.isEmpty()) {
            pages.appendCached(workspace);
            renderAtCurrentPosition();
            return;
        }
        if (!online) return;
        pagePending = true;
        pageFailed = false;
        renderAtCurrentPosition();
        int ticket = connection;
        activity.invoke("list_workspace_sessions", RemoteClient.object("workspacePath", workspace.path,
                "limit", SessionDirectory.PAGE_SIZE, "after", pages.after), (data, error, uncertain) -> {
            if (ticket != connection || scopedPages != pages) return;
            pagePending = false;
            if ("unknown command: list_workspace_sessions".equals(error) && pages.after == null) {
                pages.appendCached(workspace);
            } else pageFailed = !(data instanceof JSONObject) || !pages.appendPage((JSONObject) data, workspace.path);
            renderAtCurrentPosition();
        });
    }

    private void render() {
        SessionDirectory.Workspace scoped = directory.workspace(scopedPath);
        boolean overview = scoped == null;
        if (overview) clearScope();
        title.setText(overview ? activity.getString(R.string.conversations_title) : scoped.name);
        subtitle.setVisibility(overview ? View.GONE : View.VISIBLE);
        subtitle.setText(R.string.sidebar_session_hint);
        back.setVisibility(overview ? View.GONE : View.VISIBLE);
        create.setVisibility(overview ? View.GONE : View.VISIBLE);
        create.setEnabled(online && !choosingEngine);
        adapter.rows.clear();
        recentRows = 0;
        boolean emptyWorkspaces = false;
        if (overview) {
            if (online && directoryFresh && !directory.recent().isEmpty()) {
                addSection(R.string.recent_sessions);
                for (SessionDirectory.Recent entry : directory.recent()) addSession(entry.workspaceName, entry.row, true);
                recentRows = adapter.rows.size();
            }
            addSection(R.string.workspaces);
            List<SessionDirectory.Workspace> workspaces = directory.workspaces();
            emptyWorkspaces = workspaces.isEmpty();
            for (SessionDirectory.Workspace workspace : workspaces) {
                boolean expanded = folds.expanded(workspace.path);
                boolean hasSessions = !workspace.sessions.isEmpty();
                adapter.rows.add(new Entry(workspace.name, null, hasSessions ? R.drawable.ic_nav_chevron : R.drawable.ic_nav_folder,
                        false, true, hasSessions ? () -> toggleWorkspace(workspace) : null,
                        () -> actions.create(workspace.path, workspace.name), hasSessions ? expanded : null));
                if (!expanded) continue;
                for (JSONObject row : workspace.recent()) addSession(workspace.name, row, false);
                if (workspace.sessions.size() > SessionDirectory.RECENT_LIMIT) {
                    addPageAction(R.string.more_workspace_sessions, () -> showWorkspace(workspace));
                }
            }
        } else if (scopedPages != null) {
            for (JSONObject row : scopedPages.rows) addSession(scoped.name, row, false);
            if (scopedPages.hasMore && (online || scopedPages.usingCache()) && (!pagePending || !scopedPages.rows.isEmpty())) {
                int label = pagePending ? R.string.loading : pageFailed ? R.string.retry : R.string.load_more_sessions;
                addPageAction(label, pagePending ? null : () -> loadScoped(scoped));
            }
        }
        adapter.notifyDataSetChanged();

        int message = 0;
        if (!online) message = R.string.not_connected;
        else if (!overview && pageFailed) message = R.string.error_session_page;
        else if (overview && fetchFailed && pending == null) message = R.string.error_list;
        else if (overview && emptyWorkspaces) message = pending != null || readingCache ? R.string.loading : R.string.empty_workspaces;
        else if (!overview && adapter.rows.isEmpty()) message = pagePending ? R.string.loading : R.string.empty_sessions;
        setStatus(message);
    }

    private void addSection(int label) {
        adapter.rows.add(new Entry(activity.getString(label), null, 0, false, false, null, null, null));
    }

    private void addPageAction(int label, Runnable action) {
        adapter.rows.add(new Entry(activity.getString(label), null, R.drawable.ic_nav_chevron,
                false, false, action, null, null));
    }

    void setStatus(int message) {
        status.setVisibility(message == 0 ? View.GONE : View.VISIBLE);
        if (message != 0) status.setText(message);
    }

    private void addSession(String workspaceName, JSONObject row, boolean showWorkspace) {
        String engine = Conversation.text(row, "engine");
        String id = Conversation.text(row, "sessionId");
        String name = Conversation.first(Conversation.text(row, "customTitle"), Conversation.text(row, "title"));
        String label = Conversation.first(name, id);
        boolean running = online && actions.running(engine, id);
        String detail = showWorkspace ? (running ? activity.getString(R.string.session_working_label, workspaceName) : workspaceName)
                : running ? activity.getString(R.string.session_running) : ChatPanel.engineName(engine);
        adapter.rows.add(new Entry(label, detail, R.drawable.ic_nav_chat, actions.selected(engine, id), false,
                () -> actions.open(Conversation.fromSession(row), workspaceName), null, null));
    }

    private int dp(int value) { return Math.round(value * activity.getResources().getDisplayMetrics().density); }

    private static final class Entry {
        final String title;
        final String subtitle;
        final int icon;
        final boolean selected;
        final boolean workspace;
        final Runnable open;
        final Runnable create;
        final Boolean expanded;

        Entry(String title, String subtitle, int icon, boolean selected, boolean workspace, Runnable open, Runnable create,
              Boolean expanded) {
            this.title = title;
            this.subtitle = subtitle;
            this.icon = icon;
            this.selected = selected;
            this.workspace = workspace;
            this.open = open;
            this.create = create;
            this.expanded = expanded;
        }
    }

    private final class DirectoryAdapter extends BaseAdapter {
        final ArrayList<Entry> rows = new ArrayList<>();

        @Override public int getCount() { return rows.size(); }
        @Override public Entry getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public int getViewTypeCount() { return 2; }
        @Override public int getItemViewType(int position) { return getItem(position).icon == 0 ? 0 : 1; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return getItem(position).icon != 0; }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            Entry item = getItem(position);
            if (item.icon == 0) {
                TextView heading = recycled == null ? new TextView(activity) : (TextView) recycled;
                heading.setTextSize(12);
                heading.setTextColor(activity.getColor(R.color.text_secondary));
                heading.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
                heading.setPaddingRelative(dp(6), dp(8), dp(6), dp(2));
                ViewCompat.setAccessibilityHeading(heading, true);
                heading.setText(item.title);
                return heading;
            }
            DirectoryRow row = recycled == null ? new DirectoryRow() : (DirectoryRow) recycled.getTag();
            row.bind(item);
            return row.root;
        }
    }

    private final class DirectoryRow {
        final LinearLayout root = new LinearLayout(activity);
        final LinearLayout target = new LinearLayout(activity);
        final ImageView icon = new ImageView(activity);
        final TextView primary = new TextView(activity);
        final TextView secondary = new TextView(activity);
        final ImageButton add = new ImageButton(activity);
        Entry item;

        DirectoryRow() {
            root.setTag(this);
            root.setGravity(Gravity.CENTER_VERTICAL);
            target.setMinimumHeight(dp(48));
            target.setGravity(Gravity.CENTER_VERTICAL);
            target.setFocusable(true);
            target.setOnClickListener(view -> { if (item.open != null) item.open.run(); });
            root.addView(target, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            target.addView(icon, new LinearLayout.LayoutParams(dp(16), dp(16)));
            LinearLayout labels = new LinearLayout(activity);
            labels.setOrientation(LinearLayout.VERTICAL);
            labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            LinearLayout.LayoutParams position = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            position.setMarginStart(dp(6));
            target.addView(labels, position);
            for (TextView text : new TextView[] {primary, secondary}) {
                text.setSingleLine(true);
                text.setEllipsize(TextUtils.TruncateAt.END);
                labels.addView(text, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            secondary.setTextSize(11);
            secondary.setTextColor(activity.getColor(R.color.text_secondary));
            add.setBackgroundResource(R.drawable.bg_quiet_action);
            add.setImageTintList(ColorStateList.valueOf(activity.getColor(R.color.accent)));
            add.setImageResource(R.drawable.ic_nav_add);
            add.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            add.setPadding(dp(16), dp(16), dp(16), dp(16));
            add.setOnClickListener(view -> {
                if (item.create != null && online && !choosingEngine) item.create.run();
            });
            root.addView(add, new LinearLayout.LayoutParams(dp(48), dp(48)));
        }

        void bind(Entry next) {
            item = next;
            boolean more = !item.workspace && item.subtitle == null;
            root.setPaddingRelative(dp(item.workspace ? 0 : 10), dp(item.workspace ? 3 : 0), 0, 0);
            target.setPaddingRelative(dp(6), 0, dp(4), 0);
            target.setSelected(item.selected);
            target.setBackgroundResource(item.selected ? R.drawable.bg_session_tab_selected : R.drawable.bg_quiet_action);
            target.setClickable(item.open != null);
            target.setFocusable(item.open != null);
            if (item.expanded != null) target.setContentDescription(activity.getString(
                    item.expanded ? R.string.collapse_detail : R.string.expand_detail, item.title));
            else target.setContentDescription(item.subtitle == null ? item.title
                    : activity.getString(R.string.conversation_subtitle, item.title, item.subtitle));
            icon.setImageResource(item.icon);
            icon.setRotation(Boolean.TRUE.equals(item.expanded) ? 90f : 0f);
            primary.setText(item.title);
            primary.setTextSize(item.workspace ? 13 : 12);
            primary.setTextColor(activity.getColor(more ? R.color.accent : R.color.text_primary));
            primary.setTypeface(Typeface.create(item.workspace || item.selected ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
            secondary.setVisibility(item.subtitle == null ? View.GONE : View.VISIBLE);
            secondary.setText(item.subtitle);
            add.setVisibility(item.create == null ? View.GONE : View.VISIBLE);
            add.setEnabled(online && !choosingEngine);
            add.setAlpha(add.isEnabled() ? 1f : 0.48f);
            add.setContentDescription(activity.getString(R.string.new_in_workspace, item.title));
        }
    }
}
