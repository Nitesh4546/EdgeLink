import React, { useMemo, useRef } from "react";
import { invoke } from "@tauri-apps/api/core";
import { renderMarkdown } from "../utils/markdown";

interface MarkdownContentProps {
  text: string;
  thinking?: string;
  animateReveal?: boolean;
}

function isTauriRuntime(): boolean {
  return typeof window !== "undefined" && "__TAURI_INTERNALS__" in window;
}

export const MarkdownContent: React.FC<MarkdownContentProps> = ({
  text,
  thinking,
  animateReveal = false,
}) => {
  const containerRef = useRef<HTMLDivElement | null>(null);
  const rendered = useMemo(() => renderMarkdown(text), [text]);

  const handleInteraction = (e: React.MouseEvent<HTMLDivElement>) => {
    const target = e.target as HTMLElement | null;
    if (!target) return;

    const copyBtn = target.closest<HTMLButtonElement>(".md-code-copy-btn");
    if (copyBtn) {
      e.preventDefault();
      const codeBlock = copyBtn.closest(".md-code-block");
      const codeText = codeBlock?.querySelector("pre code")?.textContent ?? "";
      if (codeText && navigator.clipboard?.writeText) {
        void navigator.clipboard.writeText(codeText).then(() => {
          copyBtn.textContent = "Copied";
          copyBtn.classList.add("copied");
          window.setTimeout(() => {
            copyBtn.textContent = "Copy";
            copyBtn.classList.remove("copied");
          }, 1500);
        });
      }
      return;
    }

    const link = target.closest<HTMLAnchorElement>("a[href]");
    if (link) {
      const href = link.getAttribute("href") ?? "";
      e.preventDefault();
      if (!/^https?:\/\//i.test(href)) return;
      if (isTauriRuntime()) {
        void invoke("open_external_url", { url: href }).catch((err) => {
          console.error("Failed to open external link:", err);
        });
      } else {
        window.open(href, "_blank", "noopener,noreferrer");
      }
    }
  };

  // Cap staggered reveal delay to keep long replies <= ~1.2s total reveal window
  const blockCount = rendered.blocks.length;
  const stepMs =
    blockCount <= 1 ? 0 : Math.min(50, Math.floor(900 / Math.max(1, blockCount - 1)));

  return (
    <div ref={containerRef} className="md-root" onClick={handleInteraction}>
      {thinking && (
        <details className="md-thinking-details">
          <summary>Thought process</summary>
          <div className="md-thinking-body">{thinking}</div>
        </details>
      )}
      <div className={`md-blocks ${animateReveal ? "is-revealing" : ""}`}>
        {rendered.blocks.map((blockHtml, index) => (
          <div
            key={`${index}-${blockHtml.length}`}
            className={`md-block-item ${animateReveal ? "md-reveal-item" : ""}`}
            style={
              animateReveal
                ? ({ "--reveal-delay": `${index * stepMs}ms` } as React.CSSProperties)
                : undefined
            }
            dangerouslySetInnerHTML={{ __html: blockHtml }}
          />
        ))}
      </div>
    </div>
  );
};
