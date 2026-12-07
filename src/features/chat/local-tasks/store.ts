import { useEffect } from "react";
import { create } from "zustand";
import { ipc, type LocalTask } from "@/lib/ipc";
import { isWeb, listen } from "@/lib/transport";
import { sessionKey } from "../store/persistence";

interface TaskIndex {
  tasks: LocalTask[];
  bySession: Record<string, LocalTask>;
  returning: Record<string, true>;
}

export const useLocalTasks = create<TaskIndex>(() => ({ tasks: [], bySession: {}, returning: {} }));

export const supportsLocalTasks = !isWeb && typeof navigator !== "undefined" && /Windows/i.test(navigator.userAgent);

function replaceTasks(incoming: LocalTask[]) {
  useLocalTasks.setState((previous) => {
    const old = new Map(previous.tasks.map((task) => [task.id, task]));
    const tasks = incoming.map((task) => {
      const existing = old.get(task.id);
      return existing && existing.revision === task.revision && existing.status === task.status
        && existing.sessionId === task.sessionId && existing.runId === task.runId
        && existing.updatedAt === task.updatedAt && existing.reportedModel === task.reportedModel ? existing : task;
    });
    if (tasks.length === previous.tasks.length && tasks.every((task, index) => task === previous.tasks[index])) {
      return previous;
    }
    return {
      tasks,
      bySession: Object.fromEntries(tasks.flatMap((task) => task.sessionId
        ? [[sessionKey(task.engine, task.sessionId, task.workspace), task]] : [])),
    };
  });
}

let refreshRevision = 0;

export async function refreshLocalTasks() {
  const revision = ++refreshRevision;
  const tasks = await ipc.localTasksList();
  if (revision === refreshRevision) replaceTasks(tasks);
}

export async function updateLocalTask(task: LocalTask, takeOver: boolean) {
  if (!takeOver) {
    if (useLocalTasks.getState().returning[task.id]) throw new Error("TASK_RETURN_IN_PROGRESS");
    useLocalTasks.setState((state) => ({ returning: { ...state.returning, [task.id]: true } }));
  }
  try {
    const changed = await ipc.localTaskControl({ taskId: task.id, revision: task.revision }, takeOver);
    const current = useLocalTasks.getState().tasks;
    if (!current.some((entry) => entry.id === changed.id && entry.revision >= changed.revision)) {
      ++refreshRevision;
      replaceTasks(current.map((entry) => entry.id === changed.id ? changed : entry));
    }
    void refreshLocalTasks().catch(() => {});
    return changed;
  } finally {
    if (!takeOver) useLocalTasks.setState((state) => {
      const returning = { ...state.returning };
      delete returning[task.id];
      return { returning };
    });
  }
}

export function useLocalTaskFeed() {
  useEffect(() => {
    if (!supportsLocalTasks) return;
    let cancelled = false;
    let unsubscribe: (() => void) | undefined;
    const refresh = () => { void refreshLocalTasks().catch(() => {}); };
    void listen("local-tasks://changed", refresh).then((unlisten) => {
      if (cancelled) unlisten();
      else { unsubscribe = unlisten; refresh(); }
    }).catch(() => {});
    return () => { cancelled = true; unsubscribe?.(); };
  }, []);
}
