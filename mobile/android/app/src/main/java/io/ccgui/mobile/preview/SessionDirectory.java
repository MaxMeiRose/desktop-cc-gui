package io.ccgui.mobile.preview;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;

final class SessionDirectory {
    static final int RECENT_LIMIT = 3;
    static final int PAGE_SIZE = 20;
    private static final int CROSS_WORKSPACE_LIMIT = 4;
    private final LinkedHashMap<String, Workspace> workspaces = new LinkedHashMap<>();
    private final HashMap<String, JSONObject> sessions = new HashMap<>();
    private final List<Recent> recent;

    SessionDirectory(JSONArray locations, JSONArray saved) {
        this(locations, saved, null, null);
    }

    private SessionDirectory(JSONArray locations, JSONArray saved, JSONObject settings, JSONArray engines) {
        if (locations != null) {
            for (int index = 0; index < locations.length(); index++) {
                JSONObject row = locations.optJSONObject(index);
                if (row == null) continue;
                String path = Conversation.text(row, "path");
                if (path == null) continue;
                String name = Conversation.first(Conversation.text(row, "name"), path);
                workspaces.putIfAbsent(pathKey(path), new Workspace(path, name));
            }
        }
        if (saved != null) {
            for (int index = 0; index < saved.length(); index++) {
                JSONObject row = saved.optJSONObject(index);
                if (row == null) continue;
                Workspace workspace = workspace(Conversation.text(row, "workspacePath"));
                String engine = Conversation.text(row, "engine");
                String session = Conversation.text(row, "sessionId");
                if (workspace == null || engine == null || session == null) continue;
                if (sessions.putIfAbsent(sessionKey(engine, session), row) == null) workspace.sessions.add(row);
            }
        }
        for (Workspace workspace : workspaces.values()) {
            workspace.sessions.sort((first, second) -> Long.compare(updatedAt(second), updatedAt(first)));
        }
        recent = settings == null || engines == null ? Collections.emptyList() : desktopRecent(locations, settings, engines);
    }

    List<Workspace> workspaces() { return new ArrayList<>(workspaces.values()); }

    List<Recent> recent() { return recent; }

    private List<Recent> desktopRecent(JSONArray locations, JSONObject settings, JSONArray engines) {
        HashSet<String> archived = new HashSet<>();
        JSONArray archivedIds = settings.optJSONArray("archivedWorkspaces");
        if (archivedIds != null) {
            for (int index = 0; index < archivedIds.length(); index++) archived.add(archivedIds.optString(index));
        }
        HashMap<String, String> names = new HashMap<>();
        for (int index = 0; index < locations.length(); index++) {
            JSONObject workspace = locations.optJSONObject(index);
            if (workspace == null || archived.contains(Conversation.text(workspace, "id"))) continue;
            String path = Conversation.text(workspace, "path");
            if (path != null) names.put(path, Conversation.first(Conversation.text(workspace, "name"), path));
        }
        HashSet<String> enabled = new HashSet<>();
        for (int index = 0; index < engines.length(); index++) {
            JSONObject engine = engines.optJSONObject(index);
            if (engine != null && engine.optBoolean("enabled")) enabled.add(Conversation.text(engine, "id"));
        }
        ArrayList<JSONObject> rows = new ArrayList<>();
        for (JSONObject session : sessions.values()) {
            if (names.containsKey(Conversation.text(session, "workspacePath"))
                    && (engines.length() == 0 || enabled.contains(Conversation.text(session, "engine")))) rows.add(session);
        }
        rows.sort((first, second) -> {
            int timeOrder = Long.compare(updatedAt(second), updatedAt(first));
            return timeOrder != 0 ? timeOrder : sessionKey(first).compareTo(sessionKey(second));
        });
        int count = Math.min(CROSS_WORKSPACE_LIMIT, rows.size());
        ArrayList<Recent> result = new ArrayList<>(count);
        for (int index = 0; index < count; index++) {
            JSONObject row = rows.get(index);
            result.add(new Recent(row, names.get(Conversation.text(row, "workspacePath"))));
        }
        return Collections.unmodifiableList(result);
    }

    Workspace workspace(String path) { return path == null ? null : workspaces.get(pathKey(path)); }

    JSONObject session(String engine, String session) { return sessions.get(sessionKey(engine, session)); }

    static String sessionKey(String engine, String session) { return engine + "\n" + session; }

    private static String sessionKey(JSONObject row) {
        return sessionKey(Conversation.text(row, "engine"), Conversation.text(row, "sessionId"));
    }

    static boolean samePath(String first, String second) {
        return first != null && second != null && pathKey(first).equals(pathKey(second));
    }

    private static long updatedAt(JSONObject row) { return row.optLong("updatedAt", row.optLong("createdAt", 0)); }

