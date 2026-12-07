import { useCallback } from "react";
import { listenCliUpdateProgress, type CliUpdateProgress } from "@/lib/events";
import { newId } from "@/lib/id";
import { ipc } from "@/lib/ipc";
import { launchCliInstallInTerminal } from "./cliInstallTerminal";
import { isCliUpdateActive, useCliUpdateState, type CliUpdateFlowState } from "./cli-update-state";
import { notifyCliConfigChanged, type EngineId } from "./providers";
import { runCliUpdate, watchCliTerminal } from "./useCliVersionStatus";

export type { CliUpdateFlowState } from "./cli-update-state";

const MAX_LOG_LINES = 200;
const IDLE: CliUpdateFlowState = {
  status: "idle", plan: null, error: null, notice: null, runId: null, logs: [],
};

export interface CliUpdateFlow {
  state: CliUpdateFlowState;
  begin: () => Promise<void>;
  confirm: () => Promise<void>;
  close: () => void;
}

function current(engine: EngineId): CliUpdateFlowState | undefined {
  return useCliUpdateState.getState().tasks[engine];
}

function setTask(engine: EngineId, task: CliUpdateFlowState) {
  useCliUpdateState.setState((state) => ({ tasks: { ...state.tasks, [engine]: task } }));
}

export function restoreCliUpdate(engine: EngineId): void {
  if (current(engine)) useCliUpdateState.setState({ dialog: engine });
}

export function closeCliUpdate(engine: EngineId): void {
  const { tasks, dialog } = useCliUpdateState.getState();
  if (isCliUpdateActive(tasks[engine]?.status)) {
    if (dialog === engine) useCliUpdateState.setState({ dialog: null });
    return;
  }
  const retained = { ...tasks };
  delete retained[engine];
  useCliUpdateState.setState({ tasks: retained, dialog: dialog === engine ? null : dialog });
}

function errorText(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

export async function beginCliUpdate(engine: EngineId): Promise<void> {
  const previous = current(engine);
  if (isCliUpdateActive(previous?.status) || previous?.status === "planning") {
    restoreCliUpdate(engine);
    return;
  }
  const planning: CliUpdateFlowState = { ...IDLE, status: "planning" };
  useCliUpdateState.setState((state) => ({
    tasks: { ...state.tasks, [engine]: planning }, dialog: engine,
  }));
  try {
    const plan = await ipc.cliUpdatePlan(engine);
    if (current(engine) === planning) setTask(engine, { ...planning, status: "ready", plan });
  } catch (error) {
    if (current(engine) !== planning) return;
    setTask(engine, { ...planning, status: "error", error: errorText(error) });
  }
}

function patchRun(engine: EngineId, runId: string, patch: Partial<CliUpdateFlowState>): boolean {
  const task = current(engine);
  if (!task || task.runId !== runId || !isCliUpdateActive(task.status)) return false;
  setTask(engine, { ...task, ...patch });
  return true;
}

function recordProgress(engine: EngineId, runId: string, events: CliUpdateProgress[]): void {
  const task = current(engine);
  if (task?.status !== "running" || task.runId !== runId) return;
  const lines = events.flatMap((event) =>
    event.engine === engine && event.runId === runId
      && (event.phase === "stdout" || event.phase === "stderr")
      ? [{ stream: event.phase, text: event.line ?? "" }]
      : [],
  );
  if (lines.length) patchRun(engine, runId, { logs: [...task.logs, ...lines].slice(-MAX_LOG_LINES) });
}

function finish(engine: EngineId, runId: string, error: string | null): void {
  const finished = patchRun(engine, runId, { status: error === null ? "done" : "error", error });
  if (finished && error === null) notifyCliConfigChanged();
}

function terminalLine(backlog: string): string | undefined {
  const clean = backlog.slice(-4096)
    .replace(/\x1b\][^\x07]*(?:\x07|\x1b\\)|\x1b\[[0-?]*[ -/]*[@-~]/g, "")
    .split(/[\r\n]/)
    .map((line) => line.trim());
  return clean.reverse().find((line) => line.length > 1 && !line.includes("__CCGUI_CLI_DONE__"))?.slice(0, 240);
}

async function confirm(engine: EngineId): Promise<void> {
  const task = current(engine);
  if (!task?.plan?.canRun || (task.status !== "ready" && task.status !== "error")) return;
  const command = task.plan.terminalCommand;
  const runId = newId();
  setTask(engine, {
    ...task, runId, status: command ? "launching" : "running", logs: [],
    error: null, notice: null, terminal: undefined, terminalLine: undefined,
  });
  if (command) {
    try {
      const launch = await launchCliInstallInTerminal(command);
      if (!launch.ok) {
        patchRun(engine, runId, { status: "error", notice: launch.reason });
        return;
      }
      const { terminalId, workspacePath } = launch;
      patchRun(engine, runId, { status: "terminal", terminal: { terminalId, workspacePath } });
      void watchCliTerminal(engine, terminalId, (backlog) => {
        const line = terminalLine(backlog);
        if (current(engine)?.terminalLine !== line) patchRun(engine, runId, { terminalLine: line });
      }).then((error) => finish(engine, runId, error));
    } catch (error) {
      finish(engine, runId, errorText(error));
    }
    return;
  }

  let unlisten: (() => void) | undefined;
  try {
    unlisten = await listenCliUpdateProgress((events) => recordProgress(engine, runId, events))
      .catch(() => undefined);
    await runCliUpdate(engine, runId);
    finish(engine, runId, null);
  } catch (error) {
    finish(engine, runId, errorText(error));
  } finally {
    unlisten?.();
  }
}

export function useCliUpdateFlow(engine: EngineId): CliUpdateFlow {
  const state = useCliUpdateState((value) => value.tasks[engine] ?? IDLE);
  return {
    state,
    begin: useCallback(() => beginCliUpdate(engine), [engine]),
    confirm: useCallback(() => confirm(engine), [engine]),
    close: useCallback(() => closeCliUpdate(engine), [engine]),
  };
}
