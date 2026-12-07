import { useState } from "react";
import { useTranslation } from "react-i18next";
import Bot from "lucide-react/dist/esm/icons/bot";
import { CLI_DISPLAY_NAMES } from "@/components/foundations/icons/engine-brands";
import { EngineIcon } from "@/components/foundations/icons/engine-icon";
import { ipc, type LocalTask } from "@/lib/ipc";
import { refreshLocalTasks, useLocalTasks } from "./store";

function TaskRow({ task, onSelect }: { task: LocalTask; onSelect: (task: LocalTask) => void }) {
  const { t } = useTranslation();
  const [stopping, setStopping] = useState(false);
  const [errorRunId, setErrorRunId] = useState<string | null>(null);
  const pendingRunId = !task.sessionId && task.runOwner === "bot" && task.status !== "stopping" ? task.runId : null;

  async function stop(runId: string) {
    setStopping(true);
    setErrorRunId(null);
    try {
      await ipc.localTaskStopPending(task.id, runId);
    } catch (reason) {
      if (!String(reason).includes("STALE_TASK_RUN")) setErrorRunId(runId);
    } finally {
      await refreshLocalTasks().catch(() => {});
      setStopping(false);
    }
  }

  return <li>
    <div className="flex items-center gap-1">
      <button type="button" disabled={!task.sessionId} title={`${task.title} · ${task.workspace}`} onClick={() => onSelect(task)}
        className="flex min-w-0 flex-1 items-center gap-2 rounded-lg px-2 py-1.5 text-left hover:bg-background-secondary-hover disabled:cursor-default">
        <EngineIcon engine={task.engine} className="shrink-0" />
        <span className="min-w-0 flex-1">
          <span className="block truncate text-text-primary">{task.title}</span>
          <span className="block truncate text-text-tertiary">{CLI_DISPLAY_NAMES[task.engine]}</span>
        </span>
        <span className="shrink-0 rounded-full bg-background-tertiary-default px-1.5 py-0.5">
          {t(task.controller === "human" ? "localTasks.humanControls" : `localTasks.${task.status}`)}
        </span>
      </button>
      {pendingRunId && <button type="button" disabled={stopping} onClick={() => void stop(pendingRunId)}
        className="shrink-0 rounded-md px-2 py-1 text-text-primary hover:bg-background-secondary-hover disabled:opacity-50">
        {t("localTasks.stopPending")}
      </button>}
    </div>
    {errorRunId && errorRunId === pendingRunId && <p className="px-2 text-text-error-primary" role="alert">
      {t("localTasks.stopFailed")}
    </p>}
  </li>;
}

export function TasksSidebar({ onSelect }: { onSelect: (task: LocalTask) => void }) {
  const { t } = useTranslation();
  const tasks = useLocalTasks((state) => state.tasks);
  if (tasks.length === 0) return null;

  return (
    <details className="mx-2 min-w-0 text-caption-1 text-text-secondary">
      <summary className="cursor-pointer rounded-md px-2 py-1.5 text-text-primary hover:bg-background-secondary-hover">
        <span className="inline-flex items-center gap-2">
          <Bot className="size-3.5 text-icon-secondary" aria-hidden />
          {t("localTasks.title")} <span className="text-text-tertiary">{tasks.length}</span>
        </span>
      </summary>
      <ul className="max-h-52 space-y-1 overflow-y-auto px-2 py-1" aria-label={t("localTasks.title")}>
        {tasks.map((task) => <TaskRow key={task.id} task={task} onSelect={onSelect} />)}
      </ul>
    </details>
  );
}
