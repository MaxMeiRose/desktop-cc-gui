package io.ccgui.mobile.preview;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

final class WorkspaceFolds {
    interface Store {
        Set<String> read(String scope);
        void write(String scope, Set<String> collapsed);
    }

    private final Store store;
    private final Set<String> collapsed = new HashSet<>();
    private String scope;

    WorkspaceFolds(Store store) { this.store = store; }

    void scope(String value) {
        if (Objects.equals(scope, value)) return;
        scope = value;
        collapsed.clear();
        if (scope != null) collapsed.addAll(store.read(scope));
    }

    boolean expanded(String path) { return collapsed.isEmpty() || !collapsed.contains(key(path)); }

    void toggle(String path) {
        if (scope == null) return;
        String key = key(path);
        if (!collapsed.remove(key)) collapsed.add(key);
        store.write(scope, new HashSet<>(collapsed));
    }

    private static String key(String path) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(SessionDirectory.pathKey(path).getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
