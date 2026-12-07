package io.ccgui.mobile.preview;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import org.json.JSONObject;

final class ComposerCacheTest {
    public static void main(String[] args) {
        keepsOptionsAcrossOpenAndRestart();
        refreshesExpiredOptionsAndKeepsTransientFallback();
        sharesRequestsAndIgnoresResponsesAfterDisconnect();
        separatesDesktopVersionWorkspaceEngineProviderAndSession();
        System.out.println("ComposerCacheTest: 4 scenarios passed");
    }

    private static void keepsOptionsAcrossOpenAndRestart() {
        TestStore store = new TestStore();
        AtomicLong clock = new AtomicLong(100);
        AtomicInteger requests = new AtomicInteger();
        ComposerCache.Fetch fetch = reply -> {
            requests.incrementAndGet();
            reply.complete(RemoteClient.object("model", "cached"), null, false);
        };
        ComposerCache cache = new ComposerCache(store, clock::get);
        cache.load("options", ComposerCache.CATALOG_AGE, fetch, expect("cached"));
        cache.load("options", ComposerCache.CATALOG_AGE, fetch, expect("cached"));
        ComposerCache restarted = new ComposerCache(store, clock::get);
        restarted.load("options", ComposerCache.CATALOG_AGE, fetch, expect("cached"));
        check(requests.get() == 1, "opening options again or restarting does not query the desktop");
        check(store.writes == 1, "cache hits do not write the same data again");
    }

    private static void refreshesExpiredOptionsAndKeepsTransientFallback() {
        TestStore store = new TestStore();
        AtomicLong clock = new AtomicLong(500);
        ComposerCache cache = new ComposerCache(store, clock::get);
        cache.load("models", ComposerCache.CATALOG_AGE, respond("initial"), expect("initial"));
        cache.load("models", 0, respond("manual refresh"), expect("manual refresh"));
        clock.addAndGet(ComposerCache.CATALOG_AGE);
        cache.load("models", ComposerCache.CATALOG_AGE, reply -> reply.complete(null, null, true), expect("manual refresh"));
        cache.load("models", ComposerCache.CATALOG_AGE, reply -> reply.complete(null, "engine disabled", false),
                (data, error, uncertain) -> check(data == null && "engine disabled".equals(error) && !uncertain,
                        "confirmed desktop errors do not return stale choices"));
        cache.load("models", ComposerCache.CATALOG_AGE, respond("updated"), expect("updated"));
        check(store.writes == 3, "only successful reads write cache entries");
    }

    private static void sharesRequestsAndIgnoresResponsesAfterDisconnect() {
        TestStore store = new TestStore();
        ComposerCache cache = new ComposerCache(store, () -> 500);
        ArrayDeque<RemoteClient.Reply> replies = new ArrayDeque<>();
        AtomicInteger shown = new AtomicInteger();
        RemoteClient.Reply confirm = (data, error, uncertain) -> shown.incrementAndGet();
        cache.load("info", ComposerCache.INFO_AGE, replies::add, confirm);
        cache.load("info", ComposerCache.INFO_AGE, replies::add, confirm);
        check(replies.size() == 1, "simultaneous requests share the same fetch");
        RemoteClient.Reply fromOldConnection = replies.remove();
        cache.cancelRequests();
        cache.load("info", ComposerCache.INFO_AGE, replies::add, confirm);
        fromOldConnection.complete(RemoteClient.object("model", "old"), null, false);
        check(shown.get() == 0 && store.writes == 0, "disconnected responses cannot display or persist");
        replies.remove().complete(RemoteClient.object("model", "current"), null, false);
        check(shown.get() == 1 && store.writes == 1, "reconnecting starts a new request");
        store.data.clear();
        cache.reset();
        cache.load("info", ComposerCache.INFO_AGE, respond("after clearing"), expect("after clearing"));
    }

    private static void separatesDesktopVersionWorkspaceEngineProviderAndSession() {
        Conversation context = conversation("codex", "D:\\Work\\", "abc", "primary");
        String key = ComposerCache.key(context, "1.2.7", "models");
        check(key.equals(ComposerCache.key(conversation("codex", "d:/WORK", "abc", "primary"), "1.2.7", "models")),
                "Windows spelling differences share a catalog");
        check(!key.equals(ComposerCache.key(context, "1.2.8", "models")), "desktop upgrades use a separate catalog");
        check(!key.equals(ComposerCache.key(context, "1.2.7", "options")), "model and partial catalogs are separate");
        for (Conversation other : new Conversation[]{conversation("cc", "d:/work", "abc", "primary"),
                conversation("codex", "d:/other", "abc", "primary"), conversation("codex", "d:/work", "second", "primary"),
                conversation("codex", "d:/work", "abc", "backup")}) {
            check(!key.equals(ComposerCache.key(other, "1.2.7", "models")), "different conversation contexts remain isolated");
        }
    }

    private static Conversation conversation(String engine, String path, String session, String provider) {
        return new Conversation(engine, path, session, null, provider, null, null, null);
    }

    private static ComposerCache.Fetch respond(String model) {
        return reply -> reply.complete(RemoteClient.object("model", model), null, false);
    }

    private static RemoteClient.Reply expect(String model) {
        return (data, error, uncertain) -> check(data instanceof JSONObject
                && model.equals(((JSONObject) data).optString("model")) && error == null && !uncertain, "expected model: " + model);
    }

    private static final class TestStore implements ComposerCache.Store {
        final Map<String, JSONObject> data = new HashMap<>();
        int writes;

        @Override public void read(String key, Consumer<JSONObject> reply) { reply.accept(data.get(key)); }
        @Override public void write(String key, JSONObject entry) {
            writes++;
            data.put(key, entry);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
