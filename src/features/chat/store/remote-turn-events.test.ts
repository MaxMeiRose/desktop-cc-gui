import { afterEach, expect, it, vi } from "vitest";
import { ipc, type SessionPage } from "@/lib/ipc";
import { sessionKey, useChatStore } from "../store";
import {
  handleEngineEvents,
  optimisticMeta,
  registerPendingRunLifecycle,
  settledRuns,
  unregisterRunLifecycle,
  type EngineEventDeps,
} from "./engine-events";
import { EMPTY_SESSION, routeRun, runRouting, untrackRun } from "./stream";

const { getState, setState, getInitialState } = useChatStore;
const deps: EngineEventDeps = {
  get: getState,
  set: setState,
  drainQueue: vi.fn(),
  markUnseenIfBackground: vi.fn(),
  upsertSessionMeta: vi.fn(),
};

afterEach(() => {
  vi.runOnlyPendingTimers();
  vi.useRealTimers();
  for (const runId of runRouting.keys()) {
    unregisterRunLifecycle(runId);
    untrackRun(runId);
  }
  runRouting.clear();
  settledRuns.clear();
  setState(getInitialState(), true);
  localStorage.clear();
  vi.restoreAllMocks();
  vi.clearAllMocks();
});

it("does not claim a pending desktop send when a remote session gets its ID", () => {
  vi.useFakeTimers();
  const pending = { engine: "codex", sessionId: null, workspacePath: "D:/desktop" };
  const pendingKey = sessionKey(pending.engine, pending.sessionId, pending.workspacePath);
  const desktopRunId = "desktop-in-flight";
  const drafts = { [pendingKey]: "Desktop draft" };
  const tabs = [pending];
  registerPendingRunLifecycle(desktopRunId, {
    engine: pending.engine,
    sessionId: null,
    workspace: { id: "desktop", path: pending.workspacePath },
    turnId: desktopRunId,
    captures: [],
  });
  routeRun(desktopRunId, pendingKey);
  setState({ active: pending, openTabs: tabs, drafts });

  const thread = { engine: "codex", sessionId: "new-remote-thread", workspacePath: "D:/phone" };
  const identity = { engine: thread.engine, workspacePath: thread.workspacePath, runId: "new-remote", remoteRequestId: "new-remote" };
  handleEngineEvents([
    { ...identity, sessionId: null, seq: 1, kind: "launch", data: { model: "codex-model" } },
    { ...identity, sessionId: thread.sessionId, seq: 2, kind: "session", data: thread.sessionId,
      remotePrompt: { text: "First remote prompt", ts: Date.now() } },
  ], deps);

  expect(getState().active).toBe(pending);
  expect(getState().openTabs).toBe(tabs);
  expect(getState().drafts).toBe(drafts);
  expect(runRouting.get(desktopRunId)).toBe(pendingKey);
  expect(deps.upsertSessionMeta).toHaveBeenCalledWith(expect.objectContaining(thread));
  expect(getState().bySession[sessionKey(thread.engine, thread.sessionId, thread.workspacePath)].messages)
    .toMatchObject([{ role: "user", text: "First remote prompt" }]);
});

it("keeps the sending browser's existing user message instead of echoing another one", () => {
  vi.useFakeTimers();
  const thread = { engine: "codex", sessionId: "browser-thread", workspacePath: "D:/browser" };
  const key = sessionKey(thread.engine, thread.sessionId, thread.workspacePath);
  const runId = "browser-sending";
  const text = "Browser prompt";
  const timestamp = Date.now();
  const ownMessage = { seq: 1, role: "user", text, ts: new Date(timestamp).toISOString() };
  setState({ active: thread, openTabs: [thread], bySession: { [key]: { ...EMPTY_SESSION, messages: [ownMessage] } } });
  registerPendingRunLifecycle(runId, {
    engine: thread.engine,
    sessionId: thread.sessionId,
    workspace: { id: "browser", path: thread.workspacePath },
    turnId: runId,
    captures: [],
  });
  routeRun(runId, key);

  const event = {
    ...thread, runId, remoteRequestId: runId, seq: 1, kind: "delta" as const, data: "Reply",
    remotePrompt: { text, ts: timestamp },
  };
  handleEngineEvents([event], deps);
  vi.advanceTimersByTime(150);

  expect(getState().bySession[key].messages).toMatchObject([ownMessage, { role: "assistant", text: "Reply" }]);
  expect(getState().bySession[key].messages[0]).toBe(ownMessage);
});

