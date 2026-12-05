import { useState } from "react";
import { KeyRound, RotateCw, Sparkles } from "lucide-react";
import { useWorkspaceAiConnector } from "../../hooks/useWorkspaceAiConnector";
import type { Workspace } from "../../hooks/useWorkspaces";
import { SettingsSection } from "../molecules";
import { Button, Select, ChoiceCard, Spinner } from "../atoms";
import { ChatGptSetupProgress } from "./ChatGptSetupProgress";
import { ChatGptConnect } from "./ChatGptConnect";

const providerName = (provider: string) => {
  if (provider === "openai") {
    return "OpenAI API key";
  } else if (provider === "openrouter") {
    return "OpenRouter";
  } else if (provider === "deepseek") {
    return "DeepSeek";
  } else {
    return provider;
  }
};
/** `onRecover` restarts even while the workspace is starting: a blocked binding may otherwise have no way out. */
export function WorkspaceAiConnectorPanel({ workspace, onChanged, onRecover }: { readonly workspace: Workspace; readonly onChanged: (changes: Partial<Workspace>) => void; readonly onRecover?: () => void; }) {
  const { selected, setSelected, current, status, reading, busy, error, save, refresh } = useWorkspaceAiConnector(workspace, onChanged);
  const available = [...status?.choices ?? []].sort((left, right) => Number(!!right.trial) - Number(!!left.trial));
  const [chosenMethod, setChosenMethod] = useState<"saved" | "chatgpt" | null>(null);
  const method = chosenMethod ?? (status?.chatGptSetup || (status?.pending ?? status?.active)?.authType === "chatgpt" ? "chatgpt" : "saved");
  const choices = available.filter(c => (c.authType === "chatgpt") === (method === "chatgpt"));
  const chooseMethod = (next: "saved" | "chatgpt") => {
    setChosenMethod(next);
    const matching = available.filter(c => (c.authType === "chatgpt") === (next === "chatgpt"));
    setSelected(matching.find(c => c.id === current)?.id ?? matching[0]?.id ?? "");
  };
  // A blocked binding still takes a new choice: it stays blocked until that choice's restart is verified.
  const changing = status?.phase === "APPLYING" || status?.phase === "ROLLING_BACK" || (status?.phase === "BLOCKED" && status.error === "SUPERSEDED_RUNTIME");
  const activeConnectorLabel = () => {
    if (!status) return "";
    if (status.active) {
      return `${status.active.name} · ${status.active.authType === "chatgpt" ? "ChatGPT plan" : providerName(status.active.provider)}`;
    }
    if (status.chatGptSetup) {
      return "ChatGPT not connected yet";
    }
    return `Legacy ${providerName(workspace.modelProvider)} configuration`;
  };

  const credentialLabel = () => {
    if (status?.active?.authType === "chatgpt") {
      return "ChatGPT sign-in";
    }
    if ((status?.active?.provider ?? workspace.modelProvider) === "openai") {
      return "OPENAI_API_KEY";
    }
    if ((status?.active?.provider ?? workspace.modelProvider) === "deepseek") {
      return "DEEPSEEK_API_KEY";
    }
    return "OPENROUTER_API_KEY";
  };
  return <SettingsSection title="Profile" description="Choose the AI connector this workspace uses. Its credentials are managed automatically; secrets and variables cannot override them."><div className="space-y-6">
    {reading && <div className="flex items-center gap-2 text-sm text-zinc-500"><Spinner label="Checking workspace setup" />Checking workspace setup…</div>}
    {method === "chatgpt" && (status?.chatGptSetup || (status?.active?.authType === "chatgpt" && status.phase === "NONE" && workspace.status === "READY")) && <ChatGptSetupProgress workspaceId={workspace.id} status={workspace.status} connected={!status.chatGptSetup && status.active?.authType === "chatgpt"} />}
    <fieldset className="grid gap-2 sm:grid-cols-2">
      <legend className="mb-2 text-sm font-medium">Connection method</legend>
      <ChoiceCard name="profile-connection-method" value="saved" label="Saved API connector" detail="Use a saved API key" icon={KeyRound} checked={method === "saved"} disabled={reading || busy || changing || status?.chatGptSetup} onChange={() => chooseMethod("saved")} />
      <ChoiceCard name="profile-connection-method" value="chatgpt" label="Use ChatGPT plan" detail="Sign in to ChatGPT" icon={Sparkles} checked={method === "chatgpt"} disabled={reading || busy || changing} onChange={() => chooseMethod("chatgpt")} />
    </fieldset>
    <form aria-label="AI connector" className="min-w-0 space-y-3" onSubmit={event => { event.preventDefault(); void save(); }}>
      {(method === "saved" || choices.length > 0) && <><label htmlFor="workspace-ai-connector" className="block text-sm font-medium text-zinc-700 dark:text-zinc-300">AI connector <span className="ml-1 text-xs text-zinc-500">{credentialLabel()}</span></label>
        <Select id="workspace-ai-connector" aria-label="Saved connector" className="w-full min-w-0" value={selected} disabled={reading || busy || changing || choices.length === 0} onChange={event => setSelected(event.target.value)}>
          {choices.map(c => {
            const connectorSuffix = () => {
              if (c.trial) {
                return " — Default";
              }
              if (c.authType === "chatgpt") {
                return " — ChatGPT";
              }
              return "";
            };
            return <option key={c.id} value={c.id}>{c.name}{connectorSuffix()}</option>;
          })}
        </Select></>}
      {status && <div className="space-y-1 break-words text-sm" aria-live="polite">
        <p aria-label="Active AI connector">Active (last confirmed): {activeConnectorLabel()}</p>
        {status.pending && <p aria-label="Pending AI connector">Pending: {status.pending.name} · {status.pending.authType === "chatgpt" ? "ChatGPT plan" : providerName(status.pending.provider)}</p>}
        {status.phase === "STAGED" && !status.error && <output >Restart required. The pending connector is not active yet.</output>}
        {status.phase === "APPLYING" && <output >Restarting with the pending connector. Waiting for verified readiness.</output>}
        {status.phase === "ROLLING_BACK" && <p role="alert">Restart failed. Restoring the previous connector and waiting for readiness. Sending is blocked.</p>}
        {status.phase === "STAGED" && status.error && <p role="alert">Restart failed. The previous connector was restored; the pending choice is not active. Restart to try again.</p>}
        {status.phase === "BLOCKED" && status.error === "SUPERSEDED_RUNTIME" && <p role="alert">The workspace runs a newer connector setup than this app knows about. Sending is blocked until an administrator reconciles it.</p>}
        {status.phase === "BLOCKED" && status.error === "RETARGETED" && <p role="alert">Sending is blocked until the workspace restarts with the pending connector and it is verified.</p>}
        {status.phase === "BLOCKED" && status.error !== "SUPERSEDED_RUNTIME" && status.error !== "RETARGETED" && <p role="alert">The provider change could not be verified. Sending is blocked. Restart to recover, or choose another connector first.</p>}
        {status.phase === "BLOCKED" && status.error !== "SUPERSEDED_RUNTIME" && onRecover && <div className="pt-2"><Button label="Restart to recover" variant="secondary" icon={RotateCw} disabled={workspace.status === "PAUSED"} onClick={onRecover} /></div>}
      </div>}
      {method === "saved" && <p className="text-xs text-zinc-500 dark:text-zinc-400">{!reading && choices.length === 0 ? "No supported connectors available. Create one in General settings." : "Choose a saved connector. Changes apply only after a verified restart."} <a href="/settings/ai-connectors" className="underline underline-offset-4">Manage AI connectors in General settings</a>.</p>}
      {(method === "saved" || choices.length > 0) && <div className="flex justify-end"><Button label="Save connector" type="submit" busy={busy} disabled={choices.length === 0 || !status || !selected || selected === current || reading || changing} /></div>}
      {error && <p role="alert" className="text-sm text-rose-600">{error}</p>}
    </form>{method === "chatgpt" && <>
      {workspace.status !== "READY" && !status?.chatGptSetup && <output className="block text-sm text-zinc-500">Start the workspace and wait until it is ready to connect ChatGPT. VM costs are separate from your ChatGPT plan.</output>}
      <ChatGptConnect key={workspace.id} workspaceId={workspace.id} disabled={reading || busy || changing || workspace.status !== "READY"} onConnected={async id => { setSelected(id); return (await refresh())?.restartRequired; }} /></>}</div></SettingsSection>;
}
