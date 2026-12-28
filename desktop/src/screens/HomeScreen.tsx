import React from "react";
import { RefreshCw } from "lucide-react";
import { TaskBadgeIcon } from "../components/Icons";
import { FEATURED_CARDS, GALLERY_TASKS, type GalleryTaskDef } from "../data/galleryCatalog";
import type { ConnectionSnapshot, TaskSummaryDto, TasksResponse } from "../types";

interface HomeScreenProps {
  snapshot: ConnectionSnapshot | null;
  tasksData: TasksResponse | null;
  loadingTasks: boolean;
  enableAnimation?: boolean;
  onRefreshTasks: () => void;
  onSelectSupportedTask: (taskId: string, sourceElement?: HTMLElement | null) => void;
}

const STYLE_BY_TASK_ID = new Map<string, GalleryTaskDef>(
  GALLERY_TASKS.map((t) => [t.id, t]),
);

const DEFAULT_TASK_VISUAL = {
  shape: "circle" as const,
  color: "blue" as const,
  glyph: "forum" as const,
};

export const HomeScreen: React.FC<HomeScreenProps> = ({
  snapshot,
  tasksData,
  loadingTasks,
  enableAnimation = true,
  onRefreshTasks,
  onSelectSupportedTask,
}) => {
  const isConnected = snapshot?.phase === "connected";
  const rawLiveTasks = tasksData?.tasks ?? null;
  const liveTasks = rawLiveTasks
    ? rawLiveTasks.filter((t) => STYLE_BY_TASK_ID.has(t.id))
    : null;
  const hasLiveTasks = Boolean(liveTasks && liveTasks.length > 0);
  const liveTaskMap = new Map<string, TaskSummaryDto>(
    (hasLiveTasks ? liveTasks! : []).map((t) => [t.id, t]),
  );

  const supportedSet = hasLiveTasks
    ? new Set(liveTasks!.filter((t) => t.supported).map((t) => t.id))
    : new Set(snapshot?.lastStatus?.supportedTasks ?? ["llm_chat", "llm_prompt_lab"]);

  const displayTasks = hasLiveTasks
    ? liveTasks!.map((t) => {
        const visual = STYLE_BY_TASK_ID.get(t.id) ?? DEFAULT_TASK_VISUAL;
        return {
          id: t.id,
          label: t.label,
          description: t.shortDescription || t.description,
          modelCount: t.modelCount,
          supported: t.supported,
          unsupportedReason: t.unsupportedReason,
          shape: visual.shape,
          color: visual.color,
          glyph: visual.glyph,
        };
      })
    : GALLERY_TASKS.map((t) => {
        const remoteStatusMap = new Map(
          (snapshot?.lastStatus?.unsupportedTasks ?? []).map((u) => [u.id, u]),
        );
        const remoteInfo = remoteStatusMap.get(t.id);
        return {
          id: t.id,
          label: t.label,
          description: t.description,
          modelCount:
            remoteInfo && remoteInfo.modelCount > 0
              ? remoteInfo.modelCount
              : t.defaultModelCount,
          supported: supportedSet.has(t.id),
          unsupportedReason: remoteInfo?.unsupportedReason ?? null,
          shape: t.shape,
          color: t.color,
          glyph: t.glyph,
        };
      });

  return (
    <div className={`centered-home ${enableAnimation ? "home-animated" : ""}`}>
      <section className="home-hero">
        <div className="home-hero-row">
          <div>
            <h1 className="page-title home-title-reveal">EdgeLink</h1>
            <p className="muted home-intro-reveal" style={{ margin: "4px 0 0" }}>
              Run AI models on a spare phone, controlled from your laptop.
            </p>
          </div>
          {isConnected && (
            <button
              type="button"
              className="m3-btn tonal sm"
              onClick={onRefreshTasks}
              disabled={loadingTasks}
            >
              <RefreshCw size={14} />
              {loadingTasks ? "Refreshing..." : "Refresh"}
            </button>
          )}
        </div>
      </section>

      <section className="featured-grid home-section-reveal" aria-label="Primary workflows">
        {FEATURED_CARDS.map((card, cardIdx) => {
          const live = liveTaskMap.get(card.taskId);
          const supported = live ? live.supported : supportedSet.has(card.taskId);
          return (
            <button
              key={card.id}
              type="button"
              data-task-card-key={card.id}
              data-task-card-id={card.taskId}
              className={`m3-card interactive featured-card task-card-stagger ${supported ? "" : "unsupported"}`}
              style={{ "--card-index": cardIdx } as React.CSSProperties}
              onClick={(e) => {
                if (supported) onSelectSupportedTask(card.taskId, e.currentTarget);
              }}
              aria-disabled={!supported}
            >
              <TaskBadgeIcon
                shape={card.shape}
                color={card.color}
                glyph={card.glyph}
                size={44}
              />
              <div className="featured-card-body">
                <div className="featured-card-title-row">
                  <span className="featured-card-title">
                    {live?.label ?? card.title}
                  </span>
                </div>
                <div className="featured-card-desc">
                  {supported
                    ? live?.description || card.description
                    : "Available directly on phone"}
                </div>
              </div>
            </button>
          );
        })}
      </section>

      <h2 className="section-heading home-section-reveal">All tasks</h2>

      <section className="usecases-grid" aria-label="All tasks">
        {displayTasks.map((task, idx) => {
          const countLabel = task.supported
            ? `${task.modelCount} ${task.modelCount === 1 ? "model" : "models"}`
            : "Phone only";

          return (
            <button
              key={task.id}
              type="button"
              data-task-card-key={task.id}
              data-task-card-id={task.id}
              className={`m3-card interactive task-card task-card-stagger ${task.supported ? "" : "unsupported"}`}
              style={{ "--card-index": idx + FEATURED_CARDS.length } as React.CSSProperties}
              onClick={(e) => {
                if (task.supported) onSelectSupportedTask(task.id, e.currentTarget);
              }}
              aria-disabled={!task.supported}
            >
              <div className="task-card-top">
                <TaskBadgeIcon
                  shape={task.shape}
                  color={task.color}
                  glyph={task.glyph}
                  size={40}
                />
              </div>

              <div>
                <div className="task-card-meta">{countLabel}</div>
                <div className="task-card-title">{task.label}</div>
                <div className="task-card-desc">{task.description}</div>
              </div>
            </button>
          );
        })}
      </section>
    </div>
  );
};
