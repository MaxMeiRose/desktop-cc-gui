import { create } from "zustand";
import { useShallow } from "zustand/react/shallow";
import type { CliUpdatePlan } from "@/lib/ipc";
import type { CliInstallTerminalTarget } from "./cliInstallTerminal";
import type { EngineId } from "./providers";

export type CliUpdateFlowStatus =
  | "idle"
  | "planning"
  | "ready"
  | "launching"
  | "running"
  | "terminal"
  | "done"
  | "error";

export type CliUpdateNotice = "no-workspace" | "terminal-unavailable";

export interface CliUpdateLogLine {
  stream: "stdout" | "stderr";
  text: string;
}

export interface CliUpdateFlowState {
  status: CliUpdateFlowStatus;
  plan: CliUpdatePlan | null;
  error: string | null;
  notice: CliUpdateNotice | null;
  runId: string | null;
  logs: CliUpdateLogLine[];
  terminal?: CliInstallTerminalTarget;
  terminalLine?: string;
}

interface CliUpdateState {
  tasks: Partial<Record<string, CliUpdateFlowState>>;
  dialog: EngineId | null;
}

export const useCliUpdateState = create<CliUpdateState>(() => ({ tasks: {}, dialog: null }));

export function isCliUpdateActive(status?: CliUpdateFlowStatus): boolean {
  return status === "launching" || status === "running" || status === "terminal";
}

export function useCliUpdating(engine?: string): boolean {
  return useCliUpdateState((state) => engine !== undefined && isCliUpdateActive(state.tasks[engine]?.status));
}

export function useUpdatingCliIds(): readonly string[] {
  return useCliUpdateState(useShallow((state) => Object.keys(state.tasks)
    .filter((engine) => isCliUpdateActive(state.tasks[engine]?.status))));
}
