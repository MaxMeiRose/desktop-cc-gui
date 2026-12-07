import { act } from "react";
import { createRoot } from "react-dom/client";
import { expect, it, vi } from "vitest";
import i18n from "@/lib/i18n";
import type { LocalTask } from "@/lib/ipc";
import { TasksSidebar } from "./TasksSidebar";
import { useLocalTasks } from "./store";

const mocks = vi.hoisted(() => ({
  localTaskStopPending: vi.fn<(taskId: string, runId: string) => Promise<LocalTask>>(),
  localTasksList: vi.fn<() => Promise<LocalTask[]>>(),
}));
vi.mock("@/lib/ipc", () => ({ ipc: mocks }));
vi.mock("@/lib/transport", () => ({ isWeb: false, listen: async () => () => {} }));

it("stops an unbound Bot run from the sidebar without selecting or changing another session", async () => {
  const pending: LocalTask = {
    id: "pending-task", engine: "codex", providerId: "local", model: null, reportedModel: null,
    workspace: "C:\\test", title: "Pending Bot task", sessionId: null, controller: "bot", revision: 0,
    status: "starting", runId: "local-task-pending", runOwner: "bot", updatedAt: 1,
  };
  const existing: LocalTask = {
    ...pending, id: "existing-task", title: "Existing conversation", sessionId: "native-session",
    controller: "human", status: "ready", runId: null, runOwner: null,
  };
  const stopped: LocalTask = { ...pending, status: "interrupted", runId: null, runOwner: null };
  mocks.localTaskStopPending.mockResolvedValue(stopped);
  mocks.localTasksList.mockResolvedValue([stopped, existing]);
  const previous = useLocalTasks.getState();
  useLocalTasks.setState({ tasks: [pending, existing] });

  vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
  const container = document.createElement("div");
  const root = createRoot(container);
  document.body.append(container);
  const onSelect = vi.fn();
  const stop = () => [...container.querySelectorAll("button")].find((button) => button.textContent === i18n.t("localTasks.stopPending"));
  try {
    await act(async () => root.render(<TasksSidebar onSelect={onSelect} />));
    expect(container.querySelector<HTMLButtonElement>('button[title^="Pending Bot task"]')?.disabled).toBe(true);
    expect(stop()?.disabled).toBe(false);
    await act(async () => stop()!.click());
    expect(mocks.localTaskStopPending).toHaveBeenCalledExactlyOnceWith(pending.id, pending.runId);
    expect(stop()).toBeUndefined();
    expect(useLocalTasks.getState().tasks).toEqual([stopped, existing]);
    expect(onSelect).not.toHaveBeenCalled();
    await act(async () => container.querySelector<HTMLButtonElement>('button[title^="Existing conversation"]')!.click());
    expect(onSelect).toHaveBeenCalledExactlyOnceWith(existing);
  } finally {
    act(() => root.unmount());
    container.remove();
    useLocalTasks.setState(previous);
    vi.unstubAllGlobals();
  }
});
