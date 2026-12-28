import React, { useEffect, useRef, useState } from "react";
import { copyTextToClipboard } from "../utils/clipboard";

const COPIED_RESET_MS = 1500;

/** Material Rounded ContentCopy icon matching Android Icons.Rounded.ContentCopy */
const MaterialCopyIcon: React.FC = () => (
  <svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
    <path d="M15 1H4c-1.1 0-2 .9-2 2v13c0 .55.45 1 1 1s1-.45 1-1V4c0-.55.45-1 1-1h10c.55 0 1-.45 1-1s-.45-1-1-1zm4 4H8c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h11c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm-1 16H9c-.55 0-1-.45-1-1V8c0-.55.45-1 1-1h9c.55 0 1 .45 1 1v12c0 .55-.45 1-1 1z" />
  </svg>
);

/** Material Rounded Check icon */
const MaterialCheckIcon: React.FC = () => (
  <svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
    <path d="M9 16.17 5.53 12.7a.996.996 0 1 0-1.41 1.41l4.18 4.18c.39.39 1.02.39 1.41 0L20.29 7.71a.996.996 0 1 0-1.41-1.41L9 16.17z" />
  </svg>
);

/** Material Rounded Refresh icon matching Android Icons.Rounded.Refresh */
const MaterialRefreshIcon: React.FC = () => (
  <svg width="16" height="16" viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
    <path d="M17.65 6.35a7.958 7.958 0 0 0-6.48-2.31c-3.67.37-6.69 3.35-7.1 7.02C3.52 15.91 7.27 20 12 20a7.98 7.98 0 0 0 7.21-4.56c.32-.67-.16-1.44-.9-1.44-.37 0-.72.2-.88.53a5.994 5.994 0 0 1-6.8 3.31c-2.22-.49-4.01-2.3-4.48-4.52A6.002 6.002 0 0 1 12 6c1.66 0 3.14.69 4.22 1.78l-1.51 1.51c-.63.63-.19 1.71.7 1.71H19c.55 0 1-.45 1-1V6.41c0-.89-1.08-1.34-1.71-.71l-.64.65z" />
  </svg>
);

interface CopyButtonProps {
  text: string;
  ariaLabel: string;
}

export const CopyMessageButton: React.FC<CopyButtonProps> = ({ text, ariaLabel }) => {
  const [copied, setCopied] = useState(false);
  const timerRef = useRef<number | null>(null);

  useEffect(() => {
    return () => {
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current);
      }
    };
  }, []);

  const handleCopy = async () => {
    const ok = await copyTextToClipboard(text);
    if (!ok) return;
    if (timerRef.current !== null) {
      window.clearTimeout(timerRef.current);
    }
    setCopied(true);
    timerRef.current = window.setTimeout(() => {
      setCopied(false);
      timerRef.current = null;
    }, COPIED_RESET_MS);
  };

  return (
    <span className="msg-action-wrap">
      <button
        type="button"
        className={`msg-action-btn ${copied ? "is-copied" : ""}`}
        aria-label={copied ? "Copied" : ariaLabel}
        title={copied ? "Copied" : ariaLabel}
        onClick={() => void handleCopy()}
      >
        {copied ? (
          <>
            <MaterialCheckIcon />
            <span className="msg-copied-label" role="status">
              Copied
            </span>
          </>
        ) : (
          <MaterialCopyIcon />
        )}
      </button>
    </span>
  );
};

interface AgentMessageActionsProps {
  markdownText: string;
  canRegenerate: boolean;
  regenerateDisabled?: boolean;
  onRegenerate?: () => void;
  durationMs?: number;
  ttftMs?: number | null;
}

function formatDurationSeconds(ms: number): string {
  if (ms < 1000) return `${Math.max(1, Math.round(ms))}ms`;
  return `${(ms / 1000).toFixed(1)}s`;
}

export const AgentMessageActions: React.FC<AgentMessageActionsProps> = ({
  markdownText,
  canRegenerate,
  regenerateDisabled = false,
  onRegenerate,
  durationMs,
  ttftMs,
}) => {
  const timingLabel =
    durationMs != null && durationMs > 0
      ? ttftMs != null && ttftMs > 0
        ? `Thought ${formatDurationSeconds(ttftMs)} · ${formatDurationSeconds(durationMs)}`
        : `Responded in ${formatDurationSeconds(durationMs)}`
      : null;

  return (
    <div className="message-actions-row agent-msg-actions" role="group" aria-label="Response actions">
      {markdownText.length > 0 && (
        <CopyMessageButton text={markdownText} ariaLabel="Copy response" />
      )}
      {canRegenerate && onRegenerate && (
        <button
          type="button"
          className="msg-action-btn"
          aria-label="Regenerate response"
          title={regenerateDisabled ? "Load model on connected phone to regenerate" : "Regenerate response"}
          disabled={regenerateDisabled}
          onClick={onRegenerate}
        >
          <MaterialRefreshIcon />
        </button>
      )}
      {timingLabel && (
        <span className="msg-timing-badge" aria-label="Response time">
          {timingLabel}
        </span>
      )}
    </div>
  );
};

export const UserMessageActions: React.FC<{ promptText: string }> = ({ promptText }) => (
  <div className="message-actions-row user-msg-actions" role="group" aria-label="Prompt actions">
    <CopyMessageButton text={promptText} ariaLabel="Copy prompt" />
  </div>
);
