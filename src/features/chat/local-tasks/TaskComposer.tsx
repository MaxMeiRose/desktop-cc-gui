import { useCallback, useEffect, useLayoutEffect, useRef, useState, type ComponentProps, type ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { LocalTask } from "@/lib/ipc";
import { sessionKey } from "../store";
import { canReturnTaskNow, mayReturnTask, noteLocalTaskInput, scheduleLocalTaskReturn } from "./control-lease";
import { refreshLocalTasks, updateLocalTask, useLocalTasks } from "./store";

export { TASK_BLUR_DELAY_MS, TASK_IDLE_DELAY_MS } from "./control-lease";

export function TaskInputArea({ task, children, ...props }:
  Omit<ComponentProps<typeof TaskComposer>, "task"> & { task?: LocalTask }) {
  return task ? <TaskComposer key={task.id} task={task} {...props}>{children}</TaskComposer> : children;
}

export function TaskComposer({ task, draft, hasAttachments, submitting, focusComposer, children }: {
  task: LocalTask;
  draft: string;
  hasAttachments: boolean;
  submitting: boolean;
  focusComposer: () => void;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const wrapper = useRef<HTMLDivElement>(null);
  const inputRegion = useRef<HTMLDivElement>(null);
  const focusAfterClaim = useRef(false);
  const [composing, setComposing] = useState(false);
  const [changing, setChanging] = useState(false);
  const [error, setError] = useState(false);
  const key = sessionKey(task.engine, task.sessionId, task.workspace);
  const returning = useLocalTasks((state) => state.returning[task.id] === true);
  useLayoutEffect(() => {
    inputRegion.current?.toggleAttribute("inert", returning);
  }, [returning, task.controller]);

  const changeControl = useCallback(async (takeOver: boolean) => {
    if (!takeOver && !canReturnTaskNow(task)) return;
    setChanging(true);
    setError(false);
    if (takeOver) focusAfterClaim.current = true;
    try {
      const updated = await updateLocalTask(task, takeOver);
      if (takeOver) noteLocalTaskInput(updated);
    } catch {
      focusAfterClaim.current = false;
      setError(true);
      void refreshLocalTasks().catch(() => {});
    } finally {
      setChanging(false);
    }
  }, [task]);

  useLayoutEffect(() => {
    if (task.controller !== "human" || !focusAfterClaim.current) return;
    focusAfterClaim.current = false;
    if (!wrapper.current?.isConnected || (document.activeElement !== document.body &&
      document.activeElement && !wrapper.current.contains(document.activeElement))) return;
    focusComposer();
  }, [task.controller, focusComposer]);

  const canReturn = mayReturnTask(task, draft, hasAttachments, composing, submitting);
  useEffect(() => () => queueMicrotask(() => scheduleLocalTaskReturn(key)), [key]);

  return (
    <div ref={wrapper} className="shrink-0" data-local-task={task.id}
      onFocusCapture={() => noteLocalTaskInput(task)}
      onBlurCapture={(event) => {
        if (event.relatedTarget instanceof Node && event.currentTarget.contains(event.relatedTarget)) return;
        queueMicrotask(() => scheduleLocalTaskReturn(key));
      }}
      onKeyDownCapture={() => noteLocalTaskInput(task)}
      onCompositionStartCapture={(event) => {
        setComposing(true);
        noteLocalTaskInput(task, event.target instanceof HTMLElement ? event.target : event.currentTarget);
      }}
      onCompositionEndCapture={() => { setComposing(false); noteLocalTaskInput(task, null); }}
    >
      <div className="mx-auto flex max-w-3xl flex-wrap items-center justify-between gap-2 px-4 py-2 text-caption-1 text-text-secondary">
        <span role="status">{returning ? t("localTasks.returning") : task.controller === "bot"
          ? t(task.status === "waiting" ? "localTasks.waiting" : "localTasks.botControls")
          : t(task.runOwner === "bot" ? "localTasks.waitingForTurn" : "localTasks.humanControls")}</span>
        {task.controller === "bot" ? (
          <button type="button" onClick={() => void changeControl(true)} disabled={changing}
            className="rounded-lg bg-accent-500 px-3 py-1.5 text-text-white disabled:opacity-50">
            {t("localTasks.takeOver")}
          </button>
        ) : (
          <button type="button" onClick={() => void changeControl(false)} disabled={returning || changing || !canReturn}
            className="rounded-lg px-2 py-1 text-text-secondary hover:bg-background-secondary-hover disabled:opacity-50">
            {t("localTasks.returnToBot")}
          </button>
        )}
        {error && <span role="alert">{t("localTasks.controlFailed")}</span>}
      </div>
      {task.controller === "human" && <div ref={inputRegion}>{children}</div>}
    </div>
  );
}
