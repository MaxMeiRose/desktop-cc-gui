import { act, useEffect } from "react";
import { createRoot, type Root } from "react-dom/client";
import { Link, MemoryRouter, Route, Routes } from "react-router-dom";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

const mocks = vi.hoisted(() => ({
  cliVersionStatus: vi.fn(),
  cliUpdatePlan: vi.fn(),
  cliUpdate: vi.fn(),
  listenCliUpdateProgress: vi.fn(),
}));
const terminalMocks = vi.hoisted(() => ({
  launchCliInstallInTerminal: vi.fn(),
  terminalBacklog: vi.fn(),
  hasTerminalSession: vi.fn(),
}));
vi.mock("@/lib/ipc", () => ({ ipc: mocks }));
vi.mock("@/lib/platform", () => ({ isWeb: false }));
vi.mock("@/lib/events", () => ({
  listenCliUpdateProgress: mocks.listenCliUpdateProgress,
}));
vi.mock("./cliInstallTerminal", () => ({
  launchCliInstallInTerminal: terminalMocks.launchCliInstallInTerminal,
}));
vi.mock("@/features/terminal/sessions", () => ({
  terminalBacklog: terminalMocks.terminalBacklog,
  hasTerminalSession: terminalMocks.hasTerminalSession,
}));

import i18n from "@/lib/i18n";
import type { CliUpdatePlan, CliVersionStatus } from "@/lib/ipc";
import type { CliUpdateProgress } from "@/lib/events";
import { useCliUpdateState } from "./cli-update-state";
import { CliUpdateDialogHost, CliUpdateTaskDock } from "./CliUpdateTaskHost";
import { CLI_CONFIG_CHANGED_EVENT, type EngineId } from "./providers";
import { useCliUpdateFlow, type CliUpdateFlow } from "./useCliUpdateFlow";

// React 18's act() requires this flag to be set by the test environment.
declare global {
  // eslint-disable-next-line no-var
  var IS_REACT_ACT_ENVIRONMENT: boolean;
}
globalThis.IS_REACT_ACT_ENVIRONMENT = true;

function versionStatus(engine: EngineId): CliVersionStatus {
  return {
    engine,
    installed: true,
    localVersion: "1.0.0",
    latestVersion: "1.1.0",
    updateAvailable: true,
    updateKind: "npm",
  };
}

function plan(engine: EngineId): CliUpdatePlan {
  return {
    engine,
    action: "update",
    kind: "npm",
    command: ["npm", "install", "-g", "pkg@latest"],
    manualCommand: "npm install -g pkg@latest",
    terminalCommand: null,
    canRun: true,
    blockers: [],
    platform: "macos",
  };
}

/** Renders the hook and captures its latest value. */
function Probe({ engine, capture }: { engine: EngineId; capture: (v: CliUpdateFlow) => void }) {
  const value = useCliUpdateFlow(engine);
  useEffect(() => {
    capture(value);
  });
  return null;
}

function InstallButton() {
  const flow = useCliUpdateFlow("pi");
  return <button onClick={() => void flow.begin()}>Open CLI installation</button>;
}

function buttonNamed(label: string): HTMLButtonElement {
  const button = [...document.querySelectorAll("button")].find((candidate) => (
    candidate.getAttribute("aria-label") === label || candidate.textContent === label
  ));
  if (!button) throw new Error(`Missing button: ${label}`);
  return button;
}

