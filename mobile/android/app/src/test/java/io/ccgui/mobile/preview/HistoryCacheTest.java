package io.ccgui.mobile.preview;

import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.Objects;
import java.util.function.Function;

import javax.crypto.spec.SecretKeySpec;

import org.json.JSONArray;
import org.json.JSONObject;

final class HistoryCacheTest {
    private static final HistoryCache.Key KEY = () -> new SecretKeySpec(new byte[16], "AES");
    private static final String SCOPE = "sample-device";
    private static final long BUDGET = HistoryCache.bytesForLimit(16);

    public static void main(String[] args) throws Exception {
        Path work = Paths.get(args[0]);
        reopensHistoryAndRefreshesWithoutDuplicates(work.resolve("history-reopen"));
        clearsAndTrimsLeastRecentlyUsedRecords(work.resolve("history-capacity"));
        ignoresUnavailableOrCorruptCache(work.resolve("history-corruption"));
        restoresScopeOnlyWithItsStartupProfile();
        restoresOlderPagesAndRetainsTheLatestAcrossReopen(work.resolve("history-window"));
        retainsSessionCatalogSeparatelyFromHistory(work.resolve("history-directory"));
        revalidatesCachedHistoryWithoutReplacingRows(work.resolve("history-revalidation"));
        System.out.println("HistoryCacheTest: 7 scenarios passed");
    }

    private static void reopensHistoryAndRefreshesWithoutDuplicates(Path root) throws Exception {
        Conversation firstOpen = conversation("id", null);
        String latest = HistoryCache.id(SCOPE, firstOpen, null);
        String earlier = HistoryCache.id(SCOPE, firstOpen, 7L);
        HistoryCache writer = new HistoryCache(root, KEY);
        writer.write(latest, page(7L, row(7, "user", "你好，手机 👋"), row(8, "assistant", "**Private markdown**")), BUDGET);
        writer.write(earlier, page(null, row(4, "user", "Previous prompt"), row(6, "assistant", "Earlier reply")), BUDGET);
        check(writer.usage() > 0, "reports encrypted storage usage");
        try (DirectoryStream<Path> pages = Files.newDirectoryStream(root, "*.page")) {
            for (Path file : pages) {
                String stored = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                check(!stored.contains("Private markdown") && !stored.contains("Previous prompt"), "no transcript stored as plaintext");
            }
        }

        HistoryCache reopened = new HistoryCache(root, KEY);
        Conversation preview = conversation("id", null);
        check(preview.installCachedLatest(reopened.read(HistoryCache.id(SCOPE, preview, null))), "cached latest page can be displayed on reopen");
        equal("你好，手机 👋", preview.get(0).original(), "Unicode round trip");
        equal("**Private markdown**", preview.get(1).original(), "Markdown remains unchanged");
        check(!preview.canSend() && preview.shouldReadLatest(), "cached history does not validate the session before a desktop response");
        equal(7L, preview.historyRequestAtTop().before, "loaded cache exposes the original cursor");
        preview.installPage(reopened.read(earlier), 7L);
        equal(4, preview.size(), "earlier rows can be added without another desktop request");
        preview.installPage(page(8L, row(8, "assistant", "**Private markdown**"), row(9, "user", "Latest prompt")), null);
        check(preview.canSend(), "desktop history confirms the session after the cache preview");
        equal(5, preview.size(), "overlapping desktop history does not duplicate rows");
        equal(4L, preview.get(0).seq, "earlier cached rows remain available after an overlapping refresh");
        equal(null, preview.olderBefore, "existing earlier cursor remains authoritative for the retained rows");

        check(reopened.read(HistoryCache.id("other-device", preview, null)) == null, "separate paired desktop profile");
        check(reopened.read(HistoryCache.id(SCOPE, conversation("other-session", null), null)) == null, "separate session");
        check(reopened.read(HistoryCache.id(SCOPE, conversation("id", "remote"), null)) == null, "separate remote workspace");
        check(preview.discardCachedPreview() == false, "validated history is retained when discarding an unverified preview");
        Conversation revoked = conversation("id", null);
        check(revoked.installCachedLatest(reopened.read(latest)) && revoked.discardCachedPreview(), "unverified preview can be revoked");
        check(revoked.size() == 0 && !revoked.canSend(), "revoked preview is cleared without authorizing sending");
    }

