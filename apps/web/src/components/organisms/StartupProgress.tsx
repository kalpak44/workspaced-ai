import { useState } from "react";
import { Check, Circle, LoaderCircle } from "lucide-react";
import type { StartupStep } from "../../hooks/useWorkspaces";

/** "PREPARING" stands for the time before the VM manager has a step to report. */
type Step = StartupStep | "PREPARING";

const LABELS: Record<Step, string> = {
  PREPARING: "Preparing your cloud computer",
  BOOTING: "Booting the VM",
  RESTARTING: "Restarting the workspace",
  SUPERVISOR_CHECK: "Checking the supervisor",
  SUPERVISOR_UPDATE: "Applying supervisor updates",
  HARNESS_INSTALL: "Installing the assistant",
  HARNESS_PREPARE: "Preparing the assistant",
  PROFILE_CHECK: "Checking the AI connector profile",
};

const ROW = {
  done: "border-zinc-200 bg-white text-zinc-500 dark:border-zinc-800 dark:bg-zinc-900 dark:text-zinc-400",
  active: "border-amber-300 bg-amber-50 font-medium text-zinc-900 shadow-sm dark:border-amber-700 dark:bg-amber-950/40 dark:text-zinc-100",
  pending: "border-dashed border-zinc-200 text-zinc-400 dark:border-zinc-800 dark:text-zinc-500",
} as const;

const AFTER_BOOT: readonly Step[] = ["SUPERVISOR_CHECK", "SUPERVISOR_UPDATE", "HARNESS_INSTALL", "HARNESS_PREPARE", "PROFILE_CHECK"];
const START: readonly Step[] = ["PREPARING", "BOOTING", ...AFTER_BOOT];
const RESTART: readonly Step[] = ["RESTARTING", ...AFTER_BOOT];

/**
 * The startup steps as a checklist: everything before the current step is done. The supervisor
 * may report a step again after updating itself, so the list only ever moves forward until the
 * workspace leaves INITIALIZING and this unmounts. Switching to the restart list starts over.
 */
export function StartupProgress({ step, restarting }: { readonly step?: StartupStep | null; readonly restarting: boolean }) {
  const steps = restarting ? RESTART : START;
  const reported = step ? steps.indexOf(step) : -1;
  const [furthest, setFurthest] = useState({ steps, index: 0 });
  const kept = furthest.steps === steps ? furthest.index : 0;
  const current = Math.max(kept, reported, 0);
  if (furthest.steps !== steps || current !== furthest.index) {
    setFurthest({ steps, index: current });
  }

  return (
    <div className="w-full max-w-sm space-y-3">
      <div
        role="progressbar"
        aria-label="Startup progress"
        aria-valuemin={0}
        aria-valuemax={steps.length}
        aria-valuenow={current}
        className="h-1.5 w-full overflow-hidden rounded-full bg-zinc-100 dark:bg-zinc-800"
      >
        <div className="h-full rounded-full bg-amber-400 transition-[width] duration-500 dark:bg-amber-500" style={{ width: `${((current + 0.5) / steps.length) * 100}%` }} />
      </div>
      <ol aria-label="Startup steps" className="space-y-1.5 text-left text-sm">
        {steps.map((s, i) => {
          const state = i < current ? "done" : i === current ? "active" : "pending";
          return (
            <li key={s} aria-current={state === "active" ? "step" : undefined} className={`flex items-center gap-2.5 rounded-lg border px-3 py-2 transition-colors ${ROW[state]}`}>
              {state === "done" && <Check aria-hidden className="size-4 shrink-0 text-emerald-600 dark:text-emerald-400" />}
              {state === "active" && <LoaderCircle aria-hidden className="size-4 shrink-0 text-amber-600 motion-safe:animate-spin dark:text-amber-400" />}
              {state === "pending" && <Circle aria-hidden className="size-4 shrink-0 text-zinc-300 dark:text-zinc-600" />}
              <span className="min-w-0 flex-1">{LABELS[s]}</span>
              <span className={`shrink-0 text-xs ${state === "active" ? "font-medium text-amber-700 dark:text-amber-400" : "text-zinc-400 dark:text-zinc-500"}`}>
                {state === "done" ? "Done" : state === "active" ? "In progress" : ""}
              </span>
            </li>
          );
        })}
      </ol>
    </div>
  );
}
