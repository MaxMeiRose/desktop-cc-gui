import { invoke as tauriInvoke } from "@tauri-apps/api/core";
import { listen as tauriListen, type UnlistenFn } from "@tauri-apps/api/event";
import { decodeRemoteFrame, notifyRemoteResync, REMOTE_PROTOCOL } from "./remote-wire";

/**
 * Transport layer: identical invoke/listen surface as the Tauri IPC API, but
 * routed over the web-access WebSocket bridge when the app runs in a plain
 * browser (no __TAURI_INTERNALS__). See src-tauri/src/web.rs for the protocol.
 */
export const isWeb =
  typeof window !== "undefined" && !("__TAURI_INTERNALS__" in window);

const WEB_TOKEN_STORAGE_KEY = "ccgui-next.webToken";

/**
 * Token issued by the desktop on web-access start. It arrives in the URL
 * (`?token=`), then moves to this tab's sessionStorage and leaves the address
 * bar: a token left in `location.href` ends up in history, screenshots, and
 * anything that reports the page URL. A reload of the cleaned URL reads the
 * session copy; a fresh link with a token always wins.
 */
function takeWebToken(): string | null {
  if (!isWeb) return null;
  const url = new URL(window.location.href);
  const fromUrl = url.searchParams.get("token");
  if (fromUrl) {
    try {
      sessionStorage.setItem(WEB_TOKEN_STORAGE_KEY, fromUrl);
    } catch {
      // Storage disabled: the token still works for this page load.
    }
    url.searchParams.delete("token");
    window.history.replaceState(window.history.state, "", url.pathname + url.search + url.hash);
    return fromUrl;
  }
  try {
    return sessionStorage.getItem(WEB_TOKEN_STORAGE_KEY);
  } catch {
    return null;
  }
}

export const webToken: string | null = takeWebToken();

type Listener = (payload: unknown) => void;

interface PendingReq {
  resolve: (v: unknown) => void;
  reject: (e: Error) => void;
}

const RETRY_MAX_MS = 10_000;

class WebBridge {
  private ws: WebSocket | null = null;
  private openGate: Promise<void> | null = null;
  private openResolve: (() => void) | null = null;
  private nextId = 1;
  private pending = new Map<number, PendingReq>();
  private listeners = new Map<string, Set<Listener>>();
  private retryMs = 1000;
  private versionValue: string | null = null;
  private versionWaiters: ((v: string | null) => void)[] = [];
  private connectedBefore = false;
  private gzipEnabled = false;
  private gzipRejected = false;

  /** Connect if needed; resolves once the socket is open. */
  private ensure(): Promise<void> {
    if (
      this.ws &&
      (this.ws.readyState === WebSocket.OPEN || this.ws.readyState === WebSocket.CONNECTING)
    ) {
      return this.openGate!;
    }
    const proto = location.protocol === "https:" ? "wss" : "ws";
    const url = new URL(`${proto}://${location.host}/ws`);
    url.searchParams.set("token", webToken ?? "");
    url.searchParams.set("protocol", String(REMOTE_PROTOCOL));
    const offerGzip = !this.gzipRejected && typeof DecompressionStream === "function";
    if (offerGzip) url.searchParams.set("encoding", "gzip");
    const ws = new WebSocket(url.href);
    this.ws = ws;
    this.gzipEnabled = false;
    const { promise, resolve } = Promise.withResolvers<void>();
    this.openGate = promise;
    this.openResolve = resolve;
    ws.onopen = () => {
      this.retryMs = 1000;
      resolve();
    };
    ws.binaryType = "arraybuffer";
    let incoming = Promise.resolve();
    ws.onmessage = ({ data }: MessageEvent<string | ArrayBuffer>) => {
      incoming = incoming.then(async () => {
        if (this.ws !== ws || ws.readyState !== WebSocket.OPEN) return;
        let text: string;
        try {
          text = await decodeRemoteFrame(data, this.gzipEnabled);
        } catch {
          if (this.ws === ws) {
            this.gzipRejected = true;
            ws.close(4002, "Invalid remote frame");
          }
          return;
        }
        if (this.ws === ws) this.onMessage(text, offerGzip);
      }).catch(() => console.error("Remote bridge message handler failed"));
    };
    ws.onclose = () => this.onClose(ws);
    ws.onerror = () => {
      // onclose follows and handles the retry.
    };
    return promise;
  }