    private static void clearsAndTrimsLeastRecentlyUsedRecords(Path root) throws Exception {
        Conversation target = conversation("id", null);
        String readRecently = HistoryCache.id(SCOPE, target, null);
        String unused = HistoryCache.id(SCOPE, target, 9L);
        String newPage = HistoryCache.id(SCOPE, target, 7L);
        JSONObject example = page(null, row(4, "user", "Same sized test page"));
        HistoryCache cache = new HistoryCache(root, KEY);
        cache.write(readRecently, example, BUDGET);
        long bytesPerPage = cache.usage();
        cache.write(unused, example, bytesPerPage * 2);
        try (DirectoryStream<Path> pages = Files.newDirectoryStream(root, "*.page")) {
            for (Path file : pages) Files.setLastModifiedTime(file, FileTime.fromMillis(1_000));
        }
        check(cache.read(readRecently) != null, "reading a page updates its recency");
        cache.write(newPage, example, bytesPerPage * 2);
        check(cache.read(unused) == null, "least recently used page is removed at the limit");
        check(cache.read(readRecently) != null && cache.read(newPage) != null, "recent pages retained");
        equal(bytesPerPage * 2, cache.usage(), "usage respects capacity");
        cache.write(newPage, example, bytesPerPage * 2);
        equal(bytesPerPage * 2, cache.usage(), "same cursor replacement does not duplicate storage");
        Files.createFile(root.resolve("interrupted.pending"));
        equal(0L, cache.trim(0), "clear removes all cache entries and interrupted writes");
        check(cache.read(readRecently) == null && !Files.exists(root.resolve("interrupted.pending")), "clear survives a reopen");
        cache.write(readRecently, example, 0);
        equal(0L, new HistoryCache(root, KEY).usage(), "disabled cache cannot be repopulated");
    }

    private static void ignoresUnavailableOrCorruptCache(Path root) throws Exception {
        HistoryCache cache = new HistoryCache(root, KEY);
        String latest = HistoryCache.id(SCOPE, conversation("id", null), null);
        check(cache.read(latest) == null, "uninitialized cache is a miss");
        cache.write(latest, page(null, row(1, "user", "First page")), BUDGET);
        try (DirectoryStream<Path> pages = Files.newDirectoryStream(root, "*.page")) {
            Path file = pages.iterator().next();
            byte[] sealed = Files.readAllBytes(file);
            sealed[sealed.length - 1] ^= 1;
            Files.write(file, sealed);
        }
        check(cache.read(latest) == null && cache.usage() == 0, "damaged data is rejected and removed");
        cache.write(latest, page(null, row(1, "user", "First page")), BUDGET);
        cache.write(latest, page(null), BUDGET);
        check(cache.read(latest) == null && cache.usage() == 0, "authoritative empty history removes a stale cached page");
    }

    private static void restoresScopeOnlyWithItsStartupProfile() {
        RemoteAddress address = RemoteAddress.fromInput("http://127.0.0.1:33880/?token=example");
        StartupProfile profile = StartupProfile.decode(new StartupProfile(address, null, null, SCOPE).encode());
        equal(SCOPE, profile.cacheScope, "scope survives startup profile serialization");
        equal(null, StartupProfile.decode(new StartupProfile(address, null).encode()).cacheScope, "older profile has no cache scope");
    }

    private static Conversation conversation(String id, String remotePath) {
        return new Conversation("codex", "D:/work", id, "Sample", "channel", "model", "high", remotePath);
    }

    private static void restoresOlderPagesAndRetainsTheLatestAcrossReopen(Path root) throws Exception {
        Conversation target = conversation("window", null);
        Function<Long, String> ids = HistoryCache.ids(SCOPE, target);
        HistoryCache writer = new HistoryCache(root, KEY);
        writer.write(ids.apply(null), page(7L, row(7, "user", "Recent"), row(8, "assistant", "Recent answer")), BUDGET);
        writer.write(ids.apply(7L), page(3L, row(3, "user", "Earlier"), row(4, "assistant", "Earlier answer")), BUDGET);
        writer.write(ids.apply(3L), page(null, row(1, "user", "Oldest"), row(2, "assistant", "Oldest answer")), BUDGET);
        check(target.installCachedLatest(writer.readWindow(ids)) && target.size() == 6 && target.olderBefore == null,
                "reopening restores previously read pages together instead of starting with the last page alone");

        target.installPage(page(20L, row(20, "user", "New prompt"), row(21, "assistant", "New answer")), null);
        writer.writeWindow(ids, target.savedWindow(), BUDGET);
        Conversation reopened = conversation("window", null);
        HistoryCache reader = new HistoryCache(root, KEY);
        check(reopened.installCachedLatest(reader.readWindow(ids)), "combined window survives cache reinitialization");
        equal(8, reopened.size(), "both the latest records and all previously loaded rows survive");
        equal(1L, reopened.get(0).seq, "the old prefix remains visible before the gap is fetched");
        equal(21L, reopened.lastHistorySeq(), "the newest saved answer remains at the end");
        equal(20L, reopened.historyRequestAtTop().before, "pending bridge cursor survives process recreation");
    }

