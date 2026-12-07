import { act, useCallback, useRef } from "react";
import { createRoot, type Root } from "react-dom/client";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { ipc, type LocalTask } from "@/lib/ipc";
import { sessionKey, useChatStore } from "../store";
import type { ChatStore } from "../store/types";
import { TASK_BLUR_DELAY_MS, TASK_IDLE_DELAY_MS, TaskInputArea } from "./TaskComposer";
import { holdTaskInput } from "./control-lease";
import { refreshLocalTasks, useLocalTasks } from "./store";

vi.mock("@/lib/ipc", () => ({
  ipc: { localTasksList: vi.fn(), localTaskControl: vi.fn() },
}));
vi.mock("@/lib/transport", () => ({ isWeb: true }));
vi.mock("react-i18next", () => ({
  useTranslation: () => ({ t: (key: string) => key }),
}));
vi.mock("../store", async () => {
  const { create } = await import("zustand");
  const { sessionKey } = await import("../store/persistence");
  return {
    useChatStore: create<Pick<ChatStore, "drafts" | "composerAttachments" | "streamingByKey">>(() => ({
      drafts: {},
      composerAttachments: {},
      streamingByKey: {},
    })),
    sessionKey,
  };
});

const BOT_TASK = {
  id: "task-1",
  engine: "codex",
  providerId: "codex-provider",
  model: null,
  reportedModel: null,
  workspace: "D:/workspace/example",
  title: "Review the test results",
  sessionId: "session-1",
  controller: "bot",
  revision: 1,
  status: "ready",
  runId: null,
  runOwner: null,
  updatedAt: 1,
} satisfies LocalTask;
const TASK_SESSION_KEY = sessionKey(BOT_TASK.engine, BOT_TASK.sessionId, BOT_TASK.workspace);
const SEARCH_TEXT = "Find a conversation";
const ORDINARY_DRAFT = "Keep this ordinary conversation draft.";

function setTaskDraft(draft: string): void {
  useChatStore.setState(({ drafts }) => ({ drafts: { ...drafts, [TASK_SESSION_KEY]: draft } }));
}

function setTaskAttachment(file: File | null): void {
  useChatStore.setState(({ composerAttachments }) => ({
    composerAttachments: {
      ...composerAttachments,
      [TASK_SESSION_KEY]: {
        images: file ? [file.name] : [],
        previews: file ? { [file.name]: { url: "data:image/png;base64,aW1hZ2U=", name: file.name } } : {},
        error: null,
      },
    },
  }));
}

function ConversationWithTask({ taskSelected = true }: { taskSelected?: boolean }): React.JSX.Element {
  const task = useLocalTasks((state) => state.bySession[TASK_SESSION_KEY]);
  const draft = useChatStore((state) => state.drafts[TASK_SESSION_KEY] ?? "");
  const attachments = useChatStore((state) => state.composerAttachments[TASK_SESSION_KEY]);
  const streaming = useChatStore((state) => state.streamingByKey[TASK_SESSION_KEY] === true);
  const attachmentName = attachments?.images[0];
  const hasAttachments = Boolean(attachments?.images.length || Object.keys(attachments?.previews ?? {}).length);
  const editor = useRef<HTMLTextAreaElement>(null);
  const focusComposer = useCallback(() => editor.current?.focus(), []);

  return (
    <>
      <input type="search" aria-label="Conversation search" defaultValue={SEARCH_TEXT} />
      <TaskInputArea task={taskSelected ? task : undefined} draft={taskSelected ? draft : ORDINARY_DRAFT}
        hasAttachments={taskSelected && hasAttachments}
        submitting={taskSelected && streaming && task?.runOwner !== "bot"} focusComposer={focusComposer}>
        {taskSelected ? (
          <>
            <textarea ref={editor} aria-label="Task message" value={draft}
              onChange={(event) => setTaskDraft(event.currentTarget.value)} />
            <input aria-label="Attach image" type="file" accept="image/*"
              onChange={(event) => setTaskAttachment(event.currentTarget.files?.[0] ?? null)} />
            {attachmentName && (
              <button type="button" onClick={() => setTaskAttachment(null)}>Remove {attachmentName}</button>
            )}
          </>
        ) : (
          <textarea ref={editor} aria-label="Ordinary message" defaultValue={ORDINARY_DRAFT} />
        )}
      </TaskInputArea>
    </>
  );
}