  private onMessage(text: string, offerGzip: boolean) {
    let msg: {
      type?: string;
      version?: string;
      protocol?: number;
      encoding?: string;
      reason?: string;
      id?: unknown;
      ok?: boolean;
      payload?: unknown;
      error?: unknown;
      name?: string;
    };
    try {
      msg = JSON.parse(text);
    } catch {
      return;
    }
    if (!msg || typeof msg !== "object") return;
    if (msg.type === "hello") {
      this.gzipEnabled = offerGzip && msg.protocol === REMOTE_PROTOCOL && msg.encoding === "gzip";
      this.versionValue = typeof msg.version === "string" ? msg.version : null;
      for (const w of this.versionWaiters.splice(0)) w(this.versionValue);
      if (this.connectedBefore) notifyRemoteResync("reconnect");
      this.connectedBefore = true;
      return;
    }
    if (msg.type === "response") {
      const id = Number(msg.id);
      const entry = this.pending.get(id);
      if (!entry) return;
      this.pending.delete(id);
      if (msg.ok) entry.resolve(msg.payload);
      else entry.reject(new Error(String(msg.error ?? "unknown error")));
      return;
    }
    if (msg.type === "event" && typeof msg.name === "string") {
      this.emit(msg.name, msg.payload);
    } else if (msg.type === "resync" && msg.reason === "event_gap") {
      notifyRemoteResync(msg.reason);
    }
  }

  private emit(name: string, payload: unknown) {
    const subs = this.listeners.get(name);
    if (subs) for (const cb of subs) cb(payload);
  }

  private onClose(ws: WebSocket) {
    if (this.ws !== ws) return;
    this.ws = null;
    this.openGate = null;
    // Release waiters parked in ensure(); invoke re-checks readyState and
    // throws instead of hanging when the socket never opened.
    this.openResolve?.();
    this.openResolve = null;
    const error = new Error("web bridge disconnected");
    for (const entry of this.pending.values()) entry.reject(error);
    this.pending.clear();
    // If no hello ever arrived (e.g. wrong token → 403), release version
    // waiters so the About/status bar UI does not hang on "…".
    if (this.versionValue === null) {
      for (const w of this.versionWaiters.splice(0)) w(null);
    }
    // Keep retrying: the desktop may have restarted the bridge.
    const delay = this.retryMs;
    this.retryMs = Math.min(this.retryMs * 2, RETRY_MAX_MS);
    setTimeout(() => void this.ensure(), delay);
  }

  async invoke<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
    await this.ensure();
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      throw new Error("web bridge disconnected");
    }
    const id = this.nextId++;
    const { promise, resolve, reject } = Promise.withResolvers<T>();
    this.pending.set(id, {
      resolve: resolve as (v: unknown) => void,
      reject,
    });
    this.ws.send(JSON.stringify({ type: "invoke", id, cmd, args: args ?? {} }));
    return promise;
  }

  async listen(name: string, cb: Listener): Promise<UnlistenFn> {
    void this.ensure();
    let subs = this.listeners.get(name);
    if (!subs) {
      subs = new Set();
      this.listeners.set(name, subs);
    }
    subs.add(cb);
    return () => {
      const set = this.listeners.get(name);
      if (!set) return;
      set.delete(cb);
      if (set.size === 0) this.listeners.delete(name);
    };
  }

  serverVersion(): Promise<string | null> {
    if (this.versionValue !== null) return Promise.resolve(this.versionValue);
    const { promise, resolve } = Promise.withResolvers<string | null>();
    this.versionWaiters.push(resolve);
    void this.ensure();
    return promise;
  }
}

let bridge: WebBridge | null = null;

/** Drop-in for @tauri-apps/api/core invoke. */
export function invoke<T>(cmd: string, args?: Record<string, unknown>): Promise<T> {
  if (!isWeb) return tauriInvoke<T>(cmd, args);
  return (bridge ??= new WebBridge()).invoke<T>(cmd, args);
}

/** Drop-in for @tauri-apps/api/event listen (same payload-wrapped shape). */
export function listen<T>(
  name: string,
  cb: (e: { payload: T }) => void,
): Promise<UnlistenFn> {
  if (!isWeb) return tauriListen<T>(name, cb);
  return (bridge ??= new WebBridge()).listen(name, (payload) => cb({ payload: payload as T }));
}

/** Version reported by the bridge hello frame; null when unavailable. */
export function serverVersion(): Promise<string | null> {
  if (!isWeb) return Promise.resolve(null);
  return (bridge ??= new WebBridge()).serverVersion();
}