describe("useCliUpdateFlow", () => {
  let container: HTMLDivElement;
  let root: Root | null;
  let latest: CliUpdateFlow;
  const capture = (v: CliUpdateFlow) => {
    latest = v;
  };
  /** The progress listener registered while a run is active. */
  let progressListener: ((events: CliUpdateProgress[]) => void) | null;

  beforeEach(() => {
    useCliUpdateState.setState({ tasks: {}, dialog: null });
    for (const mock of Object.values(mocks)) mock.mockReset();
    for (const mock of Object.values(terminalMocks)) mock.mockReset();
    terminalMocks.terminalBacklog.mockReturnValue("");
    terminalMocks.hasTerminalSession.mockReturnValue(true);
    mocks.listenCliUpdateProgress.mockImplementation(
      (cb: (events: CliUpdateProgress[]) => void) => {
        progressListener = cb;
        return Promise.resolve(() => {});
      },
    );
    progressListener = null;
    container = document.createElement("div");
    document.body.appendChild(container);
    root = null;
  });

  afterEach(async () => {
    if (root) {
      const current = root;
      await act(async () => current.unmount());
    }
    container.remove();
    vi.useRealTimers();
  });

  async function render(engine: EngineId) {
    mocks.cliVersionStatus.mockResolvedValue(versionStatus(engine));
    const nextRoot = createRoot(container);
    root = nextRoot;
    await act(async () => {
      nextRoot.render(<Probe engine={engine} capture={capture} />);
    });
  }

  it("begin fetches the execution plan and waits for confirmation", async () => {
    mocks.cliUpdatePlan.mockResolvedValue(plan("kimi"));
    await render("kimi");
    expect(latest.state.status).toBe("idle");

    await act(async () => {
      await latest.begin();
    });
    expect(latest.state.status).toBe("ready");
    expect(latest.state.plan?.command).toEqual(["npm", "install", "-g", "pkg@latest"]);
    // No run yet: no runId, no listener, no invoke.
    expect(mocks.cliUpdate).not.toHaveBeenCalled();
    expect(mocks.listenCliUpdateProgress).not.toHaveBeenCalled();
  });

  it("confirm streams only the current run's lines, then finishes done", async () => {
    mocks.cliUpdatePlan.mockResolvedValue(plan("pi"));
    const run = Promise.withResolvers<{ ok: boolean; version: string | null }>();
    mocks.cliUpdate.mockReturnValue(run.promise);
    await render("pi");
    await act(async () => {
      await latest.begin();
    });

    await act(async () => {
      void latest.confirm();
    });
    expect(latest.state.status).toBe("running");
    expect(mocks.cliUpdate).toHaveBeenCalledTimes(1);
    const runId = mocks.cliUpdate.mock.calls[0][1] as string;
    expect(progressListener).not.toBeNull();

    await act(async () => {
      progressListener?.([
        { runId: "someone-else", engine: "pi", phase: "stdout", line: "foreign", exitOk: null },
        { runId, engine: "omp", phase: "stdout", line: "wrong engine", exitOk: null },
        { runId, engine: "pi", phase: "stdout", line: "downloading", exitOk: null },
        { runId, engine: "pi", phase: "stderr", line: "warn: deprecated", exitOk: null },
        { runId, engine: "pi", phase: "finished", line: null, exitOk: true },
      ]);
    });
    expect(latest.state.logs).toEqual([
      { stream: "stdout", text: "downloading" },
      { stream: "stderr", text: "warn: deprecated" },
    ]);
    // The finished event alone doesn't close the run — the invoke result does.
    expect(latest.state.status).toBe("running");

    await act(async () => {
      run.resolve({ ok: true, version: "1.1.0" });
      await run.promise;
    });
    expect(latest.state.status).toBe("done");
    // Success re-probes the version through the shared store.
    expect(mocks.cliVersionStatus).toHaveBeenCalledExactlyOnceWith("pi");
  });

  it("a failed run surfaces the error and offers retry", async () => {
    mocks.cliUpdatePlan.mockResolvedValue(plan("omp"));
    mocks.cliUpdate.mockRejectedValue(new Error("npm boom"));
    await render("omp");
    await act(async () => {
      await latest.begin();
    });

    await act(async () => {
      await latest.confirm();
    });
    expect(latest.state.status).toBe("error");
    expect(latest.state.error).toBe("npm boom");
    // The plan stays so retry can re-run without re-planning.
    expect(latest.state.plan).not.toBeNull();
  });

  it("close minimizes an active run and dismisses it after completion", async () => {
    mocks.cliUpdatePlan.mockResolvedValue(plan("claude"));
    const run = Promise.withResolvers<{ ok: boolean; version: string | null }>();
    mocks.cliUpdate.mockReturnValue(run.promise);
    await render("claude");
    await act(async () => {
      await latest.begin();
    });
    await act(async () => {
      void latest.confirm();
    });

    await act(async () => {
      latest.close();
    });
    expect(latest.state.status).toBe("running");
    expect(useCliUpdateState.getState().dialog).toBeNull();

    await act(async () => {
      run.resolve({ ok: true, version: "1.1.0" });
      await run.promise;
    });
    await act(async () => {
      latest.close();
    });
    expect(latest.state.status).toBe("idle");
  });

  it.each([[0, "done"], [17, "error"]] as const)("tracks a minimized terminal installer through exit code %i", async (exitCode, finalStatus) => {
    vi.useFakeTimers();
    const line = 'curl -fsSL https://claude.ai/install.sh | bash; echo "__CCGUI_CLI_DONE__$?"';
    mocks.cliUpdatePlan.mockResolvedValue({ ...plan("codex"), kind: "native", command: [line], terminalCommand: line });
    terminalMocks.launchCliInstallInTerminal.mockResolvedValue({
      ok: true, terminalId: "tab-1", workspacePath: "/project",
    });
    await render("codex");
    await act(async () => {
      await latest.begin();
    });

    await act(async () => {
      await latest.confirm();
    });
    expect(terminalMocks.launchCliInstallInTerminal).toHaveBeenCalledWith(line);
    expect(mocks.cliUpdate).not.toHaveBeenCalled();
    expect(mocks.listenCliUpdateProgress).not.toHaveBeenCalled();
    expect(latest.state.status).toBe("terminal");
    await act(async () => {
      latest.close();
    });
    expect(latest.state.status).toBe("terminal");
    expect(useCliUpdateState.getState().dialog).toBeNull();

    terminalMocks.terminalBacklog.mockReturnValue("shell\r\n\x1b[32mDownloading CLI\x1b[0m\r\n");
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    expect(latest.state.terminalLine).toBe("Downloading CLI");
    expect(latest.state.terminal).toEqual({ terminalId: "tab-1", workspacePath: "/project" });

    terminalMocks.terminalBacklog.mockReturnValue(`\r\n__CCGUI_CLI_DONE__${exitCode}\r\n`);
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    expect(latest.state.status).toBe(finalStatus);
    expect(useCliUpdateState.getState().dialog).toBeNull();
    expect(latest.state.error).toBe(exitCode === 0 ? null : i18n.t("settings.cliUpdateTerminalFailed"));
    expect(mocks.cliVersionStatus).toHaveBeenCalledExactlyOnceWith("codex");
  });

  it("a second click while the terminal opens does not start a second install", async () => {
    vi.useFakeTimers();
    const line = 'curl -fsSL https://x/install.sh | bash; echo "__CCGUI_CLI_DONE__$?"';
    mocks.cliUpdatePlan.mockResolvedValue({ ...plan("omp"), kind: "native", command: [line], terminalCommand: line });
    const opening = Promise.withResolvers<{ ok: true; terminalId: string; workspacePath: string }>();
    terminalMocks.launchCliInstallInTerminal.mockReset().mockReturnValue(opening.promise);
    await render("omp");
    await act(async () => {
      await latest.begin();
    });

    await act(async () => {
      void latest.confirm();
    });
    expect(latest.state.status).toBe("launching");
    await act(async () => {
      void latest.confirm();
    });
    expect(terminalMocks.launchCliInstallInTerminal).toHaveBeenCalledTimes(1);

    await act(async () => {
      opening.resolve({ ok: true, terminalId: "tab-omp", workspacePath: "/project" });
    });
    expect(latest.state.status).toBe("terminal");

    terminalMocks.hasTerminalSession.mockReturnValue(false);
    await act(async () => { await vi.advanceTimersByTimeAsync(1000); });
    expect(latest.state.status).toBe("error");
    expect(latest.state.error).toBe(i18n.t("settings.cliUpdateTerminalClosed"));
  });

  it("closing while the terminal opens does not bring the dialog back", async () => {
    const line = 'curl -fsSL https://x/install.sh | bash; echo "__CCGUI_CLI_DONE__$?"';
    mocks.cliUpdatePlan.mockResolvedValue({ ...plan("opencode"), kind: "native", command: [line], terminalCommand: line });
    const opening = Promise.withResolvers<{ ok: false; reason: "terminal-unavailable" }>();
    terminalMocks.launchCliInstallInTerminal.mockReset().mockReturnValue(opening.promise);
    await render("opencode");
    await act(async () => {
      await latest.begin();
    });
    await act(async () => {
      void latest.confirm();
    });
    await act(async () => {
      latest.close();
    });
    expect(latest.state.status).toBe("launching");
    expect(useCliUpdateState.getState().dialog).toBeNull();

    await act(async () => {
      opening.resolve({ ok: false, reason: "terminal-unavailable" });
    });
    expect(latest.state.status).toBe("error");
    expect(latest.state.notice).toBe("terminal-unavailable");
    expect(useCliUpdateState.getState().dialog).toBeNull();
  });

  it("explains a missing workspace instead of running anything", async () => {
    const line = "irm https://claude.ai/install.ps1 | iex";
    mocks.cliUpdatePlan.mockResolvedValue({ ...plan("claude"), kind: "native", command: [line], terminalCommand: line });
    terminalMocks.launchCliInstallInTerminal
      .mockReset()
      .mockResolvedValue({ ok: false, reason: "no-workspace" });
    await render("claude");
    await act(async () => {
      await latest.begin();
    });

    await act(async () => {
      await latest.confirm();
    });
    expect(latest.state.status).toBe("error");
    expect(latest.state.notice).toBe("no-workspace");
    expect(mocks.cliUpdate).not.toHaveBeenCalled();
    // The plan stays so the user can retry after opening a project.
    expect(latest.state.plan?.terminalCommand).toBe(line);
  });

  it.each([true, false])("keeps a minimized npm run live after leaving Settings (success: %s)", async (success) => {
    mocks.cliUpdatePlan.mockResolvedValue(plan("pi"));
    mocks.cliVersionStatus.mockResolvedValue(versionStatus("pi"));
    const run = Promise.withResolvers<{ ok: boolean; version: string | null }>();
    mocks.cliUpdate.mockReturnValue(run.promise);
    const appRoot = createRoot(container);
    root = appRoot;
    await act(async () => {
      appRoot.render(
        <MemoryRouter initialEntries={["/settings"]}>
          <Routes>
            <Route path="/settings" element={<><InstallButton /><Link to="/">Go to chat</Link></>} />
            <Route path="/" element={<p>Chat workspace</p>} />
          </Routes>
          <CliUpdateTaskDock />
          <CliUpdateDialogHost />
        </MemoryRouter>,
      );
    });

    await act(async () => { buttonNamed("Open CLI installation").click(); });
    await act(async () => { buttonNamed(i18n.t("settings.cliUpdateConfirm")).click(); });
    await act(async () => { buttonNamed(i18n.t("settings.cliUpdateMinimize")).click(); });
    expect(document.querySelector('[role="dialog"]')).toBeNull();
    expect(container.querySelector('[role="status"]')?.textContent).toBe(i18n.t("settings.cliUpdateRunning"));
    const chatLink = container.querySelector("a");
    expect(chatLink?.closest('[aria-hidden="true"]')).toBeNull();
    await act(async () => { chatLink?.click(); });
    expect(container.textContent).toContain("Chat workspace");
    expect(container.textContent).not.toContain("Open CLI installation");

    const runId = mocks.cliUpdate.mock.calls[0][1] as string;
    await act(async () => {
      progressListener?.([{ runId, engine: "pi", phase: "stdout", line: "install step 2", exitOk: null }]);
    });
    expect(container.textContent).toContain("install step 2");
    const engine = i18n.t("settings.engines.pi");
    const restore = i18n.t("settings.cliUpdateRestore", { engine });
    await act(async () => { buttonNamed(restore).click(); });
    expect(document.querySelector('[role="dialog"] pre.max-h-56')?.textContent).toContain("install step 2");
    expect(mocks.cliUpdate).toHaveBeenCalledTimes(1);
    await act(async () => { buttonNamed(i18n.t("settings.cliUpdateMinimize")).click(); });

    const refreshAvailableEngines = vi.fn();
    window.addEventListener(CLI_CONFIG_CHANGED_EVENT, refreshAvailableEngines);
    try {
      await act(async () => { run.resolve({ ok: success, version: success ? "1.1.0" : null }); });
      expect(refreshAvailableEngines).toHaveBeenCalledTimes(success ? 1 : 0);
    } finally {
      window.removeEventListener(CLI_CONFIG_CHANGED_EVENT, refreshAvailableEngines);
    }
    const outcome = success ? "settings.cliUpdateSucceeded" : "settings.cliUpdateTaskFailed";
    expect(container.querySelector('[role="status"]')?.textContent).toBe(i18n.t(outcome));
    expect(document.querySelector('[role="dialog"]')).toBeNull();
    await act(async () => { buttonNamed(i18n.t("settings.cliUpdateDismissTask", { engine })).click(); });
    expect(container.querySelector('[role="status"]')).toBeNull();
  });
});
