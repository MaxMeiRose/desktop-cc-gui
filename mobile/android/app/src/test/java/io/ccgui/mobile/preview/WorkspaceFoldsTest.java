package io.ccgui.mobile.preview;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

final class WorkspaceFoldsTest {
    public static void main(String[] args) {
        Map<String, Set<String>> saved = new HashMap<>();
        WorkspaceFolds.Store store = new WorkspaceFolds.Store() {
            @Override public Set<String> read(String scope) { return saved.getOrDefault(scope, Collections.emptySet()); }
            @Override public void write(String scope, Set<String> collapsed) { saved.put(scope, collapsed); }
        };
        WorkspaceFolds first = new WorkspaceFolds(store);
        first.toggle("D:/Work");
        check(first.expanded("D:/Work") && saved.isEmpty(), "an unscoped drawer does not save a fold");
        first.scope("desktop-a");
        check(first.expanded("D:/Work"), "workspaces start expanded");
        first.toggle("D:\\Work\\");
        check(!first.expanded("d:/WORK"), "equivalent Windows paths share one persisted fold");
        check(!saved.get("desktop-a").contains("d:/work"), "persisted layout does not contain the original path");

        WorkspaceFolds restarted = new WorkspaceFolds(store);
        restarted.scope("desktop-a");
        check(!restarted.expanded("D:/Work"), "the fold survives app recreation");
        restarted.scope("desktop-b");
        check(restarted.expanded("D:/Work"), "a different connection is unaffected");
        restarted.toggle("D:/Other");
        restarted.scope(null);
        restarted.scope("desktop-a");
        check(!restarted.expanded("D:/Work") && restarted.expanded("D:/Other"), "returning restores only that connection's layout");
        restarted.toggle("D:/Work");
        first.scope(null);
        first.scope("desktop-a");
        check(first.expanded("D:/Work"), "expanding a folded workspace is also persisted");
        System.out.println("WorkspaceFoldsTest: restoration and connection isolation passed");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