describe("TaskComposer", () => {
  let container: HTMLDivElement;
  let root: Root;
  let serverTask: LocalTask;
  const controlTask = vi.mocked(ipc.localTaskControl);

  beforeEach(async () => {
    vi.stubGlobal("IS_REACT_ACT_ENVIRONMENT", true);
    vi.useFakeTimers();
    vi.spyOn(document, "hasFocus").mockReturnValue(true);
    serverTask = BOT_TASK;
    useChatStore.setState({
      drafts: { [TASK_SESSION_KEY]: "" },
      composerAttachments: { [TASK_SESSION_KEY]: { images: [], previews: {}, error: null } },
      streamingByKey: {},
    });
    vi.mocked(ipc.localTasksList).mockReset().mockImplementation(async () => [serverTask]);
    controlTask.mockReset().mockImplementation(async (_request, takeOver) => {
      serverTask = {
        ...serverTask,
        controller: takeOver ? "human" : "bot",
        revision: serverTask.revision + 1,
      };
      return serverTask;
    });
    await refreshLocalTasks();
    container = document.body.appendChild(document.createElement("div"));
    root = createRoot(container);
    await act(async () => root.render(<ConversationWithTask />));
  });

  afterEach(async () => {
    await act(async () => root.unmount());
    container.remove();
    useLocalTasks.setState(useLocalTasks.getInitialState());
    useChatStore.setState(useChatStore.getInitialState());
    vi.useRealTimers();
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  const taskEditor = () => container.querySelector<HTMLTextAreaElement>('[aria-label="Task message"]');
  const attachmentInput = () => container.querySelector<HTMLInputElement>('[aria-label="Attach image"]');
  const searchInput = () => container.querySelector<HTMLInputElement>('[aria-label="Conversation search"]')!;

  function button(label: string): HTMLButtonElement {
    const match = [...container.querySelectorAll("button")].find((candidate) => candidate.textContent === label);
    if (!match) throw new Error(`Button not found: ${label}`);
    return match;
  }

  async function clickTakeOver(): Promise<void> {
    const takeOver = button("localTasks.takeOver");
    await act(async () => {
      takeOver.focus();
      takeOver.click();
    });
  }

  async function switchToOrdinaryConversation(): Promise<HTMLTextAreaElement> {
    await act(async () => root.render(<ConversationWithTask taskSelected={false} />));
    expect(container.querySelector("[data-local-task]")).toBeNull();
    const ordinaryEditor = container.querySelector<HTMLTextAreaElement>('[aria-label="Ordinary message"]')!;
    await act(async () => ordinaryEditor.focus());
    return ordinaryEditor;
  }

  async function advanceTime(milliseconds: number): Promise<void> {
    await act(async () => { await vi.advanceTimersByTimeAsync(milliseconds); });
  }

  async function changeDraft(editor: HTMLTextAreaElement, value: string): Promise<void> {
    await act(async () => {
      Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, "value")!.set!.call(editor, value);
      editor.dispatchEvent(new Event("input", { bubbles: true }));
    });
  }

  function expectControlReturned(revision = BOT_TASK.revision + 1): void {
    expect(controlTask).toHaveBeenCalledTimes(2);
    expect(controlTask).toHaveBeenLastCalledWith({ taskId: BOT_TASK.id, revision }, false);
    expect(useLocalTasks.getState().bySession[TASK_SESSION_KEY]?.controller).toBe("bot");
  }

  function expectReturnedToBot(): void {
    expectControlReturned();
    expect(taskEditor()).toBeNull();
    expect(attachmentInput()).toBeNull();
    expect(button("localTasks.takeOver").disabled).toBe(false);
  }

  function expectSearchUnchanged(search: HTMLInputElement): void {
    expect(searchInput()).toBe(search);
    expect(search.value).toBe(SEARCH_TEXT);
    expect(search.disabled).toBe(false);
    expect(search.readOnly).toBe(false);
  }

  it("hides the bot-controlled editor and focuses it after clicking Take over", async () => {
    const search = searchInput();
    expect(taskEditor()).toBeNull();
    expect(attachmentInput()).toBeNull();

    await clickTakeOver();

    expect(controlTask).toHaveBeenCalledExactlyOnceWith({ taskId: BOT_TASK.id, revision: BOT_TASK.revision }, true);
    expect(taskEditor()).not.toBeNull();
    expect(attachmentInput()).not.toBeNull();
    expect(document.activeElement).toBe(taskEditor());
    expectSearchUnchanged(search);
  });

  it("keeps focus in the unrelated input when take-over completes after the user moves there", async () => {
    let completeTakeOver!: (task: LocalTask) => void;
    controlTask.mockReturnValueOnce(new Promise<LocalTask>((resolve) => { completeTakeOver = resolve; }));
    const search = searchInput();
    await clickTakeOver();
    expect(taskEditor()).toBeNull();

    await act(async () => {
      search.focus();
      search.setSelectionRange(1, 4);
      serverTask = { ...BOT_TASK, controller: "human", revision: BOT_TASK.revision + 1 };
      completeTakeOver(serverTask);
    });

    expect(taskEditor()).not.toBeNull();
    expect(document.activeElement).toBe(search);
    expect([search.selectionStart, search.selectionEnd]).toEqual([1, 4]);
    expectSearchUnchanged(search);
  });

  it("returns an empty composer to the bot after focus leaves it", async () => {
    await clickTakeOver();
    const search = searchInput();
    await act(async () => search.focus());

    await advanceTime(TASK_BLUR_DELAY_MS - 1);
    expect(controlTask).toHaveBeenCalledTimes(1);
    expect(taskEditor()).not.toBeNull();
    await advanceTime(1);

    expectReturnedToBot();
    expect(document.activeElement).toBe(search);
    expectSearchUnchanged(search);
  });

  it("makes only the returning task's inputs inert and keeps human control if the return is rejected", async () => {
    const otherTask = {
      ...BOT_TASK,
      id: "task-2",
      engine: "claude",
      providerId: "claude-provider",
      controller: "human",
    } satisfies LocalTask;
    const otherKey = sessionKey(otherTask.engine, otherTask.sessionId, otherTask.workspace);
    vi.mocked(ipc.localTasksList).mockImplementation(async () => [serverTask, otherTask]);
    await act(async () => {
      await refreshLocalTasks();
      root.render(
        <>
          <ConversationWithTask />
          <TaskInputArea task={useLocalTasks.getState().bySession[otherKey]} draft={ORDINARY_DRAFT}
            hasAttachments={false} submitting={false} focusComposer={() => {}}>
            <textarea aria-label="Other task message" defaultValue={ORDINARY_DRAFT} />
          </TaskInputArea>
        </>,
      );
    });
    await clickTakeOver();

    const returning = Promise.withResolvers<LocalTask>();
    controlTask.mockReturnValueOnce(returning.promise);
    const search = searchInput();
    await act(async () => search.focus());
    await advanceTime(TASK_BLUR_DELAY_MS);

    expect(controlTask).toHaveBeenLastCalledWith({ taskId: BOT_TASK.id, revision: BOT_TASK.revision + 1 }, false);
    const inertArea = taskEditor()?.closest("[inert]");
    expect(inertArea).toBeInstanceOf(HTMLElement);
    expect(attachmentInput()?.closest("[inert]")).toBe(inertArea);
    expect(button("localTasks.returnToBot").closest("[inert]")).toBeNull();
    expect(container.querySelector(`[data-local-task="${otherTask.id}"] textarea`)?.closest("[inert]")).toBeNull();
    expect(search.closest("[inert]")).toBeNull();

    await act(async () => returning.reject(new Error("Control transfer rejected")));

    expect(useLocalTasks.getState().bySession[TASK_SESSION_KEY]?.controller).toBe("human");
    expect(taskEditor()?.closest("[inert]")).toBeNull();
    expect(button("localTasks.returnToBot").disabled).toBe(false);
    expect(document.activeElement).toBe(search);
  });

  it("returns an empty task after switching conversations without changing the ordinary editor", async () => {
    await clickTakeOver();
    expect(document.activeElement).toBe(taskEditor());
    const ordinaryEditor = await switchToOrdinaryConversation();

    await advanceTime(TASK_BLUR_DELAY_MS - 1);
    expect(controlTask).toHaveBeenCalledTimes(1);
    await advanceTime(1);

    expectControlReturned();
    expect(document.activeElement).toBe(ordinaryEditor);
    expect(ordinaryEditor.value).toBe(ORDINARY_DRAFT);
  });

  it("keeps human control and the unsent draft after switching conversations", async () => {
    await clickTakeOver();
    const draft = "Please verify the test results.";
    await changeDraft(taskEditor()!, draft);
    await switchToOrdinaryConversation();

    await advanceTime(TASK_IDLE_DELAY_MS);

    expect(controlTask).toHaveBeenCalledTimes(1);
    expect(useLocalTasks.getState().bySession[TASK_SESSION_KEY]?.controller).toBe("human");
    expect(useChatStore.getState().drafts[TASK_SESSION_KEY]).toBe(draft);
  });

  it("returns an unmounted empty task only after its human turn ends", async () => {
    await clickTakeOver();
    await act(async () => {
      serverTask = { ...serverTask, status: "running", runId: "human-run", runOwner: "human" };
      useChatStore.setState({ streamingByKey: { [TASK_SESSION_KEY]: true } });
      await refreshLocalTasks();
    });
    await switchToOrdinaryConversation();

    await advanceTime(TASK_IDLE_DELAY_MS);
    expect(controlTask).toHaveBeenCalledTimes(1);
    expect(useLocalTasks.getState().bySession[TASK_SESSION_KEY]?.controller).toBe("human");

    const finishedRevision = serverTask.revision;
    await act(async () => {
      serverTask = { ...serverTask, status: "ready", runId: null, runOwner: null };
      useChatStore.setState({ streamingByKey: {} });
      await refreshLocalTasks();
    });
    await advanceTime(TASK_BLUR_DELAY_MS);

    expectControlReturned(finishedRevision);
  });

  it("waits for pending input after unmount and returns once the hold ends", async () => {
    await clickTakeOver();
    let releaseInput!: () => void;
    await act(async () => { releaseInput = holdTaskInput(TASK_SESSION_KEY); });
    try {
      await switchToOrdinaryConversation();
      await advanceTime(TASK_IDLE_DELAY_MS);
      expect(controlTask).toHaveBeenCalledTimes(1);
      expect(useLocalTasks.getState().bySession[TASK_SESSION_KEY]?.controller).toBe("human");
    } finally {
      await act(async () => { releaseInput(); });
    }

    await advanceTime(TASK_BLUR_DELAY_MS - 1);
    expect(controlTask).toHaveBeenCalledTimes(1);
    await advanceTime(1);
    expectControlReturned();
  });

  it("returns an empty composer to the bot after the focused idle delay", async () => {
    await clickTakeOver();

    await advanceTime(TASK_IDLE_DELAY_MS - 1);
    expect(controlTask).toHaveBeenCalledTimes(1);
    expect(document.activeElement).toBe(taskEditor());
    await advanceTime(1);

    expectReturnedToBot();
  });

  it("keeps the user's draft through the idle delay and returns once it is cleared", async () => {
    await clickTakeOver();
    const editor = taskEditor()!;
    await changeDraft(editor, "Please verify the test results.");

    await advanceTime(TASK_IDLE_DELAY_MS);
    expect(controlTask).toHaveBeenCalledTimes(1);
    expect(taskEditor()).toBe(editor);
    expect(editor.value).toBe("Please verify the test results.");

    await changeDraft(editor, "");
    await advanceTime(TASK_IDLE_DELAY_MS);
    expectReturnedToBot();
  });

  it("keeps an attachment without a draft after blur and returns once it is removed", async () => {
    await clickTakeOver();
    const field = attachmentInput()!;
    const search = searchInput();
    await act(async () => {
      Object.defineProperty(field, "files", { value: [new File(["image"], "diagram.png", { type: "image/png" })] });
      field.dispatchEvent(new Event("change", { bubbles: true }));
      search.focus();
    });

    await advanceTime(TASK_BLUR_DELAY_MS);
    expect(controlTask).toHaveBeenCalledTimes(1);
    expect(taskEditor()?.value).toBe("");
    const removeAttachment = button("Remove diagram.png");

    await act(async () => {
      removeAttachment.focus();
      removeAttachment.click();
      search.focus();
    });
    await advanceTime(TASK_BLUR_DELAY_MS);
    expectReturnedToBot();
    expect(document.activeElement).toBe(search);
    expectSearchUnchanged(search);
  });

  it("keeps an empty editor during IME composition and resumes idle return when composition ends", async () => {
    await clickTakeOver();
    const editor = taskEditor()!;
    await act(async () => { editor.dispatchEvent(new CompositionEvent("compositionstart", { bubbles: true })); });

    await advanceTime(TASK_IDLE_DELAY_MS);
    expect(controlTask).toHaveBeenCalledTimes(1);
    expect(taskEditor()).toBe(editor);
    expect(document.activeElement).toBe(editor);
    expect(editor.value).toBe("");

    await act(async () => { editor.dispatchEvent(new CompositionEvent("compositionend", { bubbles: true })); });
    await advanceTime(TASK_IDLE_DELAY_MS);
    expectReturnedToBot();
  });
});
