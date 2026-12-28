import React, { useEffect, useState } from "react";

interface SplashOverlayProps {
  onComplete: () => void;
}

const TOTAL_SPLASH_MS = 1000;
const EXIT_FADE_START_MS = 720;

export function shouldSkipSplash(): boolean {
  if (typeof window === "undefined") return true;
  if (new URLSearchParams(window.location.search).get("nosplash") === "1") {
    return true;
  }
  return Boolean(window.matchMedia?.("(prefers-reduced-motion: reduce)").matches);
}

export const SplashOverlay: React.FC<SplashOverlayProps> = ({ onComplete }) => {
  const [fadingOut, setFadingOut] = useState(false);

  useEffect(() => {
    if (shouldSkipSplash()) {
      onComplete();
      return;
    }

    const fadeTimer = window.setTimeout(() => {
      setFadingOut(true);
    }, EXIT_FADE_START_MS);

    const doneTimer = window.setTimeout(() => {
      onComplete();
    }, TOTAL_SPLASH_MS);

    return () => {
      window.clearTimeout(fadeTimer);
      window.clearTimeout(doneTimer);
    };
  }, [onComplete]);

  return (
    <div
      className={`splash-overlay${fadingOut ? " fading-out" : ""}`}
      role="presentation"
      aria-hidden="true"
    >
      <div className="splash-icon-box" style={{ display: "flex", flexDirection: "column", alignItems: "center", gap: 14 }}>
        <svg
          className="splash-vector"
          width={96}
          height={96}
          viewBox="0 0 128 128"
          fill="none"
          aria-hidden="true"
        >
          <rect width="128" height="128" rx="30" fill="#0B474C" />
          <path
            d="M44 82L84 46"
            stroke="#5EEAD4"
            strokeWidth="12"
            strokeLinecap="round"
            strokeDasharray="60"
            strokeDashoffset="60"
          >
            <animate
              attributeName="stroke-dashoffset"
              from="60"
              to="0"
              dur="0.48s"
              begin="0.16s"
              fill="freeze"
              calcMode="spline"
              keySplines="0.2 0 0 1"
            />
          </path>
          <g>
            <animateTransform
              attributeName="transform"
              type="scale"
              from="0.6"
              to="1"
              dur="0.35s"
              fill="freeze"
              additive="sum"
            />
            <circle cx="44" cy="82" r="18" fill="#14B8A6" stroke="#CCFBF1" strokeWidth="4" />
            <circle cx="44" cy="82" r="6" fill="#FFFFFF" />
          </g>
          <g>
            <animateTransform
              attributeName="transform"
              type="scale"
              from="0.6"
              to="1"
              dur="0.35s"
              begin="0.08s"
              fill="freeze"
              additive="sum"
            />
            <circle cx="84" cy="46" r="18" fill="#0E7490" stroke="#CFFAFE" strokeWidth="4" />
            <circle cx="84" cy="46" r="6" fill="#FFFFFF" />
          </g>
        </svg>
        <span
          style={{
            fontFamily: "var(--font-sans)",
            fontSize: 20,
            fontWeight: 700,
            letterSpacing: "-0.02em",
            color: "var(--md-on-surface)",
          }}
        >
          EdgeLink
        </span>
      </div>
    </div>
  );
};
