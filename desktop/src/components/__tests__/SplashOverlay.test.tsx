import { describe, expect, it, vi } from "vitest";
import { render } from "@testing-library/react";
import { SplashOverlay, shouldSkipSplash } from "../SplashOverlay";

describe("SplashOverlay", () => {
  it("skips splash when prefers-reduced-motion matches", () => {
    const originalMatchMedia = window.matchMedia;
    window.matchMedia = vi.fn().mockReturnValue({ matches: true }) as unknown as typeof window.matchMedia;
    expect(shouldSkipSplash()).toBe(true);

    const onComplete = vi.fn();
    render(<SplashOverlay onComplete={onComplete} />);
    expect(onComplete).toHaveBeenCalledTimes(1);

    window.matchMedia = originalMatchMedia;
  });

  it("renders EdgeLink splash vector SVG when motion is enabled", () => {
    const originalMatchMedia = window.matchMedia;
    window.matchMedia = vi.fn().mockReturnValue({ matches: false }) as unknown as typeof window.matchMedia;
    const onComplete = vi.fn();
    const { container } = render(<SplashOverlay onComplete={onComplete} />);
    expect(container.querySelector("svg.splash-vector")).not.toBeNull();
    expect(container.querySelectorAll("circle")).toHaveLength(4);
    window.matchMedia = originalMatchMedia;
  });
});
