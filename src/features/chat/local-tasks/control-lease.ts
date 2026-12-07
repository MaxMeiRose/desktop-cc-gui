import type { LocalTask } from "@/lib/ipc";
import { sessionKey, useChatStore } from "../store";
import { refreshLocalTasks, updateLocalTask, useLocalTasks } from "./store";

export const TASK_BLUR_DELAY_MS = 1_500;
export const TASK_IDLE_DELAY_MS = 20_000;

export function mayReturnTask(task: LocalTask, draft: string, hasAttachments: boolean, composing: boolean, submitting: boolean) {
  return task.controller === "human" && !draft && !hasAttachments && !composing && !submitting
    && task.runOwner !== "human" && task.status !== "waiting" && task.status !== "stopping";
}

interface ControlLease {
  revision: number;
  composing: HTMLElement | null;
  pending: number;
  schedule: () => void;
  close: () => void;
}

const leases = new Map<string, ControlLease>();

export function canReturnTaskNow(task: LocalTask): boolean {
  const key = sessionKey(task.engine, task.sessionId, task.workspace);
  const lease = leases.get(key);
  if (lease?.pending || useLocalTasks.getState().returning[task.id]) return false;
  const state = useChatStore.getState();
  const attachments = state.composerAttachments[key];
  return mayReturnTask(task, state.drafts[key] ?? "",
    Boolean(attachments && (attachments.images.length || Object.keys(attachments.previews).length)),
    Boolean(lease?.composing?.isConnected), Boolean(state.streamingByKey[key] && task.runOwner !== "bot"));
}

function createLease(task: LocalTask, key: string): ControlLease {
  let timer: number | undefined;
  const currentTask = () => useLocalTasks.getState().bySession[key];
  const eligible = (current: LocalTask | undefined): current is LocalTask => {
    return current?.id === task.id && current.revision === task.revision && canReturnTaskNow(current);
  };
  const schedule = () => {
    window.clearTimeout(timer);
    const current = currentTask();
    if (current?.id !== task.id || current.revision !== task.revision || current.controller !== "human") {
      lease.close();
      return;
    }
    if (!eligible(current)) return;
    const focused = document.hasFocus()
      && document.activeElement?.closest("[data-local-task]")?.getAttribute("data-local-task") === task.id;
    timer = window.setTimeout(() => {
      const latest = currentTask();
      if (!eligible(latest)) return;
      lease.close();
      void updateLocalTask(latest, false).catch(() => refreshLocalTasks().catch(() => {}));
    }, focused ? TASK_IDLE_DELAY_MS : TASK_BLUR_DELAY_MS);
  };
  const unlistenTasks = useLocalTasks.subscribe((state, previous) => {
    if (state.bySession[key] !== previous.bySession[key]) schedule();
  });
  const unlistenChat = useChatStore.subscribe((state, previous) => {
    if (state.drafts[key] !== previous.drafts[key]
      || state.composerAttachments[key] !== previous.composerAttachments[key]
      || state.streamingByKey[key] !== previous.streamingByKey[key]) schedule();
  });
  window.addEventListener("blur", schedule);
  window.addEventListener("focus", schedule);
  const lease: ControlLease = {
    revision: task.revision, composing: null, pending: 0, schedule,
    close: () => {
      window.clearTimeout(timer);
      unlistenTasks();
      unlistenChat();
      window.removeEventListener("blur", schedule);
      window.removeEventListener("focus", schedule);
      if (leases.get(key) === lease) leases.delete(key);
    },
  };
  return lease;
}

export function noteLocalTaskInput(task: LocalTask, composing?: HTMLElement | null) {
  const id = task.sessionId;
  if (!id || task.controller !== "human") return;
  const key = sessionKey(task.engine, id, task.workspace);
  let lease = leases.get(key);
  if (lease?.revision !== task.revision) {
    lease?.close();
    lease = createLease(task, key);
    leases.set(key, lease);
  }
  if (composing !== undefined) lease.composing = composing;
  lease.schedule();
}

export function scheduleLocalTaskReturn(key: string) {
  leases.get(key)?.schedule();
}

export function holdTaskInput(key: string) {
  const lease = leases.get(key);
  if (!lease) return () => {};
  lease.pending += 1;
  lease.schedule();
  return () => {
    lease.pending -= 1;
    if (leases.get(key) === lease) lease.schedule();
  };
}