it("merges in-flight history and reloads the completed turn without duplicating the remote prompt", async () => {
  vi.useFakeTimers();
  const thread = { engine: "codex", sessionId: "history-thread", workspacePath: "D:/history" };
  const key = sessionKey(thread.engine, thread.sessionId, thread.workspacePath);
  const identity = { ...thread, runId: "history-phone-turn", remoteRequestId: "history-phone-turn" };
  const history = Promise.withResolvers<SessionPage>();
  const loadPage = vi.spyOn(ipc, "loadSessionPage").mockReturnValueOnce(history.promise);
  vi.spyOn(ipc, "listPlanReviews").mockResolvedValue([]);
  const selection = getState().selectSession(thread.engine, thread.sessionId, thread.workspacePath);
  expect(loadPage).toHaveBeenCalledOnce();

  const timestamp = Date.now();
  const previous = { role: "user", text: "Same prompt", ts: new Date(timestamp - 1000).toISOString(), seq: 10 };
  const previousReply = { role: "assistant", text: "Previous reply", ts: previous.ts, seq: 11 };
  const remoteUser = { role: "user", text: previous.text, ts: new Date(timestamp + 1).toISOString(), seq: 12 };
  const delta = {
    ...identity, seq: 1, kind: "delta" as const, data: "New reply",
    remotePrompt: { text: remoteUser.text, ts: timestamp },
  };
  handleEngineEvents([delta], deps);
  vi.advanceTimersByTime(150);
  history.resolve({ messages: [previous, previousReply, remoteUser], nextBefore: null, subagentHistory: [] });
  await selection;

  expect(getState().bySession[key].messages).toMatchObject([
    previous, previousReply, { role: "user", text: remoteUser.text, seq: 12 },
    { role: "assistant", text: "New reply", live: true, seq: 13 },
  ]);

  handleEngineEvents([{ ...identity, seq: 2, kind: "done", data: { usage: null } }], deps);
  const finalReply = { role: "assistant", text: "New reply", ts: remoteUser.ts, seq: 13 };
  loadPage.mockResolvedValueOnce({ messages: [previous, previousReply, remoteUser, finalReply], nextBefore: null, subagentHistory: [] });
  await getState().reloadSession(optimisticMeta(thread.engine, thread.sessionId, thread.workspacePath, "History thread"));
  expect(getState().bySession[key].messages).toEqual([previous, previousReply, remoteUser, finalReply]);
});

it("accepts a second prompt on a reused Claude run without replaying the first turn", () => {
  vi.useFakeTimers();
  const thread = { engine: "claude", sessionId: "parked-thread", workspacePath: "D:/shared" };
  const key = sessionKey(thread.engine, thread.sessionId, thread.workspacePath);
  const runId = "parked-claude";
  const timestamp = Date.now();
  const first = { ...thread, runId, remoteRequestId: runId };
  handleEngineEvents([
    { ...first, seq: 1, kind: "delta", data: "First reply", remotePrompt: { text: "Continue", ts: timestamp } },
    { ...first, seq: 2, kind: "done", data: { usage: null } },
  ], deps);

  const followup = { ...first, remoteRequestId: "new-claude-request" };
  handleEngineEvents([
    { ...followup, seq: 3, kind: "turn_resumed", data: null, remotePrompt: { text: "Continue", ts: timestamp } },
    { ...followup, seq: 4, kind: "delta", data: "Second reply" },
  ], deps);
  vi.advanceTimersByTime(150);

  expect(getState().bySession[key].messages).toMatchObject([
    { role: "user", text: "Continue" },
    { role: "assistant", text: "First reply", live: false },
    { role: "user", text: "Continue" },
    { role: "assistant", text: "Second reply", live: true },
  ]);
  expect(getState().streamingByKey[key]).toBe(true);
});

it("shows the phone's prompt before a streamed Codex reply without changing another tab", () => {
  vi.useFakeTimers();
  const thread = { engine: "codex", sessionId: "shared-thread", workspacePath: "D:/shared" };
  const key = sessionKey(thread.engine, thread.sessionId, thread.workspacePath);
  const pending = { ...thread, sessionId: null };
  const pendingKey = sessionKey(pending.engine, pending.sessionId, pending.workspacePath);
  const tabs = [thread, pending];
  const drafts = { [pendingKey]: "Desktop draft" };
  const previous = { role: "assistant", text: "Earlier reply", seq: 12, ts: null };
  setState({ active: thread, openTabs: tabs, drafts, bySession: { [key]: { ...EMPTY_SESSION, messages: [previous] } } });

  const identity = { ...thread, runId: "phone-turn", remoteRequestId: "phone-turn" };
  const first = {
    ...identity,
    kind: "session" as const,
    seq: 1,
    data: thread.sessionId,
    remotePrompt: { text: "手机输入 🌱", ts: Date.now() },
  };
  handleEngineEvents([first, { ...identity, kind: "delta", seq: 2, data: "A streaming" }], deps);
  vi.advanceTimersByTime(150);

  expect(getState().bySession[key]?.messages).toMatchObject([
    previous,
    { role: "user", text: "手机输入 🌱", seq: 13 },
    { role: "assistant", text: "A streaming", live: true, seq: 14 },
  ]);
  expect(getState().openTabs).toBe(tabs);
  expect(getState().active).toBe(thread);
  expect(getState().drafts).toBe(drafts);

  handleEngineEvents([first, { ...identity, kind: "done", seq: 3, data: { usage: null } }], deps);
  expect(getState().bySession[key]?.messages.filter((message) => message.role === "user")).toHaveLength(1);
  expect(getState().streamingByKey[key]).toBeUndefined();
});
