import { expect, it, vi } from "vitest";
import type { SessionMeta } from "@/lib/ipc";
import { notifyRemoteResync } from "@/lib/remote-wire";
import { sessionKey } from "./persistence";
import { subscribeRemoteHistoryRecovery } from "./remote-history";
import { EMPTY_SESSION } from "./stream";

function session(sessionId: string): SessionMeta {
  return {
    engine: "codex", sessionId, workspacePath: "workspace", filePath: "", fileSize: 0,
    fileMtimeMs: 0, title: sessionId, preview: "", createdAt: null, updatedAt: null,
    messageCount: 0, pinned: false, customTitle: null,
  };
}

it("reloads idle sessions from their history and waits for a streaming session to finish", async () => {
  const idle = session("idle");
  const busy = session("busy");
  const closed = session("closed");
  const keyOf = (meta: SessionMeta) => sessionKey(meta.engine, meta.sessionId, meta.workspacePath);
  const state = {
    openTabs: [idle, busy].map(({ engine, sessionId, workspacePath }) => ({ engine, sessionId, workspacePath })),
    sessions: [idle, busy, closed],
    bySession: {
      [keyOf(idle)]: { ...EMPTY_SESSION },
      [keyOf(busy)]: { ...EMPTY_SESSION, streaming: true },
      [keyOf(closed)]: { ...EMPTY_SESSION },
    },
    archivedSessionKeys: {},
    streamingByKey: {},
    reloadSession: vi.fn(async (_session: SessionMeta) => undefined),
    refreshSessions: vi.fn(async () => undefined),
  };
  const onStoreChange = new Set<() => void>();
  const dispose = subscribeRemoteHistoryRecovery(() => state, (listener) => {
    onStoreChange.add(listener);
    return () => { onStoreChange.delete(listener); };
  });
  try {
    notifyRemoteResync("event_gap");
    await Promise.resolve();
    expect(state.refreshSessions).toHaveBeenCalledOnce();
    expect(state.reloadSession.mock.calls).toEqual([[idle]]);

    state.bySession[keyOf(busy)].streaming = false;
    for (const listener of onStoreChange) listener();
    await Promise.resolve();
    expect(state.reloadSession.mock.calls).toEqual([[idle], [busy]]);
  } finally {
    dispose();
  }
  notifyRemoteResync("reconnect");
  expect(state.refreshSessions).toHaveBeenCalledOnce();
});
