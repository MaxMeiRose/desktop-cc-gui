import { useTranslation } from "react-i18next";
import { useShallow } from "zustand/react/shallow";
import Check from "lucide-react/dist/esm/icons/check";
import CircleAlert from "lucide-react/dist/esm/icons/circle-alert";
import LoaderCircle from "lucide-react/dist/esm/icons/loader-circle";
import X from "lucide-react/dist/esm/icons/x";
import { isWeb } from "@/lib/platform";
import { CliUpdateDialog } from "./CliUpdateDialog";
import { isCliUpdateActive, useCliUpdateState, type CliUpdateFlowStatus } from "./cli-update-state";
import { ENGINE_IDS, type EngineId } from "./providers";
import { closeCliUpdate, restoreCliUpdate, useCliUpdateFlow } from "./useCliUpdateFlow";

function TaskDialog({ engine }: { engine: EngineId }) {
  const flow = useCliUpdateFlow(engine);
  return <CliUpdateDialog engine={engine} flow={flow} />;
}

export function CliUpdateDialogHost() {
  const engine = useCliUpdateState((state) => state.dialog);
  return !isWeb && engine ? <TaskDialog key={engine} engine={engine} /> : null;
}

const TASK_LABELS: Partial<Record<CliUpdateFlowStatus, string>> = {
  launching: "settings.cliUpdateLaunchingTerminal",
  running: "settings.cliUpdateRunning",
  terminal: "settings.cliUpdateTerminalRunning",
  done: "settings.cliUpdateSucceeded",
  error: "settings.cliUpdateTaskFailed",
};

function TaskCard({ engine }: { engine: EngineId }) {
  const { t } = useTranslation();
  const task = useCliUpdateState((state) => state.tasks[engine]);
  if (!task) return null;
  const label = t(`settings.engines.${engine}`);
  const status = t(TASK_LABELS[task.status] ?? "settings.cliUpdateRunning");
  const active = isCliUpdateActive(task.status);
  const excerpt = task.error || task.terminalLine || task.logs.at(-1)?.text;
  return (
    <li className="pointer-events-auto flex min-w-0 items-stretch rounded-xl border border-separator-border bg-background-primary-default shadow-lg">
      <button
        type="button"
        aria-label={t("settings.cliUpdateRestore", { engine: label })}
        onClick={() => restoreCliUpdate(engine)}
        className="flex min-w-0 flex-1 items-start gap-2 rounded-xl p-2.5 text-left hover:bg-background-secondary-hover focus-visible:outline-2 focus-visible:outline-border-focus-ring"
      >
        {active ? (
          <LoaderCircle className="mt-0.5 size-4 shrink-0 animate-spin motion-reduce:animate-none text-text-brand-primary" aria-hidden />
        ) : task.status === "done" ? (
          <Check className="mt-0.5 size-4 shrink-0 text-state-success-text" aria-hidden />
        ) : (
          <CircleAlert className="mt-0.5 size-4 shrink-0 text-text-error-primary" aria-hidden />
        )}
        <span className="min-w-0 flex-1">
          <span className="block truncate text-body-2-medium text-text-primary">{label}</span>
          <span role="status" className="block text-caption-1-regular text-text-secondary">{status}</span>
          {excerpt ? <span title={excerpt} className="block truncate text-caption-1-regular text-text-tertiary">{excerpt}</span> : null}
        </span>
      </button>
      {!active ? (
        <button
          type="button"
          aria-label={t("settings.cliUpdateDismissTask", { engine: label })}
          onClick={() => closeCliUpdate(engine)}
          className="m-1.5 flex size-7 shrink-0 items-center justify-center rounded-lg text-foreground-icon-secondary hover:bg-background-secondary-hover focus-visible:outline-2 focus-visible:outline-border-focus-ring"
        >
          <X className="size-4" aria-hidden />
        </button>
      ) : null}
    </li>
  );
}

export function CliUpdateTaskDock() {
  const { t } = useTranslation();
  const engines = useCliUpdateState(useShallow((state) => ENGINE_IDS.filter((engine) => (
    engine !== state.dialog && state.tasks[engine]?.runId != null
  ))));
  if (isWeb || engines.length === 0) return null;
  return (
    <ul aria-label={t("settings.cliUpdateBackgroundTasks")} className="pointer-events-auto flex max-h-[40vh] w-full flex-col gap-2 overflow-y-auto overscroll-contain p-1">
      {engines.map((engine) => <TaskCard key={engine} engine={engine} />)}
    </ul>
  );
}
