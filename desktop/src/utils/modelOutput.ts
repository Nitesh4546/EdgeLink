const CONTROL_TOKEN_RE =
  /<ctrl\d+>|<unused\d+>|<end_of_turn>|<start_of_turn>(?:user|model|system)?|<\|(?:im_start|im_end|endoftext|eot_id|start_header_id|end_header_id|python_tag)\|>|<(?:bos|eos|pad)>/g;

const THINK_BLOCK_RE = /<(think|thought)>([\s\S]*?)<\/\1>/gi;
const UNCLOSED_THINK_RE = /<(think|thought)>([\s\S]*)$/i;

export interface CleanedModelOutput {
  text: string;
  thinking?: string;
}

export function mapOutsideFences(input: string, transform: (chunk: string) => string): string {
  const lines = input.replace(/\r\n?/g, "\n").split("\n");
  const out: string[] = [];
  let buffer: string[] = [];
  let inFence = false;
  let fenceChar = "";
  let fenceLen = 0;

  const flushPlain = () => {
    if (buffer.length > 0) {
      out.push(transform(buffer.join("\n")));
      buffer = [];
    }
  };

  for (const line of lines) {
    if (!inFence) {
      const openMatch = line.match(/^[ ]{0,3}(`{3,}|~{3,})([^`]*)$/);
      if (openMatch) {
        flushPlain();
        inFence = true;
        fenceChar = openMatch[1][0];
        fenceLen = openMatch[1].length;
        out.push(line);
        continue;
      }
      buffer.push(line);
    } else {
      out.push(line);
      const closeMatch = line.match(/^[ ]{0,3}(`{3,}|~{3,})[ \t]*$/);
      if (closeMatch && closeMatch[1][0] === fenceChar && closeMatch[1].length >= fenceLen) {
        inFence = false;
        fenceChar = "";
        fenceLen = 0;
      }
    }
  }
  flushPlain();
  return out.join("\n");
}

export function stripControlTokens(raw: string): string {
  if (!raw) return "";
  return mapOutsideFences(raw, (segment) =>
    segment.replace(CONTROL_TOKEN_RE, "").replace(/^\n+/, ""),
  ).trim();
}

export function extractThinkingAndCleanText(
  rawText: string,
  explicitThinking?: string | null,
): CleanedModelOutput {
  const extractedParts: string[] = [];
  if (explicitThinking) {
    const cleanedExplicit = stripControlTokens(explicitThinking);
    if (cleanedExplicit) {
      extractedParts.push(cleanedExplicit);
    }
  }

  const strippedAnswer = mapOutsideFences(rawText || "", (segment) => {
    let working = segment.replace(THINK_BLOCK_RE, (_, _tag, inner: string) => {
      const cleanedInner = inner.replace(CONTROL_TOKEN_RE, "").trim();
      if (cleanedInner) extractedParts.push(cleanedInner);
      return "";
    });
    working = working.replace(UNCLOSED_THINK_RE, (_, _tag, inner: string) => {
      const cleanedInner = inner.replace(CONTROL_TOKEN_RE, "").trim();
      if (cleanedInner) extractedParts.push(cleanedInner);
      return "";
    });
    return working.replace(CONTROL_TOKEN_RE, "");
  }).trim();

  const thinking =
    extractedParts.length > 0 ? extractedParts.join("\n\n").trim() : undefined;

  return {
    text: strippedAnswer,
    thinking,
  };
}
