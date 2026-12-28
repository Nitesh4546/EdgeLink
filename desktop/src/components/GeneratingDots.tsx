import React from "react";

export type GenerationStage = "waiting" | "thinking";

interface GeneratingDotsProps {
  stage: GenerationStage;
}

const EDGELINK_DOTS = [
  { name: "teal", color: "#0F766E", delay: "0ms" },
  { name: "cyan", color: "#0E7490", delay: "120ms" },
  { name: "indigo", color: "#4338CA", delay: "240ms" },
  { name: "mint", color: "#14B8A6", delay: "360ms" },
];

export const GeneratingDots: React.FC<GeneratingDotsProps> = ({ stage }) => {
  const label = stage === "waiting" ? "Waiting for the phone" : "Thinking";

  return (
    <div className="gen-indicator" role="status" aria-live="polite" aria-label={label}>
      <span className="gen-dots-track" aria-hidden="true">
        {EDGELINK_DOTS.map((dot) => (
          <span
            key={dot.name}
            className="gen-dot"
            style={
              {
                "--dot-color": dot.color,
                "--dot-delay": dot.delay,
              } as React.CSSProperties
            }
          />
        ))}
      </span>
      <span className="gen-dot-reduced" aria-hidden="true" />
      <span className="gen-label">{label}</span>
    </div>
  );
};
