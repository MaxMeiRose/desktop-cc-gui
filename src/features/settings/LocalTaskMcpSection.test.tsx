import { act } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import i18n from "@/lib/i18n";
import type { LocalTaskMcpConfig, LocalTaskMcpPolicy, LocalTaskMcpSettings, Workspace } from "@/lib/ipc";
import { LocalTaskMcpSection } from "./LocalTaskMcpSection";

type HttpClient = { id: string; label: string; fingerprint: string };
type HttpSettings = {
  enabled: boolean;
  port: number;
  running: boolean;
  clients: HttpClient[];
  error: string | null;
};

const mocks = vi.hoisted(() => ({
  ipc: {
    listWorkspaces: vi.fn<() => Promise<Workspace[]>>(),
    localTasksMcpSettings: vi.fn<() => Promise<LocalTaskMcpSettings>>(),
    localTasksMcpSave: vi.fn<(policy: LocalTaskMcpPolicy) => Promise<void>>(),
    localTasksMcpRotate: vi.fn<() => Promise<LocalTaskMcpConfig>>(),
    localTasksMcpTest: vi.fn<(token: string) => Promise<void>>(),
    localTasksMcpDisable: vi.fn<() => Promise<void>>(),
    localTasksHttpSettings: vi.fn<() => Promise<HttpSettings>>(),
    localTasksHttpSet: vi.fn<(enabled: boolean, port: number) => Promise<HttpSettings>>(),
    localTasksHttpIssue: vi.fn<(label: string, replaceId?: string) => Promise<{ client: HttpClient; token: string }>>(),
    localTasksHttpRevoke: vi.fn<(id: string) => Promise<void>>(),
    localTasksHttpTest: vi.fn<(token: string) => Promise<void>>(),
    localTasksExportSkill: vi.fn<() => Promise<string | null>>(),
  },
  copyText: vi.fn<(text: string) => Promise<boolean>>(),
}));

vi.mock("@/lib/ipc", async (importOriginal) => ({
  LOCAL_TASK_ENGINES: (await importOriginal<typeof import("@/lib/ipc")>()).LOCAL_TASK_ENGINES,
  ipc: mocks.ipc,
}));
vi.mock("@/lib/transport", () => ({
  isWeb: false,
  listen: async () => () => {},
}));
vi.mock("@/lib/clipboard", () => ({ copyText: mocks.copyText }));

const WORKSPACES: Workspace[] = ["alpha", "beta", "unavailable"].map((id) => ({
  id,
  name: `Workspace ${id}`,
  path: `C:\\vitest\\${id}`,
  lastOpenedAt: null,
  sortOrder: null,
  groupId: null,
}));

const POLICY: LocalTaskMcpPolicy = {
  allWorkspaces: false,
  workspaceIds: ["alpha", "beta"],
  engines: {
    claude: { __local_settings_json__: [] },
    codex: { __local_settings_json__: [], "codex-test": ["model-alpha", "model-beta"] },
  },
};

const HELPER = "C:\\vitest\\ccgui-task-mcp.exe";
const SETTINGS: LocalTaskMcpSettings = {
  policy: POLICY,
  fingerprint: null,
  address: "test-pipe-address",
  pipeId: "vitest-pipe",
  helper: HELPER,
  serviceError: null,
  channels: { codex: [{ id: "codex-test", name: "Test Codex channel" }] },
  workspaceIds: ["alpha", "beta"],
};

const HTTP_SETTINGS: HttpSettings = {
  enabled: true,
  port: 43123,
  running: true,
  clients: [],
  error: null,
};

