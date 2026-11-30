import { ProgressBar } from "../atoms/ProgressBar";
/** One shared budget bar for the demo banner and the protected default connector. */
export function TrialBudgetProgress({ remaining, loading = false, stale = false }: {
  readonly remaining: number | null;
  readonly loading?: boolean;
  readonly stale?: boolean;
}) {
  const percentage = remaining === null ? null : Math.round(remaining * 100);
  let color;
  if (percentage !== null && percentage <= 20) {
    color = "text-red-500";
  } else if (percentage !== null && percentage <= 50) {
    color = "text-orange-500";
  } else {
    color = "text-emerald-500";
  }
  let value;
  if (remaining === null) {
    if (loading) {
      value = "Loading…";
    } else {
      value = "Unavailable";
    }
  } else {
    value = `${percentage}% remaining`;
  }
  return <div className="space-y-1">
    <div className="flex flex-wrap items-center justify-between gap-x-3 text-xs"><span className="font-medium">Trial AI budget</span><span className="tabular-nums">{value}{stale && remaining !== null ? " · last check" : ""}</span></div>
    {percentage !== null ? <ProgressBar label="Trial AI budget remaining" value={percentage} max={100} valueText={value} className={`h-2 rounded-full bg-zinc-900/10 dark:bg-white/10 ${color}`} /> : <div className="h-2 rounded-full bg-zinc-900/10 dark:bg-white/10" />}
  </div>;
}
