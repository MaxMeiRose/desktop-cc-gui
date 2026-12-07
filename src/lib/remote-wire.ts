export const REMOTE_PROTOCOL = 2;

type ResyncReason = "reconnect" | "event_gap";
const resyncListeners = new Set<(reason: ResyncReason) => void>();

export function subscribeRemoteResync(listener: (reason: ResyncReason) => void): () => void {
  resyncListeners.add(listener);
  return () => { resyncListeners.delete(listener); };
}

export function notifyRemoteResync(reason: ResyncReason): void {
  for (const listener of resyncListeners) listener(reason);
}

const MAX_GZIP_BYTES = 16 * 1024 * 1024;
const textDecoder = new TextDecoder();

export async function decodeRemoteFrame(
  data: string | ArrayBuffer,
  gzipEnabled: boolean,
): Promise<string> {
  if (typeof data === "string") return data;
  const bytes = new Uint8Array(data);
  if (bytes[0] !== 0x1f || bytes[1] !== 0x8b) return textDecoder.decode(bytes);
  if (!gzipEnabled || bytes.length > MAX_GZIP_BYTES) throw new Error("Unexpected gzip frame");

  const reader = new ReadableStream<Uint8Array<ArrayBuffer>>({
    start(controller) {
      controller.enqueue(bytes);
      controller.close();
    },
  }).pipeThrough(new DecompressionStream("gzip")).getReader();
  const decoder = new TextDecoder("utf-8", { fatal: true });
  const chunks: string[] = [];
  let decodedBytes = 0;
  try {
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      decodedBytes += value.byteLength;
      if (decodedBytes > MAX_GZIP_BYTES) throw new Error("Remote frame exceeds size limit");
      chunks.push(decoder.decode(value, { stream: true }));
    }
    chunks.push(decoder.decode());
    return chunks.join("");
  } catch (error) {
    await reader.cancel().catch(() => undefined);
    throw error;
  } finally {
    reader.releaseLock();
  }
}
