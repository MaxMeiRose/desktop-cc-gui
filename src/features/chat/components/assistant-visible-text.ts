const opening = "<oai-mem-citation>";
const entries = "<citation_entries>";
const closing = "</oai-mem-citation>";
const citationTail = /^<oai-mem-citation>\s*<citation_entries>\s*([\s\S]*?)<\/citation_entries>\s*<rollout_ids>\s*(?:[a-f\d]{8}(?:-[a-f\d]{4}){3}-[a-f\d]{12}\s*)*<\/rollout_ids>\s*<\/oai-mem-citation>\s*$/iu;
const citationEntry = /:\d+(?:-\d+)?\|note=\[[^\r\n]*?\]/u;

function followsWhitespace(text: string, start: number): boolean {
  return start >= 0 && (start === 0 || /\s/u.test(text[start - 1]));
}

function isLiteral(text: string, start: number): boolean {
  let fence = "";
  let inline = 0;
  let currentLine = "";
  for (const line of text.slice(0, start).split("\n")) {
    currentLine = line;
    const marker = /^ {0,3}(`{3,}|~{3,})(.*)$/u.exec(line.trimEnd());
    if (marker && inline === 0) {
      const token = marker[1];
      if (!fence) fence = token;
      else if (token[0] === fence[0] && token.length >= fence.length && !marker[2]) fence = "";
      continue;
    }
    if (fence || /^(?: {4}|\t| {0,3}>)/u.test(line)) continue;
    for (const run of line.matchAll(/`+/gu)) {
      if (inline === run[0].length) inline = 0;
      else if (inline === 0 && line[run.index - 1] !== "\\") inline = run[0].length;
    }
  }
  return Boolean(fence || inline || /^(?: {4}|\t| {0,3}>)/u.test(currentLine));
}

export function assistantVisibleText(text: string, streaming = false): string {
  const openingAt = text.lastIndexOf(opening);
  if (followsWhitespace(text, openingAt)) {
    const tail = text.slice(openingAt);
    const content = citationTail.exec(tail)?.[1];
    const next = tail.slice(opening.length).trimStart();
    const pending = streaming && !tail.includes(closing) && (entries.startsWith(next) || next.startsWith(entries));
    if ((content && citationEntry.test(content) || pending) && !isLiteral(text, openingAt)) {
      return text.slice(0, openingAt).trimEnd();
    }
  }
  if (streaming) {
    const lastTag = text.lastIndexOf("<");
    if (followsWhitespace(text, lastTag) && opening.startsWith(text.slice(lastTag)) && !isLiteral(text, lastTag)) {
      return text.slice(0, lastTag).trimEnd();
    }
  }
  return text;
}