    private static void retainsSessionCatalogSeparatelyFromHistory(Path root) throws Exception {
        HistoryCache cache = new HistoryCache(root, KEY);
        JSONArray workspaces = new JSONArray().put(RemoteClient.object("path", "D:/work", "name", "Work"));
        JSONArray sessions = new JSONArray().put(RemoteClient.object("workspacePath", "D:/work", "engine", "codex",
                "sessionId", "sample", "title", "Saved conversation", "preview", "Not required in the directory copy"));
        cache.writeDocument("catalog-owner", SessionDirectory.cachedCatalog(workspaces, sessions), BUDGET);
        JSONObject stored = new HistoryCache(root, KEY).readDocument("catalog-owner");
        SessionDirectory directory = new SessionDirectory(stored.getJSONArray("workspaces"), stored.getJSONArray("sessions"));
        equal("Saved conversation", directory.session("codex", "sample").optString("title"), "directory opens from local metadata");
        check(!directory.session("codex", "sample").has("preview"), "catalog does not store the transcript preview");
        check(cache.readDocument("another-owner") == null, "one connection's directory is isolated from another");
        equal(0L, cache.trim(0), "clearing the cache also clears the locally stored session directory");
    }

    private static void revalidatesCachedHistoryWithoutReplacingRows(Path root) throws Exception {
        Conversation target = conversation("conditional", "/remote/conversation.jsonl");
        Function<Long, String> ids = HistoryCache.ids(SCOPE, target);
        HistoryCache storage = new HistoryCache(root, KEY);
        equal("", target.pageArgs(null, false).getString("mobileHistoryRevision"), "first request opts in");
        check(!target.pageArgs(7L, false).has("mobileHistoryRevision"), "earlier pages use their own cursor");

        JSONObject saved = page(7L, row(7, "user", "你好，手机 👋"), row(8, "assistant", "**Saved reply**"));
        saved.put("historyRevision", "original-revision");
        target.installPage(saved, null);
        storage.writeWindow(ids, target.savedWindow(), BUDGET);

        Conversation reopened = conversation("conditional", "/remote/conversation.jsonl");
        check(reopened.installCachedLatest(storage.readWindow(ids)), "saved history displays from disk");
        check(!reopened.canSend(), "cached preview still needs host confirmation");
        equal("original-revision", reopened.pageArgs(null, true).getString("mobileHistoryRevision"), "cached revision is sent");
        Conversation.Line retained = reopened.get(1);
        JSONObject unchanged = page(7L).put("historyUnchanged", true).put("historyRevision", "wrong-revision");
        check(!reopened.confirmLatestHistory(unchanged) && !reopened.canSend(), "wrong revision cannot confirm the preview");
        unchanged.put("historyRevision", "original-revision");
        check(reopened.confirmLatestHistory(unchanged) && reopened.canSend(), "matching revision unlocks sending");
        check(reopened.get(1) == retained && reopened.size() == 2, "confirmation keeps original message rows");
        equal(7L, reopened.olderBefore, "confirmation retains the earlier cursor");

        reopened.installPage(page(7L, row(8, "assistant", "**Saved reply**"), row(9, "assistant", "New reply")), null);
        equal(3, reopened.size(), "legacy desktop still returns and merges the latest page");
        equal("", reopened.pageArgs(null, false).getString("mobileHistoryRevision"), "legacy response invalidates the token");

        reopened.installPage(page(null).put("historyRevision", "empty-revision"), null);
        storage.writeWindow(ids, reopened.savedWindow(), BUDGET);
        equal(0, reopened.size(), "an authoritative empty page replaces stale rows");
        JSONObject empty = storage.readWindow(ids);
        equal(0, empty.getJSONArray("messages").length(), "reopening does not restore deleted rows");
        equal("empty-revision", empty.getString("historyRevision"), "empty history can also be confirmed");
    }

    private static JSONObject row(long seq, String role, String text) {
        return RemoteClient.object("seq", seq, "role", role, "text", text);
    }

    private static JSONObject page(Long before, JSONObject... rows) {
        return RemoteClient.object("nextBefore", before, "messages", new JSONArray(Arrays.asList(rows)));
    }

    private static void equal(Object expected, Object actual, String message) {
        if (!Objects.equals(expected, actual)) throw new AssertionError(message + ": expected " + expected + ", got " + actual);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
