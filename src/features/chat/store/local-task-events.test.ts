import { afterEach, describe, expect, it, vi } from "vitest";
import { registerTurnHooks } from "@/features/plugins/runtime/hooks";
import { ipc, type SendResult } from "@/lib/ipc";
import { sessionKey, useChatStore } from "../store";
import {
  handleEngineEvents,
  settledRuns,
  unregisterRunLifecycle,
  type EngineEventDeps,
} from "./engine-events";
import { runRouting, untrackRun } from "./stream";

vi.mock("@/lib/ipc", () => ({
  ipc: {
    sendMessage: vi.fn(),
    rescanSessions: vi.fn(async () => {}),
    getAppSettings: vi.fn(async () => ({})),
  },
}));

const { getState, setState, getInitialState } = useChatStore;
const deps: EngineEventDeps = {
  get: getState,
  set: setState,
  drainQueue: vi.fn(),
  markUnseenIfBackground: vi.fn(),
  upsertSessionMeta: vi.fn(),
};

const workspacePath = "D:/workspaces/local-task-events";
const foregroundPrompt = "Review my changes";
const draft = "My next question";
const attachments = { images: [`${workspacePath}/screenshot.png`], previews: {}, error: null };

function pendingForeground(pendingKey: string) {
  const state = getState();
  return {
    active: state.active,
    openTabs: state.openTabs,
    drafts: state.drafts,
    attachments: state.composerAttachments,
    session: state.bySession[pendingKey],
    streaming: state.streamingByKey[pendingKey],
  };
}

afterEach(() => {
  vi.runOnlyPendingTimers();
  vi.useRealTimers();
  for (const runId of runRouting.keys()) {
    unregisterRunLifecycle(runId);
    runRouting.delete(runId);
    untrackRun(runId);
  }
  settledRuns.clear();
  setState(getInitialState(), true);
  localStorage.clear();
  vi.clearAllMocks();
});

describe.each(["claude", "codex"] as const)("%s local task events", (engine) => {
  const pendingKey = sessionKey(engine, null, workspacePath);
  const foregroundSessionId = "foreground-thread";
  const foregroundKey = sessionKey(engine, foregroundSessionId, workspacePath);

  function startForegroundSend(caseId: string) {
    vi.useFakeTimers();
    const tab = { engine, sessionId: null, workspacePath };
    const foregroundRun = { engine, runId: `foreground-${engine}-${caseId}`, sessionId: foregroundSessionId };
    const launch = Promise.withResolvers<SendResult>();
    vi.mocked(ipc.sendMessage).mockReturnValueOnce(launch.promise);
    setState({ active: tab, openTabs: [tab], activeEngine: engine });
    return { foregroundRun, launch, send: getState().send(foregroundPrompt, []) };
  }

  async function capturePendingForeground() {
    await vi.waitFor(() => expect(ipc.sendMessage).toHaveBeenCalledOnce());
    getState().setDraft(pendingKey, draft);
    getState().setComposerAttachments(pendingKey, attachments);
    return structuredClone(pendingForeground(pendingKey));
  }

  it.each([
    {
      labels: "tagged",
      event: { runId: "background-run", localTaskId: "background-task", localTaskBot: true },
    },
    {
      labels: "untagged with a local-task run ID",
      event: { runId: "local-task-background-run" },
    },
  ])("keeps the pending foreground send and draft on a background session event ($labels)", async ({ event }) => {
    const { foregroundRun, launch, send } = startForegroundSend(event.runId);
    try {
      const pending = await capturePendingForeground();
      expect(pending.active?.sessionId).toBeNull();
      expect(pending.streaming).toBe(true);
      const sessionId = "bot-thread";
      handleEngineEvents([
        { ...event, engine, workspacePath, sessionId, seq: 1, kind: "session", data: sessionId },
      ], deps);

      expect(pendingForeground(pendingKey)).toEqual(pending);
    } finally {
      launch.resolve(foregroundRun);
      await send;
    }
  });

  it.each(["done", "error"] as const)("isolates a bot run ending in %s from a pending foreground send", async (terminal) => {
    const botRun = {
      engine,
      runId: `bot-${terminal}`,
      sessionId: "bot-thread",
      workspacePath,
      localTaskId: "background-task",
      localTaskBot: true,
    };
    const botKey = sessionKey(engine, botRun.sessionId, workspacePath);
    const botPrompt = "Summarize the background task";
    const taskError = terminal === "error" ? "The background task failed" : null;
    const afterTurn = vi.fn();
    const dispose = registerTurnHooks("test.local-task-events", { afterTurn });
    const { foregroundRun, launch, send } = startForegroundSend(terminal);
    try {
      const pending = await capturePendingForeground();

      handleEngineEvents([
        { ...botRun, seq: 0, kind: "local_task_prompt", data: botPrompt },
        { ...botRun, seq: 1, kind: "delta", data: "Bot " },
      ], deps);
      vi.advanceTimersByTime(100);

      expect(pendingForeground(pendingKey)).toEqual(pending);
      expect(getState().bySession[botKey]).toMatchObject({
        streaming: true,
        messages: [
          { role: "user", text: botPrompt },
          { role: "assistant", text: "Bot ", live: true },
        ],
      });

      handleEngineEvents([
        { ...botRun, seq: 2, kind: "delta", data: "reply" },
        { ...botRun, seq: 3, kind: terminal, data: taskError ?? { usage: null } },
      ], deps);

      expect(pendingForeground(pendingKey)).toEqual(pending);
      expect(getState().bySession[botKey]).toMatchObject({
        streaming: false,
        error: taskError,
        messages: [
          { role: "user", text: botPrompt },
          { role: "assistant", text: "Bot reply", live: false },
        ],
      });

      handleEngineEvents([
        { ...foregroundRun, seq: 1, kind: "session", data: foregroundRun.sessionId },
        { ...foregroundRun, seq: 2, kind: "delta", data: "Foreground reply" },
        { ...foregroundRun, seq: 3, kind: "done", data: { usage: null } },
      ], deps);

      expect(getState().active?.sessionId).toBe(foregroundRun.sessionId);
      expect(getState().drafts).toEqual({ [foregroundKey]: draft });
      expect(getState().composerAttachments).toEqual({ [foregroundKey]: attachments });
      expect(getState().bySession[foregroundKey]).toMatchObject({
        streaming: false,
        messages: [
          { role: "user", text: foregroundPrompt },
          { role: "assistant", text: "Foreground reply", live: false },
        ],
      });

      launch.resolve(foregroundRun);
      await send;
      expect(afterTurn).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
        runId: foregroundRun.runId,
        sessionId: foregroundRun.sessionId,
        status: "completed",
      }));
    } finally {
      launch.resolve(foregroundRun);
      await send;
      dispose();
    }
  });
});
