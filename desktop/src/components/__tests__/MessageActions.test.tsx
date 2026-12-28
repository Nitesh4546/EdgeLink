import { afterEach, describe, expect, it, vi } from "vitest";
import { act, cleanup, fireEvent, render, screen } from "@testing-library/react";
import { AgentMessageActions, UserMessageActions } from "../MessageActions";

describe("MessageActions", () => {
  afterEach(() => {
    cleanup();
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it("copies raw markdown and shows Copied feedback for 1.5s", async () => {
    vi.useFakeTimers();
    const writeText = vi.fn().mockResolvedValue(undefined);
    Object.assign(navigator, {
      clipboard: { writeText },
    });

    const rawMarkdown = "## Title\n\n```ts\nconst x = 1;\n```";
    render(
      <AgentMessageActions
        markdownText={rawMarkdown}
        canRegenerate={true}
        onRegenerate={vi.fn()}
      />,
    );

    const copyBtn = screen.getByRole("button", { name: "Copy response" });
    await act(async () => {
      fireEvent.click(copyBtn);
    });

    expect(writeText).toHaveBeenCalledWith(rawMarkdown);
    expect(screen.getByRole("status").textContent).toBe("Copied");
    expect(copyBtn.contains(screen.getByRole("status"))).toBe(true);
    expect(document.querySelector(".msg-copied-tooltip")).toBeNull();

    act(() => {
      vi.advanceTimersByTime(1500);
    });
    expect(screen.queryByRole("status")).toBeNull();
  });

  it("falls back to execCommand copy when navigator.clipboard rejects", async () => {
    const writeText = vi.fn().mockRejectedValue(new Error("denied"));
    Object.assign(navigator, {
      clipboard: { writeText },
    });
    const execCommand = vi.fn().mockReturnValue(true);
    document.execCommand = execCommand;

    render(<UserMessageActions promptText="Hello model" />);

    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: "Copy prompt" }));
    });

    expect(execCommand).toHaveBeenCalledWith("copy");
    expect(screen.getByRole("status").textContent).toBe("Copied");
  });

  it("triggers regenerate callback when clicked", () => {
    const onRegenerate = vi.fn();
    render(
      <AgentMessageActions
        markdownText="Answer"
        canRegenerate={true}
        onRegenerate={onRegenerate}
      />,
    );

    fireEvent.click(screen.getByRole("button", { name: "Regenerate response" }));
    expect(onRegenerate).toHaveBeenCalledTimes(1);
  });

  it("displays thinking and total response duration alongside copy button", () => {
    render(
      <AgentMessageActions
        markdownText="Answer"
        canRegenerate={false}
        durationMs={3400}
        ttftMs={1200}
      />,
    );
    expect(screen.getByLabelText("Response time").textContent).toBe("Thought 1.2s · 3.4s");
  });
});
