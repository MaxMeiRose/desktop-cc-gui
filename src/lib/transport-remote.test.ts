import { gzipSync } from "node:zlib";
import { afterEach, beforeEach, expect, it, vi } from "vitest";

class RemoteSocket {
  static readonly CONNECTING = 0;
  static readonly OPEN = 1;
  static readonly instances: RemoteSocket[] = [];

  readyState = RemoteSocket.CONNECTING;
  onopen?: () => void;
  onclose?: () => void;
  onmessage?: (event: { data: string | ArrayBuffer }) => void;
  send = vi.fn<(text: string) => void>();

  constructor(readonly url: string) {
    RemoteSocket.instances.push(this);
  }

  open() {
    this.readyState = RemoteSocket.OPEN;
    this.onopen?.();
  }

  close() {
    this.readyState = 3;
    this.onclose?.();
  }

  receive(data: string | ArrayBuffer) {
    this.onmessage?.({ data });
  }
}

const asGzip = (text: string) => Uint8Array.from(gzipSync(text)).buffer;

beforeEach(() => {
  vi.resetModules();
  RemoteSocket.instances.length = 0;
  vi.stubGlobal("WebSocket", RemoteSocket);
});

afterEach(() => {
  vi.useRealTimers();
  vi.unstubAllGlobals();
});

it("negotiates gzip and delivers compressed deltas before later text events", async () => {
  const { invoke, listen } = await import("./transport");
  const received = vi.fn();
  await listen("engine://event", received);
  const socket = RemoteSocket.instances[0];
  const params = new URL(socket.url).searchParams;
  expect(params.get("protocol")).toBe("2");
  expect(params.get("encoding")).toBe("gzip");
  socket.open();
  socket.receive(JSON.stringify({ type: "hello", version: "test", protocol: 2, encoding: "gzip" }));

  const response = invoke<string>("load_session_page", { sessionId: "example" });
  await vi.waitFor(() => expect(socket.send).toHaveBeenCalledOnce());
  const request = JSON.parse(socket.send.mock.calls[0][0]);
  expect(request).toMatchObject({ type: "invoke", cmd: "load_session_page", args: { sessionId: "example" } });

  const text = "原始文本🙂\n```ts\n".repeat(4000);
  socket.receive(asGzip(JSON.stringify({ type: "response", id: request.id, ok: true, payload: text })));
  socket.receive(asGzip(JSON.stringify({ type: "event", name: "engine://event", payload: [text] })));
  socket.receive(JSON.stringify({ type: "event", name: "engine://event", payload: ["done"] }));

  await expect(response).resolves.toBe(text);
  await vi.waitFor(() => expect(received.mock.calls).toEqual([[{ payload: [text] }], [{ payload: ["done"] }]]));
});

it("reads both legacy text and legacy binary JSON without a gzip decoder", async () => {
  vi.stubGlobal("DecompressionStream", undefined);
  const { listen } = await import("./transport");
  const received = vi.fn();
  await listen("engine://event", received);
  const socket = RemoteSocket.instances[0];
  expect(new URL(socket.url).searchParams.has("encoding")).toBe(false);
  socket.open();
  socket.receive(JSON.stringify({ type: "hello", version: "legacy" }));
  socket.receive(new TextEncoder().encode(JSON.stringify({ type: "event", name: "engine://event", payload: "中文🙂" })).buffer);
  await vi.waitFor(() => expect(received).toHaveBeenCalledWith({ payload: "中文🙂" }));
});

it("reports a live event gap and the next handshake after reconnecting", async () => {
  vi.useFakeTimers();
  const { listen } = await import("./transport");
  const { subscribeRemoteResync } = await import("./remote-wire");
  const resync = vi.fn();
  const unlisten = subscribeRemoteResync(resync);
  await listen("engine://event", vi.fn());
  const socket = RemoteSocket.instances[0];
  socket.open();
  socket.receive(JSON.stringify({ type: "hello", version: "test", protocol: 2, encoding: "identity" }));
  socket.receive(JSON.stringify({ type: "resync", reason: "event_gap" }));
  await vi.advanceTimersByTimeAsync(0);
  expect(resync.mock.calls).toEqual([["event_gap"]]);

  socket.close();
  await vi.advanceTimersByTimeAsync(1000);
  const reconnected = RemoteSocket.instances[1];
  reconnected.open();
  reconnected.receive(JSON.stringify({ type: "hello", version: "test" }));
  await vi.advanceTimersByTimeAsync(0);
  expect(resync.mock.calls).toEqual([["event_gap"], ["reconnect"]]);
  unlisten();
});

it("rejects gzip that was not negotiated, is invalid, or expands past the limit", async () => {
  const { decodeRemoteFrame } = await import("./remote-wire");
  await expect(decodeRemoteFrame(asGzip("{}"), false)).rejects.toThrow("Unexpected gzip frame");
  await expect(decodeRemoteFrame(Uint8Array.of(0x1f, 0x8b, 0x08).buffer, true)).rejects.toThrow();
  const oversized = asGzip("x".repeat(16 * 1024 * 1024 + 1));
  await expect(decodeRemoteFrame(oversized, true)).rejects.toThrow("Remote frame exceeds size limit");
});