    static JSONObject cachedCatalog(JSONArray locations, JSONArray sessions) {
        JSONArray summaries = new JSONArray();
        String[] fields = {"engine", "sessionId", "workspacePath", "customTitle", "title", "provider", "model", "effort",
                "remote", "remotePath", "updatedAt", "createdAt"};
        for (int index = 0; index < sessions.length(); index++) {
            JSONObject row = sessions.optJSONObject(index);
            if (row == null) continue;
            Object[] metadata = new Object[fields.length * 2];
            for (int field = 0; field < fields.length; field++) {
                metadata[field * 2] = fields[field];
                metadata[field * 2 + 1] = row.opt(fields[field]);
            }
            summaries.put(RemoteClient.object(metadata));
        }
        return RemoteClient.object("workspaces", locations, "sessions", summaries);
    }

    static String pathKey(String path) {
        String value = path.replace('\\', '/');
        if (value.length() >= 2 && value.charAt(1) == ':') value = value.toLowerCase(Locale.ROOT);
        while (value.length() > 1 && value.endsWith("/")) value = value.substring(0, value.length() - 1);
        return value;
    }

    enum Source {
        WORKSPACES("list_workspaces"), SESSIONS("list_sessions"), SETTINGS("get_app_settings"), ENGINES("list_engines");

        final String command;

        Source(String command) { this.command = command; }
    }

    static final class Refresh {
        private final EnumMap<Source, Object> results = new EnumMap<>(Source.class);

        boolean received(Source source, Object data) {
            results.put(source, data);
            return results.size() == Source.values().length;
        }

        JSONArray workspaces() { return array(Source.WORKSPACES); }

        JSONArray sessions() { return array(Source.SESSIONS); }

        boolean hasVisibility() { return settings() != null && array(Source.ENGINES) != null; }

        SessionDirectory directory() {
            if (results.size() != Source.values().length || workspaces() == null || sessions() == null) return null;
            return new SessionDirectory(workspaces(), sessions(), settings(), array(Source.ENGINES));
        }

        private JSONObject settings() {
            Object value = results.get(Source.SETTINGS);
            return value instanceof JSONObject ? (JSONObject) value : null;
        }

        private JSONArray array(Source source) {
            Object value = results.get(source);
            return value instanceof JSONArray ? (JSONArray) value : null;
        }
    }

    static final class Pages {
        final ArrayList<JSONObject> rows = new ArrayList<>();
        private final HashSet<String> keys = new HashSet<>();
        private List<JSONObject> cached;
        private int cachedOffset;
        JSONObject after;
        boolean hasMore = true;

        boolean usingCache() { return cached != null; }

        void appendCached(Workspace workspace) {
            if (cached == null) cached = new ArrayList<>(workspace.sessions);
            int end = Math.min(cachedOffset + PAGE_SIZE, cached.size());
            for (; cachedOffset < end; cachedOffset++) add(cached.get(cachedOffset), workspace.path);
            hasMore = cachedOffset < cached.size();
        }

        void updateCached(Workspace workspace) {
            if (cached == null) return;
            int shown = Math.max(PAGE_SIZE, cachedOffset);
            cached = new ArrayList<>(workspace.sessions);
            rows.clear();
            keys.clear();
            cachedOffset = Math.min(shown, cached.size());
            for (int index = 0; index < cachedOffset; index++) add(cached.get(index), workspace.path);
            hasMore = cachedOffset < cached.size();
        }

        boolean appendPage(JSONObject page, String workspace) {
            JSONArray received = page.optJSONArray("sessions");
            JSONObject cursor = page.optJSONObject("nextCursor");
            if (received == null || !page.isNull("nextCursor") && cursor == null
                    || cursor != null && after != null && cursor.toString().equals(after.toString())) return false;
            for (int index = 0; index < received.length(); index++) {
                JSONObject session = received.optJSONObject(index);
                if (session != null) add(session, workspace);
            }
            after = cursor;
            hasMore = cursor != null;
            return true;
        }

        private void add(JSONObject row, String workspace) {
            if (!samePath(workspace, Conversation.text(row, "workspacePath"))) return;
            String engine = Conversation.text(row, "engine");
            String session = Conversation.text(row, "sessionId");
            if (engine != null && session != null && keys.add(sessionKey(engine, session))) rows.add(row);
        }
    }

    static final class Workspace {
        final String path;
        final String name;
        final ArrayList<JSONObject> sessions = new ArrayList<>();

        Workspace(String path, String name) {
            this.path = path;
            this.name = name;
        }

        List<JSONObject> recent() { return sessions.subList(0, Math.min(RECENT_LIMIT, sessions.size())); }
    }

    static final class Recent {
        final JSONObject row;
        final String workspaceName;

        Recent(JSONObject row, String workspaceName) {
            this.row = row;
            this.workspaceName = workspaceName;
        }
    }
}
