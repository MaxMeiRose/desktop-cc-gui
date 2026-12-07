package io.ccgui.mobile.preview;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

import org.json.JSONArray;
import org.json.JSONObject;

final class ComposerCache {
    static final long CATALOG_AGE = TimeUnit.HOURS.toMillis(6);
    static final long INFO_AGE = TimeUnit.MINUTES.toMillis(15);
    private static final int MAX_ENTRIES = 96;

    interface Store {
        void read(String key, Consumer<JSONObject> reply);
        void write(String key, JSONObject entry);
    }

    interface Fetch { void request(RemoteClient.Reply reply); }

    private final Store store;
    private final LongSupplier now;
    private final Map<String, JSONObject> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<String, List<RemoteClient.Reply>> pending = new HashMap<>();

    ComposerCache(Store store, LongSupplier now) {
        this.store = store;
        this.now = now;
    }

    static String key(Conversation target, String hostVersion, String part) {
        String workspace = target.workspace == null ? null : SessionDirectory.pathKey(target.workspace);
        return new JSONArray(Arrays.asList(part, hostVersion, target.engine, workspace, target.sessionId,
                target.provider, target.remotePath)).toString();
    }

    void load(String key, long maxAge, Fetch fetch, RemoteClient.Reply reply) {
        JSONObject entry = entries.get(key);
        if (fresh(entry, maxAge)) {
            reply.complete(entry.optJSONObject("data"), null, false);
            return;
        }
        List<RemoteClient.Reply> existing = pending.get(key);
        if (existing != null) {
            existing.add(reply);
            return;
        }
        List<RemoteClient.Reply> listeners = new ArrayList<>();
        listeners.add(reply);
        pending.put(key, listeners);
        if (entry != null) {
            fetch(key, entry, listeners, fetch);
            return;
        }
        store.read(key, stored -> {
            if (pending.get(key) != listeners) return;
            if (fresh(stored, maxAge)) {
                saveInMemory(key, stored);
                complete(key, listeners, stored.optJSONObject("data"), null, false);
            } else fetch(key, stored, listeners, fetch);
        });
    }

    void remember(String key, JSONObject data) {
        JSONObject entry = RemoteClient.object("savedAt", now.getAsLong(), "data", data);
        saveInMemory(key, entry);
        store.write(key, entry);
    }

    void reset() {
        entries.clear();
        cancelRequests();
    }

    void cancelRequests() {
        pending.clear();
    }

    private void fetch(String key, JSONObject cached, List<RemoteClient.Reply> listeners, Fetch fetch) {
        fetch.request((data, error, uncertain) -> {
            if (pending.get(key) != listeners) return;
            if (data instanceof JSONObject && error == null && !uncertain) {
                remember(key, (JSONObject) data);
                complete(key, listeners, data, null, false);
            } else {
                JSONObject fallback = cached == null ? null : cached.optJSONObject("data");
                if (uncertain && fallback != null) {
                    saveInMemory(key, cached);
                    complete(key, listeners, fallback, null, false);
                } else complete(key, listeners, null, error, uncertain);
            }
        });
    }

    private boolean fresh(JSONObject entry, long maxAge) {
        if (entry == null || entry.optJSONObject("data") == null || maxAge <= 0) return false;
        long savedAt = entry.optLong("savedAt", -1);
        long current = now.getAsLong();
        return savedAt >= 0 && savedAt <= current && current - savedAt < maxAge;
    }

    private void saveInMemory(String key, JSONObject entry) {
        entries.put(key, entry);
        if (entries.size() > MAX_ENTRIES) entries.remove(entries.keySet().iterator().next());
    }

    private void complete(String key, List<RemoteClient.Reply> listeners, Object data, String error, boolean uncertain) {
        pending.remove(key);
        for (RemoteClient.Reply listener : listeners) listener.complete(data, error, uncertain);
    }
}
