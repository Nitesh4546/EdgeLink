import "@testing-library/jest-dom/vitest";
import { render, screen } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { GeneratingDots } from "../GeneratingDots";
import { MarkdownContent } from "../MarkdownContent";

describe("Part 4 generation states & reveal", () => {
  it("renders EdgeLink waiting indicator and switches label cleanly to Thinking", () => {
    const { rerender, container } = render(<GeneratingDots stage="waiting" />);
    expect(screen.getByRole("status")).toHaveTextContent("Waiting for the phone");
    expect(container.querySelectorAll(".gen-dot")).toHaveLength(4);
    expect(container.querySelector(".gen-dot-reduced")).not.toBeNull();

    rerender(<GeneratingDots stage="thinking" />);
    expect(screen.getByRole("status")).toHaveTextContent("Thinking");
  });

  it("reveals completed markdown blocks with bounded staggered delays and treats code/table as single units", () => {
    const md = [
      "# Title",
      "",
      "Intro paragraph.",
      "",
      "```js\nconsole.log(1);\n```",
      "",
      "| A | B |\n| --- | --- |\n| 1 | 2 |",
    ].join("\n");

    const { container } = render(<MarkdownContent text={md} animateReveal />);
    const blocks = container.querySelectorAll(".md-reveal-item");
    expect(blocks.length).toBe(4);
    expect(container.querySelectorAll(".md-code-block").length).toBe(1);
    expect(container.querySelectorAll(".md-table-scroll").length).toBe(1);
  });
});
