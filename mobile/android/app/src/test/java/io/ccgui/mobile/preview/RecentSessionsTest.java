package io.ccgui.mobile.preview;

import io.ccgui.mobile.preview.SessionDirectory.Source;
import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class RecentSessionsTest {
    public static void main(String[] args) {
        keepsTheFourMostRecentSessionsAcrossWorkspaces();
        matchesDesktopWorkspaceAndEngineVisibility();
        diskCacheSupportsBrowsingWithoutRecents();
        incompleteRefreshDoesNotPublishADirectory();
        failedRefreshDoesNotPublishRecents();
        dropsSessionsMissingFromTheNextDesktopSnapshot();
        System.out.println("RecentSessionsTest: 6 scenarios passed");
    }

    private static void keepsTheFourMostRecentSessionsAcrossWorkspaces() {
        JSONArray rows = new JSONArray()
                .put(session("codex", "oldest", "D:/one", "Oldest", 100L, 50))
                .put(session("claude", "latest", "D:/two", "Review", 600L, 60))
                .put(session("codex", "fifth", "D:/one", "Fifth", 200L, 70))
                .put(session("codex", "other-review", "D:/one", "Review", 500L, 80))
                .put(session("claude", "fourth", "D:/two", "Fourth", 300L, 90))
                .put(session("codex", "by-creation", "D:/one", "Created without an update", null, 400));
        SessionDirectory directory = refresh(workspaces(), rows, settings(), engines()).directory();
        expectRecentIds(directory, "latest", "other-review", "by-creation", "fourth");
        List<SessionDirectory.Recent> recent = directory.recent();
        check("Review".equals(recent.get(0).row.optString("title")) && "Second".equals(recent.get(0).workspaceName)
                && "Review".equals(recent.get(1).row.optString("title")) && "First".equals(recent.get(1).workspaceName),
                "matching titles retain distinct workspace labels");
        check(directory.workspace("D:/one").sessions.size() == 4, "recents do not truncate workspace history");
        check(directory.workspace("D:/one").recent().size() == SessionDirectory.RECENT_LIMIT, "workspace previews keep their own limit");
    }

    private static void matchesDesktopWorkspaceAndEngineVisibility() {
        JSONArray locations = workspaces().put(workspace("ws-archived", "D:/archived", "Archived"));
        JSONArray rows = new JSONArray()
                .put(session("codex", "unregistered", "D:/missing", "Unregistered workspace", 900L, 1))
                .put(session("codex", "case-mismatch", "d:/one", "Different case", 800L, 1))
                .put(session("codex", "slash-mismatch", "D:\\one", "Different separators", 700L, 1))
                .put(session("codex", "archived", "D:/archived", "Archived workspace", 600L, 1))
                .put(session("omp", "disabled", "D:/one", "Disabled but available engine", 500L, 1))
                .put(session("claude", "unavailable", "D:/two", "Enabled but unavailable engine", 400L, 1))
                .put(session("codex", "visible", "D:/one", "Exact workspace", 300L, 1));
        SessionDirectory.Refresh request = refresh(locations, rows, settings("ws-archived"), engines());
        check(request.hasVisibility(), "the desktop supplied both visibility inputs");
        expectRecentIds(request.directory(), "unavailable", "visible");
    }

    private static void diskCacheSupportsBrowsingWithoutRecents() {
        JSONArray rows = new JSONArray().put(session("codex", "cached", "D:/one", "Saved title", null, 400));
        JSONObject saved = SessionDirectory.cachedCatalog(workspaces(), rows);
        SessionDirectory directory = new SessionDirectory(saved.optJSONArray("workspaces"), saved.optJSONArray("sessions"));
        expectRecentIds(directory);
        JSONObject cached = directory.session("codex", "cached");
        check(cached != null && "Saved title".equals(cached.optString("title")), "disk cache retains browsable session metadata");
    }

    private static void incompleteRefreshDoesNotPublishADirectory() {
        JSONArray rows = new JSONArray().put(session("codex", "confirmed", "D:/one", "Task", 100L, 50));
        SessionDirectory.Refresh request = new SessionDirectory.Refresh();
        request.received(Source.SESSIONS, rows);
        request.received(Source.WORKSPACES, workspaces());
        check(!request.received(Source.SETTINGS, settings()) && request.directory() == null,
                "session and workspace lists cannot publish recents while the engine list is pending");
        check(request.received(Source.ENGINES, engines()), "the final response completes the refresh");
        expectRecentIds(request.directory(), "confirmed");
    }

    private static void failedRefreshDoesNotPublishRecents() {
        JSONArray rows = new JSONArray().put(session("codex", "unverified", "D:/one", "Task", 100L, 50));
        SessionDirectory.Refresh missingSettings = refresh(workspaces(), rows, null, engines());
        SessionDirectory.Refresh missingEngines = refresh(workspaces(), rows, settings(), null);
        for (SessionDirectory.Refresh request : Arrays.asList(missingSettings, missingEngines)) {
            check(!request.hasVisibility(), "a failed visibility request leaves visibility unverified");
            SessionDirectory directory = request.directory();
            expectRecentIds(directory);
            check(directory.session("codex", "unverified") != null, "valid directory data remains available for workspace browsing");
        }
        check(refresh(workspaces(), null, settings(), engines()).directory() == null,
                "a failed session list cannot publish a replacement directory");
    }

    private static void dropsSessionsMissingFromTheNextDesktopSnapshot() {
        JSONObject remaining = session("codex", "remaining", "D:/one", "Remaining", 100L, 50);
        JSONObject removedWorkspace = session("claude", "removed-workspace", "D:/two", "Removed workspace", 200L, 50);
        JSONObject deleted = session("codex", "deleted", "D:/one", "Deleted", 300L, 50);
        JSONArray rows = new JSONArray().put(remaining).put(removedWorkspace).put(deleted);
        expectRecentIds(refresh(workspaces(), rows, settings(), engines()).directory(), "deleted", "removed-workspace", "remaining");

        JSONArray locations = new JSONArray().put(workspace("ws-one", "D:/one", "First"));
        JSONArray updatedRows = new JSONArray().put(remaining).put(removedWorkspace);
        SessionDirectory updated = refresh(locations, updatedRows, settings(), engines()).directory();
        expectRecentIds(updated, "remaining");
        check(updated.session("codex", "deleted") == null, "a deleted session is absent from the replacement directory");
    }

    private static SessionDirectory.Refresh refresh(JSONArray locations, JSONArray rows, JSONObject settings, JSONArray engines) {
        SessionDirectory.Refresh request = new SessionDirectory.Refresh();
        request.received(Source.WORKSPACES, locations);
        request.received(Source.SESSIONS, rows);
        request.received(Source.SETTINGS, settings);
        request.received(Source.ENGINES, engines);
        return request;
    }

    private static JSONArray workspaces() {
        return new JSONArray().put(workspace("ws-one", "D:/one", "First")).put(workspace("ws-two", "D:/two", "Second"));
    }

    private static JSONObject workspace(String id, String path, String name) {
        return RemoteClient.object("id", id, "path", path, "name", name);
    }

    private static JSONObject settings(String... archivedIds) {
        return RemoteClient.object("archivedWorkspaces", new JSONArray(Arrays.asList(archivedIds)));
    }

    private static JSONArray engines() {
        return new JSONArray()
                .put(RemoteClient.object("id", "codex", "enabled", true, "available", true))
                .put(RemoteClient.object("id", "claude", "enabled", true, "available", false))
                .put(RemoteClient.object("id", "omp", "enabled", false, "available", true));
    }

    private static JSONObject session(String engine, String id, String workspace, String title, Long updatedAt, long createdAt) {
        return RemoteClient.object("engine", engine, "sessionId", id, "workspacePath", workspace, "title", title,
                "updatedAt", updatedAt, "createdAt", createdAt);
    }

    private static void expectRecentIds(SessionDirectory directory, String... ids) {
        check(directory != null, "a completed directory is available");
        List<String> actual = new ArrayList<>();
        for (SessionDirectory.Recent entry : directory.recent()) actual.add(entry.row.optString("sessionId"));
        List<String> expected = Arrays.asList(ids);
        check(actual.equals(expected), "expected recent sessions " + expected + ", got " + actual);
    }

    private static void check(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
