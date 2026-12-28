import { describe, expect, it } from "vitest";
import {
  extractThinkingAndCleanText,
  hasMathDelimiters,
  renderMarkdown,
  repairMarkdown,
} from "../markdown";

describe("markdown rendering & repair", () => {
  it("renders nested ordered and unordered lists cleanly", () => {
    const src = [
      "1. First item",
      "   - Nested bullet A",
      "   - Nested bullet B",
      "     1. Deep numbered step",
      "2. Second item",
    ].join("\n");

    const res = renderMarkdown(src);
    expect(res.usedMath).toBe(false);
    expect(res.html).toContain("<ol>");
    expect(res.html).toContain("<ul>");
    expect(res.html).toContain("Nested bullet A");
    expect(res.html).toContain("Deep numbered step");

    const doc = new DOMParser().parseFromString(res.html, "text/html");
    const nestedOl = doc.querySelector("ol > li > ul > li > ol");
    expect(nestedOl).not.toBeNull();
  });

  it("renders horizontally scrollable tables and repairs missing trailing pipes/cells", () => {
    const brokenTable = [
      "| Model | RAM | Tokens |",
      "| --- | ---",
      "| Gemma3-1B-IT | 1153 MB",
      "| Qwen2.5-1.5B | 1400 MB | 1024 |",
    ].join("\n");

    const repaired = repairMarkdown(brokenTable);
    expect(repaired).toContain("| --- | --- | --- |");
    expect(repaired).toContain("| Gemma3-1B-IT | 1153 MB |  |");

    const res = renderMarkdown(brokenTable);
    expect(res.html).toContain('class="md-table-scroll"');
    const doc = new DOMParser().parseFromString(res.html, "text/html");
    expect(doc.querySelectorAll("table thead th").length).toBe(3);
    expect(doc.querySelectorAll("table tbody tr").length).toBe(2);
    expect(doc.querySelectorAll("table tbody tr:first-child td").length).toBe(3);
  });

  it("repairs unclosed code fences, applies highlight.js classes, and adds language label + Copy button", () => {
    const unclosed = "```typescript\nconst x: number = 42;\nconsole.log(x);";
    const repaired = repairMarkdown(unclosed);
    expect(repaired.trim().endsWith("```")).toBe(true);

    const res = renderMarkdown(unclosed);
    expect(res.html).toContain('class="md-code-block"');
    expect(res.html).toContain('<span class="md-code-lang">typescript</span>');
    expect(res.html).toContain('class="md-code-copy-btn"');
    expect(res.html).toContain("hljs");
    expect(res.html).toContain("42");
  });

  it("renders mixed markdown (headings, blockquotes, links, hr, inline code) and strips XSS", () => {
    const mixed = [
      "## Summary",
      "",
      "Use **bold**, *italic*, and `inline_code` with a [Google](https://google.com) link.",
      "",
      "> Important note here",
      "",
      "---",
      "",
      '<script>alert("xss")</script>',
      "[Bad JS](javascript:alert(1))",
    ].join("\n");

    const res = renderMarkdown(mixed);
    expect(res.usedMath).toBe(false);
    expect(res.html).toContain("<h2>Summary</h2>");
    expect(res.html).toContain("<strong>bold</strong>");
    expect(res.html).toContain("<em>italic</em>");
    expect(res.html).toContain("<code>inline_code</code>");
    expect(res.html).toContain("<blockquote>");
    expect(res.html).toContain("<hr>");
    expect(res.html).toContain('href="https://google.com"');
    expect(res.html).toContain('target="_blank"');
    expect(res.html).not.toContain("<script");
    const doc = new DOMParser().parseFromString(res.html, "text/html");
    expect(doc.querySelectorAll("script").length).toBe(0);
    expect(doc.querySelectorAll('a[href^="javascript:"]').length).toBe(0);
  });

  it("only invokes KaTeX when math delimiters appear outside code", () => {
    const nonMath = "Price is $10 and bash var is `$PATH`.\n```bash\necho $HOME\n```";
    expect(hasMathDelimiters(nonMath)).toBe(false);
    expect(renderMarkdown(nonMath).usedMath).toBe(false);

    const withMath = "Inline $E = mc^2$ and block:\n$$\n\\sum_{i=1}^{n} i = \\frac{n(n+1)}{2}\n$$";
    expect(hasMathDelimiters(withMath)).toBe(true);
    const res = renderMarkdown(withMath);
    expect(res.usedMath).toBe(true);
    expect(res.html).toContain("katex");
  });

  it("strips control tokens and isolates thinking sections separately", () => {
    const raw =
      "<start_of_turn>model\n<think>Plan step 1\nPlan step 2</think>\nFinal **answer**.<ctrl100><end_of_turn>";
    const cleaned = extractThinkingAndCleanText(raw, "Extra trace");
    expect(cleaned.thinking).toContain("Extra trace");
    expect(cleaned.thinking).toContain("Plan step 1");
    expect(cleaned.text).toBe("Final **answer**.");
    expect(cleaned.text).not.toContain("<ctrl");
    expect(cleaned.text).not.toContain("<think>");
  });
});
