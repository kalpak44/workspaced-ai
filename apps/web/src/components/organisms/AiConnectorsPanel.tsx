import { type ReactNode, useRef, useState } from "react";
import { ArrowLeft, ChevronRight, Gift, Plug, Plus, Trash2 } from "lucide-react";
import { isConnectorInUse, useAiConnectors } from "../../hooks/useAiConnectors";
import { useModelProviders } from "../../hooks/useModelProviders";
import { Button, IconButton, Spinner } from "../atoms";
import { Modal, ModalBody, ModalFooter } from "../molecules/Modal";
import { TrialConnectorBudget } from "./TrialConnectorBudget";
import { WorkspacedUsage } from "./WorkspacedUsage";
import { ConnectorUsage } from "./ConnectorUsage";
import { AddAiConnectorDialog } from "./AddAiConnectorDialog";
import { AiCreditWarningSettings } from "./AiCreditWarningSettings";
import { navigate } from "../../hooks/useRoute";
import { routePath } from "../../lib/routes";

export function AiConnectorsPanel({ connectorId }: { readonly connectorId?: string; }) {
  const { connectors: allConnectors, add, remove: removeConnector, loading, error: loadError } = useAiConnectors();
  // ChatGPT connections belong to one workspace and are managed in its Profile settings.
  const connectors = allConnectors.filter(connector => connector.authType !== "chatgpt");
  const { providers } = useModelProviders(true);
  const selected = connectors.find(connector => connector.id === connectorId);
  const trial = connectors.find(connector => connector.trial);
  const own = connectors.filter(connector => !connector.trial);
  const providerName = (connector: typeof connectors[number]) => providers.find(provider => provider.id === connector.provider)?.name ?? connector.provider;
  const [creating, setCreating] = useState(false);
  const createOpener = useRef<HTMLElement | null>(null);
  const closeCreation = () => {
    setCreating(false);
    createOpener.current?.focus();
  };
  const [error, setError] = useState("");
  const [notice, setNotice] = useState("");
  const [deleteId, setDeleteId] = useState<string | null>(null);
  const deleting = connectors.find(connector => connector.id === deleteId);
  const [removing, setRemoving] = useState<string | null>(null);
  const remove = async (id: string) => {
    setRemoving(id); setError("");
    try { await removeConnector(id); setDeleteId(null); if (connectorId) { navigate({ name: "general-settings", section: "ai-connectors" }, { replace: true }); } setNotice("Connector removed from Workspaced. Your provider key has not been revoked."); }
    catch (cause) {
      setError(isConnectorInUse(cause) ? "This connector is still active or pending in a workspace. Activate another connector there first." : "Could not delete the AI connector. Please try again.");
    }
    finally { setRemoving(null); }
  };

  const connectionType = () => {
    if (loading) {
      return <div className="card p-5"><Spinner label="Loading AI connector" /></div>;
    }
    if (selected) {
      return <>
        <div className="card overflow-hidden">
          <header className="flex flex-wrap items-start justify-between gap-4 border-b border-zinc-200 px-5 py-4 sm:px-6 dark:border-zinc-800">
            <div className="min-w-0"><p className="mb-1 text-xs font-medium text-zinc-500">AI connector</p><h2 className="break-words text-xl font-semibold tracking-tight">{selected.name}</h2><p className="mt-1 text-sm text-zinc-500">{providerName(selected)} · {selected.trial ? "Default Trial connector" : "Reusable API key"}</p></div>
            {!selected.trial && <Button label={`Delete ${selected.name}`} icon={Trash2} variant="secondary" onClick={() => { setDeleteId(selected.id); setError(""); }} />}
          </header>
          <dl className="grid gap-5 px-5 py-5 text-sm sm:grid-cols-2 sm:px-6">
            <div><dt className="text-xs text-zinc-500">Provider</dt><dd className="mt-1 font-medium">{providerName(selected)}</dd></div>
            <div><dt className="text-xs text-zinc-500">Connection type</dt><dd className="mt-1 font-medium">{selected.trial ? "One-time Trial budget" : "API key · Encrypted"}</dd></div>
            <div className="min-w-0"><dt className="text-xs text-zinc-500">Connector ID</dt><dd className="mt-1 break-all font-mono text-xs">{selected.id}</dd></div>
            <div><dt className="text-xs text-zinc-500">Availability</dt><dd className="mt-1">Available in your workspace Profile settings</dd></div>
          </dl>
        </div>
        {selected.trial && <div className="card space-y-3 p-5 sm:p-6"><h3 className="text-sm font-medium">Trial budget</h3><TrialConnectorBudget id={selected.id} /><p className="text-xs leading-5 text-zinc-500">Your protected default connector has a one-time budget. It cannot be deleted and does not reset or refill.</p></div>}
        {selected.provider === "openrouter" && !selected.trial && <ConnectorUsage key={selected.id} id={selected.id} name={selected.name} />}
        <WorkspacedUsage key={selected.id} connectorId={selected.id} />
        {!selected.trial && selected.provider !== "openrouter" && <p className="text-xs leading-5 text-zinc-500">Provider spending and limits are managed in your provider account. Workspaced records completed model steps and token usage below each workspace and model.</p>}
      </>;
    }
    return !loadError && <div className="card space-y-2 p-5 sm:p-6"><h2 className="font-semibold">Connector not found</h2><p className="text-sm text-zinc-500">This connector may have been removed or belongs to another account. Return to all AI connectors to choose a connection.</p></div>;
  };
  return <section aria-label="AI connectors" className="space-y-6">
    {connectorId ? <>
      <ConnectorLink className="inline-flex items-center gap-2 rounded-lg text-sm text-zinc-500 underline-offset-4 hover:text-zinc-900 hover:underline focus-visible:outline-2 dark:hover:text-zinc-100"><ArrowLeft aria-hidden className="size-4" />All AI connectors</ConnectorLink>
      {connectionType()}
    </> : <>
      {trial && <section aria-label="Default Trial connector" className="card overflow-hidden">
        <header className="flex flex-wrap items-start justify-between gap-4 border-b border-zinc-200 px-5 py-4 sm:px-6 dark:border-zinc-800">
          <div><h2 className="font-semibold tracking-tight">Provided by Workspaced</h2>
            <p className="mt-0.5 text-sm text-zinc-500 dark:text-zinc-400">A one-time Trial budget included with your account. Workspaced manages it; it cannot be edited, removed or refilled.</p></div>
          <span className="shrink-0 rounded-md bg-zinc-100 px-2 py-0.5 text-xs font-medium text-zinc-600 dark:bg-zinc-800 dark:text-zinc-300">Default · Trial</span>
        </header>
        <div className="px-5 py-4 sm:px-6">
          <ConnectorLink id={trial.id} className="group flex min-w-0 items-center gap-3 rounded-lg py-1 outline-none focus-visible:ring-2 focus-visible:ring-zinc-400">
            <span aria-hidden className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-zinc-100 text-zinc-500 dark:bg-zinc-800 dark:text-zinc-400"><Gift className="size-5" /></span>
            <span className="min-w-0 flex-1"><span className="block break-words font-medium group-hover:underline">{trial.name}</span><span className="text-sm text-zinc-500">{providerName(trial)} · One-time budget</span></span>
            <ChevronRight aria-hidden className="size-4 shrink-0 text-zinc-400" />
          </ConnectorLink>
          <div className="mt-3"><TrialConnectorBudget id={trial.id} /></div>
        </div>
      </section>}
      <div className="card overflow-hidden">
        <header className="flex flex-wrap items-start justify-between gap-4 border-b border-zinc-200 px-5 py-4 sm:px-6 dark:border-zinc-800">
          <div><h2 className="font-semibold tracking-tight">Your AI connectors</h2>
            <p className="mt-0.5 text-sm text-zinc-500 dark:text-zinc-400">API keys you add and manage. Open a connector to view its usage, limits, and connection details.</p></div>
          <Button label="Add AI connector" icon={Plus} onClick={() => { createOpener.current = document.activeElement instanceof HTMLElement ? document.activeElement : null; setCreating(true); setNotice(""); }} />
        </header>
        {loading ? <div className="p-5"><Spinner label="Loading AI connectors" /></div> : <div className="divide-y divide-zinc-200 dark:divide-zinc-800">
          {own.length === 0 && !loadError && <p className="p-5 text-sm text-zinc-500">No connectors yet. Add your own API key to use it in your workspaces.</p>}
          {own.map(connector => <div key={connector.id} className="flex items-center gap-3 px-5 py-4 sm:px-6">
            <span aria-hidden className="flex size-10 shrink-0 items-center justify-center rounded-xl bg-zinc-100 text-zinc-500 dark:bg-zinc-800 dark:text-zinc-400"><Plug className="size-5" /></span>
            <ConnectorLink id={connector.id} className="group flex min-w-0 flex-1 items-center gap-3 rounded-lg py-1 outline-none focus-visible:ring-2 focus-visible:ring-zinc-400">
              <span className="min-w-0 flex-1"><span className="block break-words font-medium group-hover:underline">{connector.name}</span><span className="text-sm text-zinc-500">{providerName(connector)} · API key</span></span>
              <ChevronRight aria-hidden className="size-4 shrink-0 text-zinc-400" />
            </ConnectorLink>
            <IconButton label={`Delete ${connector.name}`} icon={Trash2} className="shrink-0" aria-busy={removing === connector.id} disabled={removing !== null} onClick={() => { setDeleteId(connector.id); setError(""); }} />
          </div>)}
        </div>}
        <p className="border-t border-zinc-200 bg-zinc-50/80 px-5 py-3 text-xs leading-5 text-zinc-500 sm:px-6 dark:border-zinc-800 dark:bg-zinc-950/40">API-key connectors can be reused across workspaces. ChatGPT plan connections are managed in each workspace’s Profile settings. Credentials are encrypted and never shown again.</p>
      </div>
      <AiCreditWarningSettings />
      <p className="text-xs leading-5 text-zinc-500 dark:text-zinc-400">Each connector uses a third-party provider under its terms and privacy policies. Provider charges are separate from workspace hosting. Before removing a connector, activate another in every workspace using it. Removing a connector does not revoke the key at its provider.</p>
    </>}
    {(error || loadError) && <p role="alert" className="text-sm text-rose-600">{error || loadError}</p>}
    {notice && <output className="block text-sm text-emerald-700 dark:text-emerald-400">{notice}</output>}
    {creating && <AddAiConnectorDialog add={add} onClose={closeCreation} onSaved={() => { closeCreation(); setNotice("AI connector saved. You can now select it in your workspaces."); }} />}
    {deleting && <Modal title="Remove AI connector?" description={deleting.name} onClose={() => { if (!removing) setDeleteId(null); }}>
      <ModalBody>
        <p>This removes <strong>{deleting.name}</strong> from your Workspaced account only.</p>
        <p className="rounded-lg border border-amber-200 bg-amber-50 p-3 text-sm leading-6 text-amber-900 dark:border-amber-900 dark:bg-amber-950/30 dark:text-amber-200">{deleting.provider === "openrouter" ? "The API key will stay active in your OpenRouter account." : "The API key will stay active with its provider."} Workspaces must activate another connector before this one can be removed. Trial uses whatever is left of its one-time budget; removing a connector does not refill it. Revoke the personal key separately with its provider.</p>
        {deleting.provider === "openrouter" && <a href="https://openrouter.ai/settings/keys" target="_blank" rel="noopener noreferrer" className="text-sm underline underline-offset-4">Open OpenRouter key settings</a>}
        {error && <p role="alert" className="text-sm text-rose-600">{error}</p>}
      </ModalBody>
      <ModalFooter><Button label="Cancel" variant="secondary" disabled={!!removing} onClick={() => setDeleteId(null)} /><Button label="Remove connector" variant="danger" busy={!!removing} onClick={() => void remove(deleting.id)} /></ModalFooter>
    </Modal>}
  </section>;
}

/** Real links support opening a new tab while ordinary clicks stay in the app. */
function ConnectorLink({ id, className, children }: { readonly id?: string; readonly className: string; readonly children: ReactNode; }) {
  const route = { name: "general-settings", section: "ai-connectors", ...(id ? { connectorId: id } : {}) } as const;
  return <a href={routePath(route)} className={className} onClick={event => {
    if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
    event.preventDefault();
    navigate(route);
  }}>{children}</a>;
}