describe("LocalTaskMcpSection", () => {
  let container: HTMLDivElement;
  let root: Root;

  beforeEach(() => {
    vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
    vi.stubGlobal("ResizeObserver", class {
      observe() {}
      disconnect() {}
    });
    mocks.ipc.listWorkspaces.mockReset().mockResolvedValue(WORKSPACES);
    mocks.ipc.localTasksMcpSettings.mockReset().mockResolvedValue(SETTINGS);
    mocks.ipc.localTasksMcpSave.mockReset().mockResolvedValue(undefined);
    mocks.ipc.localTasksMcpRotate.mockReset();
    mocks.ipc.localTasksMcpTest.mockReset().mockResolvedValue(undefined);
    mocks.ipc.localTasksMcpDisable.mockReset();
    mocks.ipc.localTasksHttpSettings.mockReset().mockResolvedValue(HTTP_SETTINGS);
    mocks.ipc.localTasksHttpSet.mockReset().mockResolvedValue(HTTP_SETTINGS);
    mocks.ipc.localTasksHttpIssue.mockReset();
    mocks.ipc.localTasksHttpRevoke.mockReset().mockResolvedValue(undefined);
    mocks.ipc.localTasksHttpTest.mockReset().mockResolvedValue(undefined);
    mocks.ipc.localTasksExportSkill.mockReset().mockResolvedValue(null);
    mocks.copyText.mockReset().mockResolvedValue(true);
    container = document.createElement("div");
    document.body.appendChild(container);
    root = createRoot(container);
  });

  afterEach(() => {
    act(() => root.unmount());
    container.remove();
    vi.unstubAllGlobals();
  });

  async function render() {
    await act(async () => root.render(<LocalTaskMcpSection />));
  }

  function findButton(label: string, scope: ParentNode = container) {
    return [...scope.querySelectorAll("button")].find((button) => button.textContent?.trim() === label);
  }

  function button(label: string, scope?: ParentNode) {
    const control = findButton(label, scope);
    if (!control) throw new Error(`Missing button: ${label}`);
    return control;
  }

  function scopeInput(label: string) {
    const control = [...container.querySelectorAll<HTMLInputElement>('input[type="radio"], input[type="checkbox"]')]
      .find((input) => input.labels?.[0]?.textContent?.trim().startsWith(label));
    if (!control) throw new Error(`Missing scope control: ${label}`);
    return control;
  }

  function dialog() {
    return document.body.querySelector<HTMLElement>('[role="dialog"]');
  }

  function tokenInput() {
    return container.querySelector<HTMLInputElement>(`input[aria-label="${i18n.t("localMcp.credential")}"]`);
  }

  function clientNameInput() {
    const label = i18n.t("localMcp.clientName");
    return [...document.body.querySelectorAll("input")].find((input) =>
      input.getAttribute("aria-label") === label || input.placeholder === label ||
      [...(input.labels ?? [])].some((element) => element.textContent?.trim() === label));
  }

  async function click(control: HTMLElement) {
    await act(async () => control.click());
  }

  async function fillInput(input: HTMLInputElement, value: string) {
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value")!.set!.call(input, value);
      input.dispatchEvent(new Event("input", { bubbles: true }));
    });
  }

  async function selectTab(tab: "stdioTab" | "permissionsTab") {
    await click(button(i18n.t(`localMcp.${tab}`)));
  }

  it("opens the HTTP tab by default", async () => {
    await render();

    expect(mocks.ipc.localTasksHttpSettings).toHaveBeenCalled();
    expect(findButton(i18n.t("localMcp.httpTab"))).toBeDefined();
    expect(findButton(i18n.t("localMcp.copyAddress"))).toBeDefined();
    expect(findButton(i18n.t("localMcp.copyTemplate"))).toBeDefined();
    expect(findButton(i18n.t("localMcp.generate"))).toBeUndefined();
  });

  it.each(["policy", "workspaces"])("keeps the HTTP stop and revoke controls usable when loading %s fails", async (failure) => {
    const client = { id: "existing", label: "Active Bot", fingerprint: "test-active" };
    mocks.ipc.localTasksHttpSettings.mockResolvedValue({ ...HTTP_SETTINGS, clients: [client] });
    mocks.ipc.localTasksHttpSet.mockResolvedValue({ ...HTTP_SETTINGS, enabled: false, running: false, clients: [client] });
    if (failure === "policy") mocks.ipc.localTasksMcpSettings.mockRejectedValueOnce(new Error("settings unavailable"));
    else mocks.ipc.listWorkspaces.mockRejectedValueOnce(new Error("workspaces unavailable"));
    await render();

    const port = container.querySelector<HTMLInputElement>('input[inputmode="numeric"]')!;
    await fillInput(port, "43124");
    expect(button(i18n.t("localMcp.httpApply")).disabled).toBe(failure === "policy");
    await fillInput(clientNameInput()!, "Another Bot");
    expect(button(i18n.t("localMcp.addClient")).disabled).toBe(failure === "policy");
    await fillInput(port, "bad");

    const stop = button(i18n.t("localMcp.httpStop"));
    expect(stop.disabled).toBe(false);
    await click(stop);
    expect(mocks.ipc.localTasksHttpSet).toHaveBeenCalledExactlyOnceWith(false, HTTP_SETTINGS.port);
    expect(container.textContent).toContain(i18n.t("localMcp.httpStoppedNotice"));
    await click(button(i18n.t("localMcp.revokeClient")));
    await click(button(i18n.t("common.confirm"), dialog()!));
    expect(mocks.ipc.localTasksHttpRevoke).toHaveBeenCalledExactlyOnceWith(client.id);
    expect(container.textContent).not.toContain(client.label);
    await click(button(i18n.t("localMcp.skillTab")));
    expect(findButton(i18n.t("localMcp.exportSkill"))).toBeDefined();
  });

  it("shows an HTTP credential area with recovery instructions for an existing client", async () => {
    const client = { id: "existing-bot", label: "Existing Bot", fingerprint: "test-existing" };
    mocks.ipc.localTasksHttpSettings.mockResolvedValue({ ...HTTP_SETTINGS, clients: [client] });
    await render();

    const credentials = container.querySelector(`[role="group"][aria-label="${i18n.t("localMcp.httpCredential")}"]`);
    expect(credentials?.textContent ?? "").toContain(i18n.t("localMcp.httpStoredTokenHelp"));
    expect(credentials?.textContent).toContain(client.label);
    expect(tokenInput()).toBeNull();
    expect(mocks.ipc.localTasksHttpIssue).not.toHaveBeenCalled();
  });

  it("shows HTTP authorization errors by the token input and tests a pasted Bearer value", async () => {
    mocks.ipc.localTasksHttpTest.mockRejectedValueOnce("TASK_UNAUTHORIZED");
    await render();

    const input = container.querySelector<HTMLInputElement>(`input[aria-label="${i18n.t("localMcp.testToken")}"]`)!;
    await fillInput(input, " Bearer invalid-test-token ");
    await click(button(i18n.t("localMcp.testConnection")));

    expect(mocks.ipc.localTasksHttpTest).toHaveBeenCalledExactlyOnceWith("invalid-test-token");
    expect(input.getAttribute("aria-invalid")).toBe("true");
    const feedback = document.getElementById(input.getAttribute("aria-describedby") ?? "");
    expect(feedback?.getAttribute("role")).toBe("alert");
    expect(feedback?.textContent).toBe(i18n.t("localMcp.httpAuthFailed"));
    expect(feedback?.closest('[role="group"]')?.contains(input)).toBe(true);
  });

  it("identifies a stdio placeholder and keeps setup errors beside its credential controls", async () => {
    mocks.ipc.localTasksMcpTest.mockRejectedValueOnce("TASK_UNAUTHORIZED");
    await render();
    await selectTab("stdioTab");

    const credentials = container.querySelector(`[role="group"][aria-label="${i18n.t("localMcp.credential")}"]`);
    expect(credentials?.textContent ?? "").toContain(i18n.t("localMcp.stdioTemplateHelp"));
    await click(button(i18n.t("localMcp.copyTemplate")));
    expect(mocks.copyText.mock.lastCall?.[0]).toContain("<CCGUI_TASK_TOKEN>");
    expect(mocks.ipc.localTasksMcpRotate).not.toHaveBeenCalled();

    const input = credentials?.querySelector<HTMLInputElement>(`input[aria-label="${i18n.t("localMcp.stdioTestToken")}"]`)!;
    await fillInput(input, "expired-stdio-token");
    await click(button(i18n.t("localMcp.testConnection")));

    expect(mocks.ipc.localTasksMcpTest).toHaveBeenCalledExactlyOnceWith("expired-stdio-token");
    expect(mocks.ipc.localTasksHttpTest).not.toHaveBeenCalled();
    const feedback = document.getElementById(input.getAttribute("aria-describedby") ?? "");
    expect(feedback?.getAttribute("role")).toBe("alert");
    expect(feedback?.textContent).toBe(i18n.t("localMcp.stdioAuthFailed"));
    expect(feedback?.closest('[role="group"]')?.contains(input)).toBe(true);
  });

  it("exports an HTTP Skill without generating or rotating a token", async () => {
    mocks.ipc.localTasksExportSkill.mockResolvedValue("D:\\test\\ccgui-tasks\\SKILL.md");
    await render();
    await click(button(i18n.t("localMcp.skillTab")));
    await click(button(i18n.t("localMcp.exportSkill")));
    expect(mocks.ipc.localTasksExportSkill).toHaveBeenCalledExactlyOnceWith(i18n.t("localMcp.skillFolder"));
    expect(container.textContent).toContain("D:\\test\\ccgui-tasks\\SKILL.md");
    await click(button(i18n.t("localMcp.copySkill")));
    expect(mocks.copyText.mock.lastCall?.[0]).toContain("name: ccgui-tasks");
    expect(mocks.ipc.localTasksHttpIssue).not.toHaveBeenCalled();
    expect(mocks.ipc.localTasksMcpRotate).not.toHaveBeenCalled();
  });

  it("copies the permanent HTTP template without issuing a key", async () => {
    await render();
    await click(button(i18n.t("localMcp.copyTemplate")));

    expect(mocks.copyText).toHaveBeenCalledTimes(1);
    expect(mocks.copyText.mock.lastCall?.[0]).toContain(`http://127.0.0.1:${HTTP_SETTINGS.port}`);
    expect(mocks.ipc.localTasksHttpIssue).not.toHaveBeenCalled();
    expect(mocks.ipc.localTasksMcpRotate).not.toHaveBeenCalled();
  });

  it("keeps each newly issued credential and copies Skill JSON independently of the chosen format", async () => {
    const first = { id: "first", label: "First Bot", fingerprint: "test-first" };
    const second = { id: "second", label: "Second Bot", fingerprint: "test-second" };
    const firstToken = "vitest-http-first";
    const secondToken = "vitest-http-second";
    mocks.ipc.localTasksHttpIssue
      .mockResolvedValueOnce({ client: first, token: firstToken })
      .mockResolvedValueOnce({ client: second, token: secondToken });
    await render();
    for (const client of [first, second]) {
      await fillInput(clientNameInput()!, client.label);
      await click(button(i18n.t("localMcp.addClient")));
    }
    expect(tokenInput()?.value).toBe(secondToken);

    mocks.ipc.localTasksHttpSettings.mockResolvedValue({ ...HTTP_SETTINGS, clients: [first, second] });
    await selectTab("stdioTab");
    await click(button(i18n.t("localMcp.copyTemplate")));
    expect(JSON.parse(mocks.copyText.mock.lastCall![0]).mcpServers["ccgui-tasks"].command).toBe(HELPER);
    await click(button(i18n.t("localMcp.httpTab")));
    await click(button(i18n.t("localMcp.selectClientToken")));
    expect(tokenInput()?.value).toBe(firstToken);
    expect(tokenInput()?.type).toBe("password");

    const format = container.querySelector<HTMLSelectElement>(`select[aria-label="${i18n.t("localMcp.configFormat")}"]`)!;
    await act(async () => {
      format.value = "codex";
      format.dispatchEvent(new Event("change", { bubbles: true }));
    });
    await click(button(i18n.t("localMcp.copyConfig")));
    expect(mocks.copyText.mock.lastCall?.[0]).toContain("[mcp_servers.ccgui-tasks-http]");
    await click(button(i18n.t("localMcp.copySkillJson")));
    expect(JSON.parse(mocks.copyText.mock.lastCall![0])).toEqual({
      mcpServers: { "ccgui-tasks": {
        type: "http", url: `http://127.0.0.1:${HTTP_SETTINGS.port}/mcp`,
        headers: { Authorization: `Bearer ${firstToken}` },
      } },
    });

    await click(button(i18n.t("localMcp.revokeClient")));
    await click(button(i18n.t("common.confirm"), dialog()!));
    expect(mocks.ipc.localTasksHttpRevoke).toHaveBeenCalledExactlyOnceWith(first.id);
    expect(tokenInput()?.value).toBe(secondToken);
    expect(tokenInput()?.type).toBe("password");
  });

  it("keeps a successful stdio token generation when refreshing status fails", async () => {
    mocks.ipc.localTasksMcpSettings.mockResolvedValueOnce(SETTINGS).mockRejectedValue(new Error("unavailable"));
    const config: LocalTaskMcpConfig = { mcpServers: { "ccgui-tasks": { command: HELPER,
      env: { CCGUI_TASK_PIPE_ID: "vitest-pipe", CCGUI_TASK_TOKEN: "vitest-generated" },
    } } };
    mocks.ipc.localTasksMcpRotate.mockResolvedValue(config);
    await render();
    await selectTab("stdioTab");
    await click(button(i18n.t("localMcp.generate")));
    await click(button(i18n.t("common.confirm"), dialog()!));

    expect(container.querySelector('[role="status"]')?.textContent).toBe(i18n.t("localMcp.generated"));
    expect(container.querySelector('[role="alert"]')?.textContent).toBe(i18n.t("localMcp.statusRefreshError"));
    expect(tokenInput()?.value).toBe("vitest-generated");
    await click(button(i18n.t("localMcp.copyConfig")));
    expect(mocks.copyText).toHaveBeenCalledExactlyOnceWith(JSON.stringify(config, null, 2));
  });

  it("issues a new Bot key without replacing an existing Bot or changing the permanent template", async () => {
    const existingClient = { id: "existing-bot", label: "Existing Bot", fingerprint: "test-existing" };
    const newClient = { id: "new-bot", label: "New Bot", fingerprint: "test-new" };
    const token = "vitest-new-bot-token";
    mocks.ipc.localTasksHttpSettings.mockResolvedValue({ ...HTTP_SETTINGS, clients: [existingClient] });
    mocks.ipc.localTasksHttpIssue.mockResolvedValue({ client: newClient, token });
    await render();
    expect(container.textContent).toContain(existingClient.label);

    const templateLabel = i18n.t("localMcp.copyTemplate");
    await click(button(templateLabel));
    const template = mocks.copyText.mock.lastCall?.[0];

    const addLabel = i18n.t("localMcp.addClient");
    if (!clientNameInput()) await click(button(addLabel));
    const name = clientNameInput();
    if (!name) throw new Error("Missing Bot name field");
    await fillInput(name, newClient.label);
    const nameDialog = name.closest('[role="dialog"]');
    await click(nameDialog
      ? findButton(addLabel, nameDialog) ?? button(i18n.t("common.confirm"), nameDialog)
      : button(addLabel));

    expect(mocks.ipc.localTasksHttpIssue).toHaveBeenCalledTimes(1);
    expect(mocks.ipc.localTasksHttpIssue.mock.calls[0]?.[0]).toBe(newClient.label);
    expect(mocks.ipc.localTasksHttpIssue.mock.calls[0]?.[1]).toBeUndefined();
    expect(mocks.ipc.localTasksHttpRevoke).not.toHaveBeenCalled();
    expect(mocks.ipc.localTasksMcpRotate).not.toHaveBeenCalled();
    expect(container.textContent).toContain(existingClient.label);

    const testInput = container.querySelector<HTMLInputElement>(`input[aria-label="${i18n.t("localMcp.testToken")}"]`)!;
    await fillInput(testInput, "saved-other-bot-token");
    await click(button(i18n.t("localMcp.testConnection")));
    expect(mocks.ipc.localTasksHttpTest).toHaveBeenCalledExactlyOnceWith("saved-other-bot-token");
    expect(tokenInput()?.type).toBe("password");
    await click(button(i18n.t("localMcp.showKey")));
    expect(tokenInput()?.value).toBe(token);
    expect(tokenInput()?.type).toBe("text");
    await click(button(i18n.t("localMcp.copyKey")));
    expect(mocks.copyText.mock.lastCall?.[0]).toBe(token);
    await click(button(i18n.t("localMcp.copyConfig"), dialog() ?? container));
    expect(mocks.copyText.mock.lastCall?.[0]).toContain(token);
    await click(button(templateLabel));
    expect(mocks.copyText.mock.lastCall?.[0]).toBe(template);
    expect(mocks.copyText.mock.lastCall?.[0]).not.toContain(token);
    expect(mocks.ipc.localTasksHttpIssue).toHaveBeenCalledTimes(1);

    mocks.ipc.localTasksHttpSettings.mockResolvedValue({ ...HTTP_SETTINGS, clients: [existingClient, newClient] });
    await selectTab("stdioTab");
    await click(button(i18n.t("localMcp.httpTab")));
    expect(tokenInput()?.value).toBe(token);
    expect(tokenInput()?.type).toBe("password");

    await act(async () => root.render(null));
    await render();
    expect(tokenInput()).toBeNull();
    expect(container.textContent).toContain(i18n.t("localMcp.httpStoredTokenHelp"));
  });

  it("saves the selected workspaces, CLI channels, and normalized model IDs", async () => {
    mocks.ipc.localTasksMcpSettings.mockResolvedValueOnce({ ...SETTINGS, policy: null });
    await render();
    await selectTab("permissionsTab");

    const saveLabel = i18n.t("localMcp.save");
    const generateLabel = i18n.t("localMcp.generate");
    expect(button(saveLabel).disabled).toBe(true);
    await click(scopeInput(i18n.t("localMcp.selectedWorkspaces")));
    expect(container.textContent).not.toContain("Workspace unavailable");
    await click(scopeInput("Workspace alpha"));
    await click(scopeInput("Workspace beta"));
    await click(scopeInput("Claude Code"));
    await click(scopeInput("Codex CLI"));

    const channel = scopeInput("Test Codex channel");
    await click(channel);
    const models = channel.closest("label")?.parentElement?.querySelector("textarea");
    if (!models) throw new Error("Missing Codex channel model field");
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, "value")!.set!.call(
        models,
        " model-alpha \n\nmodel-beta\nmodel-alpha ",
      );
      models.dispatchEvent(new Event("input", { bubbles: true }));
    });

    await selectTab("stdioTab");
    expect(button(generateLabel).disabled).toBe(true);
    await selectTab("permissionsTab");
    await click(button(saveLabel));

    expect(mocks.ipc.localTasksMcpSave).toHaveBeenCalledExactlyOnceWith(POLICY);
    expect(mocks.ipc.localTasksMcpSettings).toHaveBeenCalledTimes(2);
    expect(container.querySelector('[role="status"]')?.textContent).toBe(i18n.t("localMcp.saved"));
    expect(button(saveLabel).disabled).toBe(true);
    await selectTab("stdioTab");
    expect(button(generateLabel).disabled).toBe(false);
  });

  it.each([
    { action: "generate", previous: null, fingerprint: "test-first", token: "vitest-generated-token" },
    { action: "rotate", previous: "test-old", fingerprint: "test-new", token: "vitest-rotated-token" },
  ] as const)("requires confirmation to $action a token and keeps it available only until reopening", async ({ action, previous, fingerprint, token }) => {
    const config: LocalTaskMcpConfig = {
      mcpServers: {
        "ccgui-tasks": {
          command: HELPER,
          env: { CCGUI_TASK_PIPE_ID: "vitest-pipe", CCGUI_TASK_TOKEN: token },
        },
      },
    };
    mocks.ipc.localTasksMcpSettings
      .mockResolvedValueOnce({ ...SETTINGS, fingerprint: previous })
      .mockResolvedValue({ ...SETTINGS, fingerprint });
    mocks.ipc.localTasksMcpRotate.mockResolvedValue(config);
    await render();
    await selectTab("stdioTab");

    const actionLabel = i18n.t(`localMcp.${action}`);
    const copyLabel = i18n.t("localMcp.copyConfig");
    const showLabel = i18n.t("localMcp.showKey");
    expect(tokenInput()).toBeNull();
    expect(findButton(copyLabel)).toBeUndefined();

    await click(button(actionLabel));
    expect(dialog()?.textContent).toContain(i18n.t(previous ? "localMcp.confirmRotate" : "localMcp.confirmGenerate"));
    expect(mocks.ipc.localTasksMcpRotate).not.toHaveBeenCalled();
    await click(button(i18n.t("common.cancel"), dialog()!));
    expect(dialog()).toBeNull();
    expect(mocks.ipc.localTasksMcpRotate).not.toHaveBeenCalled();

    await click(button(actionLabel));
    await click(button(i18n.t("common.confirm"), dialog()!));
    expect(mocks.ipc.localTasksMcpRotate).toHaveBeenCalledTimes(1);
    expect(tokenInput()?.type).toBe("password");

    await click(button(showLabel));
    expect(tokenInput()?.type).toBe("text");
    expect(tokenInput()?.value).toBe(token);
    await click(button(i18n.t("localMcp.hideKey")));
    expect(tokenInput()?.type).toBe("password");
    expect(mocks.copyText).not.toHaveBeenCalled();
    await click(button(copyLabel));
    expect(mocks.copyText).toHaveBeenCalledExactlyOnceWith(JSON.stringify(config, null, 2));
    expect(container.querySelector('[role="status"]')?.textContent).toBe(i18n.t("localMcp.copied"));
    await click(button(i18n.t("localMcp.testConnection")));
    expect(mocks.ipc.localTasksMcpTest).toHaveBeenCalledExactlyOnceWith(token);

    await act(async () => root.render(null));
    await render();
    await selectTab("stdioTab");
    expect(container.textContent).toContain(i18n.t("localMcp.activeKey", { id: fingerprint }));
    expect(tokenInput()).toBeNull();
    expect(findButton(showLabel)).toBeUndefined();
    expect(findButton(copyLabel)).toBeUndefined();
  });
});
