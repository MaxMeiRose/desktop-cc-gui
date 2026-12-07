import { subscribeRemoteResync } from "@/lib/remote-wire";
import { sessionKey } from "./persistence";
import type { ChatStore } from "./types";

type RecoveryState = Pick<
  ChatStore,
  "openTabs" | "bySession" | "sessions" | "archivedSessionKeys" |
  "streamingByKey" | "reloadSession" | "refreshSessions"
>;

export function subscribeRemoteHistoryRecovery(
  get: () => RecoveryState,
  subscribe: (listener: () => void) => () => void,
): () => void {
  const pending = new Set<string>();
  let scheduled = false;
  let disposed = false;

  const schedule = () => {
    if (disposed || scheduled || !pending.size) return;
    scheduled = true;
    queueMicrotask(() => {
      scheduled = false;
      if (disposed) return;
      const { openTabs, bySession, sessions, archivedSessionKeys, streamingByKey, reloadSession } = get();
      const open = new Set<string>();
      for (const { engine, sessionId, workspacePath } of openTabs) {
        if (!sessionId) continue;
        const key = sessionKey(engine, sessionId, workspacePath);
        const session = bySession[key];
        if (!session || archivedSessionKeys[key]) continue;
        open.add(key);
        if (!pending.has(key) || streamingByKey[key] || session.streaming || session.loading) continue;
        const meta = sessions.find((entry) => entry.engine === engine && entry.sessionId === sessionId);
        if (meta) {
          pending.delete(key);
          void reloadSession(meta);
        }
      }
      for (const key of pending) {
        if (!open.has(key)) pending.delete(key);
      }
    });
  };

  const unlisten = subscribeRemoteResync(() => {
    const { openTabs, bySession, refreshSessions } = get();
    for (const tab of openTabs) {
      const key = sessionKey(tab.engine, tab.sessionId, tab.workspacePath);
      if (tab.sessionId && bySession[key]) pending.add(key);
    }
    void refreshSessions();
    schedule();
  });
  const unsubscribe = subscribe(schedule);
  return () => {
    disposed = true;
    unlisten();
    unsubscribe();
  };
}
