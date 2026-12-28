import DOMPurify from "dompurify";
import hljs from "highlight.js/lib/common";
import katex from "katex";
import MarkdownIt from "markdown-it";

const CONTROL_TOKEN_RE =
  /<ctrl\d+>|<unused\d+>|<end_of_turn>|<start_of_turn>(?:user|model|system)?|<\|(?:im_start|im_end|endoftext|eot_id|start_header_id|end_header_id|python_tag)\|>|<(?:bos|eos|pad)>/g;

const THINK_BLOCK_RE = /<(think|thought)>([\s\S]*?)<\/\1>/gi;
const UNCLOSED_THINK_RE = /<(think|thought)>([\s\S]*)$/i;

export interface CleanedModelOutput {
  text: string;
  thinking?: string;
}

export interface RenderedMarkdownResult {
  html: string;
  blocks: string[];
  usedMath: boolean;
}

function mapOutsideFences(input: string, transform: (chunk: string) => string): string {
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

function splitTableCells(row: string): string[] {
  let trimmed = row.trim();
  if (trimmed.startsWith("|")) trimmed = trimmed.slice(1);
  if (trimmed.endsWith("|") && !trimmed.endsWith("\\|")) trimmed = trimmed.slice(0, -1);

  const cells: string[] = [];
  let current = "";
  for (let i = 0; i < trimmed.length; i++) {
    const ch = trimmed[i];
    if (ch === "\\" && i + 1 < trimmed.length && trimmed[i + 1] === "|") {
      current += "\\|";
      i++;
    } else if (ch === "|") {
      cells.push(current.trim());
      current = "";
    } else {
      current += ch;
    }
  }
  cells.push(current.trim());
  return cells;
}

function isTableSeparatorLine(line: string): boolean {
  const trimmed = line.trim();
  if (!trimmed.includes("|") || !trimmed.includes("-")) return false;
  return /^\|?\s*:?-{1,}:?\s*(\|\s*:?-{1,}:?\s*)+\|?$/.test(trimmed) ||
    /^\|?\s*:?-{1,}:?\s*\|?$/.test(trimmed);
}

function normalizeSeparatorCell(cell: string): string {
  const t = cell.trim();
  const left = t.startsWith(":");
  const right = t.endsWith(":");
  if (left && right) return ":---:";
  if (left) return ":---";
  if (right) return "---:";
  return "---";
}

function formatTableRow(cells: string[], targetCols: number): string {
  const padded = cells.slice(0, targetCols);
  while (padded.length < targetCols) {
    padded.push("");
  }
  return `| ${padded.join(" | ")} |`;
}

export function repairMarkdown(input: string): string {
  if (!input) return "";
  const normalized = input.replace(/\r\n?/g, "\n");
  const lines = normalized.split("\n");
  const repaired: string[] = [];

  let inFence = false;
  let fenceChar = "";
  let fenceLen = 0;

  let i = 0;
  while (i < lines.length) {
    const line = lines[i];

    if (!inFence) {
      const openMatch = line.match(/^[ ]{0,3}(`{3,}|~{3,})([^`]*)$/);
      if (openMatch) {
        inFence = true;
        fenceChar = openMatch[1][0];
        fenceLen = openMatch[1].length;
        repaired.push(line);
        i++;
        continue;
      }

      // Repair broken GFM tables (mismatched separator/body cell counts or missing trailing pipes)
      if (
        i + 1 < lines.length &&
        line.includes("|") &&
        isTableSeparatorLine(lines[i + 1])
      ) {
        const headerCells = splitTableCells(line);
        const sepCells = splitTableCells(lines[i + 1]);
        const colCount = Math.max(headerCells.length, sepCells.length);

        if (repaired.length > 0 && repaired[repaired.length - 1].trim() !== "") {
          repaired.push("");
        }

        repaired.push(formatTableRow(headerCells, colCount));
        const normalizedSep: string[] = [];
        for (let c = 0; c < colCount; c++) {
          normalizedSep.push(normalizeSeparatorCell(sepCells[c] ?? "---"));
        }
        repaired.push(`| ${normalizedSep.join(" | ")} |`);
        i += 2;

        while (i < lines.length && lines[i].trim() !== "" && lines[i].includes("|")) {
          // Do not consume if the next line opens a code fence.
          if (/^[ ]{0,3}(`{3,}|~{3,})/.test(lines[i])) break;
          const bodyCells = splitTableCells(lines[i]);
          repaired.push(formatTableRow(bodyCells, colCount));
          i++;
        }
        continue;
      }

      repaired.push(line);
      i++;
    } else {
      repaired.push(line);
      const closeMatch = line.match(/^[ ]{0,3}(`{3,}|~{3,})[ \t]*$/);
      if (closeMatch && closeMatch[1][0] === fenceChar && closeMatch[1].length >= fenceLen) {
        inFence = false;
        fenceChar = "";
        fenceLen = 0;
      }
      i++;
    }
  }

  if (inFence) {
    repaired.push(fenceChar.repeat(fenceLen));
  }

  return repaired.join("\n");
}

function maskCodeRegions(input: string): { masked: string } {
  const out = mapOutsideFences(input, (segment) =>
    segment.replace(/`+[^`]*?`+/g, " "),
  );
  // Also blank fenced blocks completely when scanning for math
  const lines = out.split("\n");
  const cleanLines: string[] = [];
  let inFence = false;
  let fenceChar = "";
  let fenceLen = 0;
  for (const line of lines) {
    if (!inFence) {
      const m = line.match(/^[ ]{0,3}(`{3,}|~{3,})([^`]*)$/);
      if (m) {
        inFence = true;
        fenceChar = m[1][0];
        fenceLen = m[1].length;
        continue;
      }
      cleanLines.push(line);
    } else {
      const m = line.match(/^[ ]{0,3}(`{3,}|~{3,})[ \t]*$/);
      if (m && m[1][0] === fenceChar && m[1].length >= fenceLen) {
        inFence = false;
        fenceChar = "";
        fenceLen = 0;
      }
    }
  }
  return { masked: cleanLines.join("\n") };
}

