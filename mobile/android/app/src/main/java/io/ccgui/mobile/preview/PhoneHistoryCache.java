package io.ccgui.mobile.preview;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.function.Function;

import org.json.JSONArray;
import org.json.JSONObject;

final class PhoneHistoryCache {
    private static final String TAG = "CcguiHistoryCache";
    private static final String LIMIT = "limit_mb";
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(job -> new Thread(job, "ccgui-history"));

    private final MainActivity activity;
    private final HistoryCache storage;
    private final SharedPreferences preferences;
    private final ComposerCache composer = new ComposerCache(new ComposerCache.Store() {
        @Override public void read(String key, Consumer<JSONObject> reply) { readComposer(key, reply); }
        @Override public void write(String key, JSONObject entry) { writeComposer(key, entry); }
    }, System::currentTimeMillis);
    private String scope;
    private int limit;
    private int revision;
    private boolean closed;

    PhoneHistoryCache(MainActivity activity, DeviceCredentialStore credentials) {
        this.activity = activity;
        Context context = activity.getApplicationContext();
        storage = new HistoryCache(context.getCacheDir().toPath().resolve("conversation-history-v1"), credentials::key);
        preferences = context.getSharedPreferences("history_cache", Context.MODE_PRIVATE);
        limit = HistoryCache.allowedLimit(preferences.getInt(LIMIT, HistoryCache.DEFAULT_LIMIT_MB));
        long initialBudget = HistoryCache.bytesForLimit(limit);
        IO.execute(() -> {
            try { storage.trim(initialBudget); }
            catch (Exception unavailable) { log("initialize", unavailable); }
        });
    }

    void scope(String value) {
        if (Objects.equals(scope, value)) return;
        scope = value;
        revision++;
        composer.reset();
    }

    int revision() { return revision; }

    int limit() { return limit; }

    ComposerCache composer() { return composer; }

    private boolean enabled(int request) { return !closed && request == revision && scope != null && limit > 0; }

    void read(Conversation target, Long before, int request, Consumer<JSONObject> reply) {
        if (!enabled(request)) {
            reply.accept(null);
            return;
        }
        Function<Long, String> ids = HistoryCache.ids(scope, target);
        IO.execute(() -> {
            JSONObject result = null;
            try { result = before == null ? storage.readWindow(ids) : storage.read(ids.apply(before)); }
            catch (Exception unavailable) { log("read", unavailable); }
            JSONObject page = result;
            activity.runOnUiThread(() -> {
                if (!closed) reply.accept(enabled(request) ? page : null);
            });
        });
    }

    void write(Conversation target, Long before, JSONObject page, int request) {
        if (!enabled(request)) return;
        Function<Long, String> ids = HistoryCache.ids(scope, target);
        Conversation.SavedWindow window = target.savedWindow();
        long budget = HistoryCache.bytesForLimit(limit);
        IO.execute(() -> {
            try {
                if (before != null) storage.write(ids.apply(before), page, budget);
                storage.writeWindow(ids, window, budget);
            }
            catch (Exception unavailable) { log("write", unavailable); }
        });
    }

    void readDirectory(Consumer<JSONObject> reply) {
        int request = revision;
        if (!enabled(request)) {
            reply.accept(null);
            return;
        }
        String id = directoryId();
        IO.execute(() -> {
            JSONObject result = null;
            try { result = storage.readDocument(id); }
            catch (Exception unavailable) { log("read sessions", unavailable); }
            JSONObject cached = result;
            activity.runOnUiThread(() -> {
                if (!closed) reply.accept(enabled(request) ? cached : null);
            });
        });
    }

    void writeDirectory(JSONArray locations, JSONArray sessions, int request) {
        if (!enabled(request)) return;
        String id = directoryId();
        long budget = HistoryCache.bytesForLimit(limit);
        IO.execute(() -> {
            try { storage.writeDocument(id, SessionDirectory.cachedCatalog(locations, sessions), budget); }
            catch (Exception unavailable) { log("write sessions", unavailable); }
        });
    }

    private String directoryId() { return "ccgui-session-directory-v1:" + scope; }

    private void readComposer(String key, Consumer<JSONObject> reply) {
        int request = revision;
        if (!enabled(request)) {
            reply.accept(null);
            return;
        }
        String id = composerId(key);
        IO.execute(() -> {
            JSONObject result = null;
            try { result = storage.readDocument(id); }
            catch (Exception unavailable) { log("read conversation options", unavailable); }
            JSONObject cached = result;
            activity.runOnUiThread(() -> {
                if (!closed) reply.accept(enabled(request) ? cached : null);
            });
        });
    }

    private void writeComposer(String key, JSONObject entry) {
        if (!enabled(revision)) return;
        String id = composerId(key);
        long budget = HistoryCache.bytesForLimit(limit);
        IO.execute(() -> {
            try { storage.writeDocument(id, entry, budget); }
            catch (Exception unavailable) { log("write conversation options", unavailable); }
        });
    }

    private String composerId(String key) {
        return new JSONArray(Arrays.asList("ccgui-composer-v1", scope, key)).toString();
    }

    void usage(Consumer<Long> reply) { measure(null, reply); }

    void resize(int megabytes, Consumer<Long> reply) {
        revision++;
        limit = HistoryCache.allowedLimit(megabytes);
        if (limit == 0) composer.reset();
        preferences.edit().putInt(LIMIT, limit).apply();
        measure(HistoryCache.bytesForLimit(limit), reply);
    }

    void clear(Consumer<Long> reply) {
        revision++;
        composer.reset();
        measure(0L, reply);
    }

    void close() {
        closed = true;
        composer.reset();
    }

    private void measure(Long trimTo, Consumer<Long> reply) {
        IO.execute(() -> {
            Long result = null;
            try { result = trimTo == null ? storage.usage() : storage.trim(trimTo); }
            catch (Exception unavailable) { log(trimTo == null ? "measure" : "trim", unavailable); }
            Long bytes = result;
            activity.runOnUiThread(() -> { if (!closed) reply.accept(bytes); });
        });
    }

    private static void log(String action, Exception error) {
        Log.w(TAG, "Could not " + action + " history cache: " + error.getClass().getSimpleName());
    }
}
