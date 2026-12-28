import type { TaskBadgeColor, TaskBadgeShape, TaskGlyphId } from "../components/Icons";

export interface GalleryTaskDef {
  id: string;
  label: string;
  description: string;
  defaultModelCount: number;
  shape: TaskBadgeShape;
  color: TaskBadgeColor;
  glyph: TaskGlyphId;
  supportedV1: boolean;
}

export interface FeaturedCardDef {
  id: string;
  taskId: string;
  title: string;
  description: string;
  shape: TaskBadgeShape;
  color: TaskBadgeColor;
  glyph: TaskGlyphId;
  supportedV1: boolean;
}

export const FEATURED_CARDS: FeaturedCardDef[] = [
  {
    id: "featured_chat",
    taskId: "llm_chat",
    title: "AI Chat",
    description: "Multi-turn conversations with on-device Gemma models over USB.",
    shape: "circle",
    color: "red",
    glyph: "forum",
    supportedV1: true,
  },
  {
    id: "featured_prompt_lab",
    taskId: "llm_prompt_lab",
    title: "Prompt Lab",
    description: "Single-turn prompt engineering with system instructions and sampler controls.",
    shape: "pantegon",
    color: "blue",
    glyph: "widgets",
    supportedV1: true,
  },
];

export const GALLERY_TASKS: GalleryTaskDef[] = [
  {
    id: "llm_chat",
    label: "AI Chat",
    description: "Chat with an on-device LLM",
    defaultModelCount: 7,
    shape: "circle",
    color: "red",
    glyph: "forum",
    supportedV1: true,
  },
  {
    id: "llm_prompt_lab",
    label: "Prompt Lab",
    description: "Single-turn use cases",
    defaultModelCount: 7,
    shape: "pantegon",
    color: "blue",
    glyph: "widgets",
    supportedV1: true,
  },
  {
    id: "llm_tiny_garden",
    label: "Tiny Garden",
    description: "Use natural language to plant",
    defaultModelCount: 1,
    shape: "four_circle",
    color: "yellow",
    glyph: "local_florist",
    supportedV1: false,
  },
];

export interface ModelPreviewItem {
  id: string;
  name: string;
  repo: string;
  sizeLabel: string;
  minRamLabel: string;
  tasks: string[];
  recommendedA22: boolean;
  status: "not_downloaded" | "downloading" | "downloaded" | "loaded";
  progressPct?: number;
  shape: TaskBadgeShape;
  color: TaskBadgeColor;
  glyph: TaskGlyphId;
}

export const MODEL_PREVIEW_ITEMS: ModelPreviewItem[] = [
  {
    id: "Gemma3-1B-IT",
    name: "Gemma3-1B-IT",
    repo: "litert-community/Gemma3-1B-IT",
    sizeLabel: "529 MB",
    minRamLabel: "4 GB RAM",
    tasks: ["llm_chat", "llm_prompt_lab"],
    recommendedA22: true,
    status: "downloaded",
    shape: "circle",
    color: "red",
    glyph: "forum",
  },
  {
    id: "Qwen2.5-1.5B-Instruct",
    name: "Qwen2.5-1.5B-Instruct",
    repo: "litert-community/Qwen2.5-1.5B-Instruct",
    sizeLabel: "1.51 GB",
    minRamLabel: "4 GB RAM",
    tasks: ["llm_chat", "llm_prompt_lab"],
    recommendedA22: true,
    status: "downloading",
    progressPct: 62,
    shape: "pantegon",
    color: "blue",
    glyph: "widgets",
  },
  {
    id: "DeepSeek-R1-Distill-Qwen-1.5B",
    name: "DeepSeek-R1-Distill-Qwen-1.5B",
    repo: "litert-community/DeepSeek-R1-Distill-Qwen-1.5B",
    sizeLabel: "1.62 GB",
    minRamLabel: "6 GB RAM",
    tasks: ["llm_chat", "llm_prompt_lab"],
    recommendedA22: true,
    status: "not_downloaded",
    shape: "double_circle",
    color: "green",
    glyph: "agent",
  },
  {
    id: "Gemma-3n-E2B-it",
    name: "Gemma-3n-E2B-it",
    repo: "google/gemma-3n-E2B-it-litert-lm",
    sizeLabel: "2.92 GB",
    minRamLabel: "8 GB RAM",
    tasks: ["llm_chat", "llm_prompt_lab"],
    recommendedA22: false,
    status: "not_downloaded",
    shape: "four_circle",
    color: "yellow",
    glyph: "local_florist",
  },
];