export function hasMathDelimiters(markdown: string): boolean {
  const { masked } = maskCodeRegions(markdown);
  if (/\$\$[\s\S]+?\$\$/.test(masked)) return true;
  if (/\\\[[\s\S]+?\\\]/.test(masked)) return true;
  if (/\\\([\s\S]+?\\\)/.test(masked)) return true;
  if (/(^|[^\\$])\$(?!\s)([^$\n]+?)(?<!\s)\$(?!\$)/.test(masked)) return true;
  return false;
}

interface ExtractedMath {
  text: string;
  entries: Map<string, { tex: string; display: boolean }>;
}

function extractMathPlaceholders(markdown: string): ExtractedMath {
  const entries = new Map<string, { tex: string; display: boolean }>();
  let idx = 0;

  const register = (tex: string, display: boolean): string => {
    const key = `EDGEGALLERYMATHTOKEN${idx++}END`;
    entries.set(key, { tex: tex.trim(), display });
    return display ? `\n\n<div class="md-math-placeholder">${key}</div>\n\n` : key;
  };

  const transformed = mapOutsideFences(markdown, (segment) => {
    // Protect inline code spans before matching math delimiters
    const codeSpans: string[] = [];
    let work = segment.replace(/`+[^`]*?`+/g, (code) => {
      const id = `\uE001CODESPAN${codeSpans.length}\uE001`;
      codeSpans.push(code);
      return id;
    });

    work = work.replace(/\$\$([\s\S]+?)\$\$/g, (_, tex: string) => register(tex, true));
    work = work.replace(/\\\[([\s\S]+?)\\\]/g, (_, tex: string) => register(tex, true));
    work = work.replace(/\\\(([\s\S]+?)\\\)/g, (_, tex: string) => register(tex, false));
    work = work.replace(
      /(^|[^\\$])\$(?!\s)([^$\n]+?)(?<!\s)\$(?!\$)/g,
      (full, prefix: string, tex: string) => {
        // Avoid matching single price ranges unless valid math-like tokens exist or standard LaTeX
        if (/^\d[\d,.\s]*$/.test(tex)) return full;
        return `${prefix}${register(tex, false)}`;
      },
    );

    return work.replace(/\uE001CODESPAN(\d+)\uE001/g, (_, iStr: string) => {
      return codeSpans[Number(iStr)] ?? "";
    });
  });

  return { text: transformed, entries };
}

function createMarkdownInstance() {
  const md = new MarkdownIt({
    html: false,
    linkify: true,
    typographer: false,
    breaks: true,
    highlight(str: string, lang: string): string {
      const cleanLang = (lang || "").trim().split(/\s+/)[0].toLowerCase();
      if (cleanLang && hljs.getLanguage(cleanLang)) {
        try {
          return hljs.highlight(str, { language: cleanLang, ignoreIllegals: true }).value;
        } catch {
          // Fall through to escaped plain text
        }
      }
      return md.utils.escapeHtml(str);
    },
  });

  md.renderer.rules.fence = (tokens, idx) => {
    const token = tokens[idx];
    const info = token.info ? token.info.trim() : "";
    const langName = info.split(/\s+/)[0] || "";
    const displayLang = langName || "text";
    const highlighted =
      md.options.highlight?.(token.content, langName, "") ?? md.utils.escapeHtml(token.content);

    return (
      `<div class="md-code-block" data-code-lang="${md.utils.escapeHtml(displayLang)}">` +
      `<div class="md-code-header">` +
      `<span class="md-code-lang">${md.utils.escapeHtml(displayLang)}</span>` +
      `<button type="button" class="md-code-copy-btn" aria-label="Copy code">Copy</button>` +
      `</div>` +
      `<pre><code class="hljs${langName ? ` language-${md.utils.escapeHtml(langName)}` : ""}">${highlighted}</code></pre>` +
      `</div>\n`
    );
  };

  md.renderer.rules.table_open = () => `<div class="md-table-scroll"><table>\n`;
  md.renderer.rules.table_close = () => `</table></div>\n`;

  const defaultLinkOpen = md.renderer.rules.link_open;

  md.renderer.rules.link_open = (tokens, idx, options, env, self) => {
    const token = tokens[idx];
    const hrefIdx = token.attrIndex("href");
    if (hrefIdx >= 0 && token.attrs) {
      const href = String(token.attrs[hrefIdx][1] ?? "");
      if (!/^https?:\/\//i.test(href) && !href.startsWith("mailto:")) {
        token.attrs[hrefIdx][1] = "#";
      }
    }
    token.attrSet("rel", "noopener noreferrer");
    token.attrSet("target", "_blank");
    return defaultLinkOpen
      ? defaultLinkOpen(tokens, idx, options, env, self)
      : self.renderToken(tokens, idx, options);
  };

  return md;
}

const mdRenderer = createMarkdownInstance();

function sanitizeMarkdownHtml(rawHtml: string): string {
  return DOMPurify.sanitize(rawHtml, {
    ALLOWED_TAGS: [
      "p",
      "br",
      "strong",
      "em",
      "del",
      "s",
      "code",
      "pre",
      "blockquote",
      "ul",
      "ol",
      "li",
      "h1",
      "h2",
      "h3",
      "h4",
      "h5",
      "h6",
      "hr",
      "a",
      "table",
      "thead",
      "tbody",
      "tr",
      "th",
      "td",
      "div",
      "span",
      "button",
    ],
    ALLOWED_ATTR: ["href", "target", "rel", "class", "type", "aria-label", "data-code-lang"],
    ALLOW_DATA_ATTR: false,
  });
}

function sanitizeMathHtml(katexHtml: string): string {
  return DOMPurify.sanitize(katexHtml, {
    USE_PROFILES: { html: true, mathMl: true, svg: true },
    ADD_TAGS: ["semantics", "annotation"],
    ADD_ATTR: ["encoding", "xmlns", "style", "aria-hidden", "focusable", "role"],
  });
}

function splitTopLevelHtmlBlocks(html: string): string[] {
  if (!html.trim()) return [];
  if (typeof DOMParser === "undefined") {
    return [html];
  }
  const parser = new DOMParser();
  const doc = parser.parseFromString(`<div>${html}</div>`, "text/html");
  const container = doc.body.firstElementChild;
  if (!container) return [html];

  const blocks: string[] = [];
  for (const child of Array.from(container.children)) {
    const outer = child.outerHTML.trim();
    if (outer) {
      blocks.push(outer);
    }
  }
  if (blocks.length === 0 && container.textContent?.trim()) {
    return [html];
  }
  return blocks;
}

export function renderMarkdown(rawInput: string): RenderedMarkdownResult {
  const repaired = repairMarkdown(rawInput);
  if (!repaired.trim()) {
    return { html: "", blocks: [], usedMath: false };
  }

  const useMath = hasMathDelimiters(repaired);
  let markdownToParse = repaired;
  let mathEntries = new Map<string, { tex: string; display: boolean }>();

  if (useMath) {
    const extracted = extractMathPlaceholders(repaired);
    // Allow our placeholder divs ONLY when extracted internally
    markdownToParse = extracted.text;
    mathEntries = extracted.entries;
  }

  // Note: mdRenderer has html:false so our injected <div> placeholder from extractMath would escape.
  // Replace display math placeholder lines with plain token paragraphs instead so mdRenderer keeps html:false!
  if (useMath) {
    markdownToParse = markdownToParse.replace(
      /<div class="md-math-placeholder">(EDGEGALLERYMATHTOKEN\d+END)<\/div>/g,
      "$1",
    );
  }

  const rawHtml = mdRenderer.render(markdownToParse);
  let safeHtml = sanitizeMarkdownHtml(rawHtml);

  let renderedAnyMath = false;
  if (useMath && mathEntries.size > 0) {
    for (const [token, entry] of mathEntries.entries()) {
      if (!safeHtml.includes(token)) continue;
      const katexOutput = sanitizeMathHtml(
        katex.renderToString(entry.tex, {
          displayMode: entry.display,
          throwOnError: false,
          strict: "ignore",
          trust: false,
        }),
      );
      if (entry.display) {
        safeHtml = safeHtml.replace(
          new RegExp(`<p>${token}</p>|${token}`, "g"),
          `<div class="md-math-block">${katexOutput}</div>`,
        );
      } else {
        safeHtml = safeHtml.replace(token, katexOutput);
      }
      renderedAnyMath = true;
    }
  }

  const blocks = splitTopLevelHtmlBlocks(safeHtml);
  return {
    html: safeHtml,
    blocks,
    usedMath: renderedAnyMath,
  };
}
