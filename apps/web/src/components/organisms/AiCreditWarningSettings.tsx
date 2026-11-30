import { useState } from "react";
import { useAccount } from "../../hooks/useAccount";
import { Button } from "../atoms";

export function AiCreditWarningSettings() {
  const { account, saveAiCreditPreferences } = useAccount();
  const saved = account?.aiUsageWarningPercent ?? 20;
  const [draft, setDraft] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  const value = draft ?? String(saved);
  const amount = Number(value);
  const valid = value.trim() !== "" && Number.isFinite(amount) && amount >= 0 && amount <= 100 && /^\d+(\.\d{0,2})?$/.test(value);
  return <form aria-label="AI usage warnings" className="card mb-6 space-y-4 p-5 sm:p-6" onSubmit={async event => {
    event.preventDefault();
    if (!valid || busy) return;
    setBusy(true); setMessage("");
    try { await saveAiCreditPreferences(amount); setDraft(null); setMessage("AI usage warning threshold saved."); }
    catch { setMessage("Could not save the threshold. Please try again."); }
    finally { setBusy(false); }
  }}>
    <div><h2 className="font-semibold">AI usage warnings</h2><p className="mt-1 text-sm text-zinc-500 dark:text-zinc-400">Warn when a connector’s remaining allowance falls below this percentage. Applies to your workspaces and your view of shared workspaces.</p></div>
    <div className="space-y-1.5">
      <label htmlFor="ai-credit-warning" className="block text-sm font-medium text-zinc-700 dark:text-zinc-300">Warn below (%)</label>
      <div className="flex flex-wrap items-center gap-3">
        <input id="ai-credit-warning" aria-describedby="ai-credit-warning-note" className="field min-h-9 min-w-0 flex-1 px-3 py-2 text-sm sm:w-44 sm:flex-none" type="number" min="0" max="100" step="0.01" value={value} onChange={event => { setDraft(event.target.value); setMessage(""); }} />
        <Button label="Save threshold" type="submit" busy={busy} disabled={!valid || amount === saved} />
      </div>
      <p id="ai-credit-warning-note" className="text-xs text-zinc-500 dark:text-zinc-400">Default 20%. Set 0 to turn off low-allowance warnings for personal connectors. Trial connectors always warn below 20%.</p>
    </div>
    <p className="text-xs text-zinc-500">Warnings appear when the provider reports a remaining allowance and its limit. Sending pauses when the provider reports that the allowance is exhausted.</p>
    {message && <output className="block text-sm">{message}</output>}
  </form>;
}
