import { useRef, useState } from "react";
import { Plug } from "lucide-react";
import { isRejectedConnectorKey, useAiConnectors } from "../../hooks/useAiConnectors";
import { useModelProviders } from "../../hooks/useModelProviders";
import { useOpenRouterConnect } from "../../hooks/useOpenRouterConnect";
import { Button, Select, TextField } from "../atoms";
import { AiProviderNotice } from "../molecules/AiProviderNotice";
import { Modal, ModalBody, ModalFooter } from "../molecules/Modal";

export function AddAiConnectorDialog({ add, onClose, onSaved }: { readonly add: ReturnType<typeof useAiConnectors>["add"]; readonly onClose: () => void; readonly onSaved: () => void; }) {
  const { providers } = useModelProviders(true);
  const [name, setName] = useState("");
  const [providerId, setProviderId] = useState("openrouter");
  const [key, setKey] = useState("");
  const [accepted, setAccepted] = useState(false);
  const [limit, setLimit] = useState("");
  const [expiration, setExpiration] = useState("never");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const oauthName = useRef("");
  const limitValid = !limit || (/^\d+(\.\d{1,2})?$/.test(limit) && Number(limit) > 0 && Number(limit) < 1_000_000);

  const save = async (apiKey: string, connectorName = name) => {
    if (!accepted || busy || !connectorName.trim() || !apiKey.trim()) return;
    setBusy(true); setError("");
    try {
      await add(connectorName, providerId, apiKey, accepted);
      setKey(""); setName(""); setAccepted(false);
      onSaved();
    } catch (cause) {
      setError(isRejectedConnectorKey(cause) ? "The provider rejected this API key." : "Could not save the AI connector. Please try again.");
    } finally { setBusy(false); }
  };
  const oauth = useOpenRouterConnect(apiKey => { setKey(apiKey); void save(apiKey, oauthName.current); });
  const connecting = oauth.status === "waiting" || oauth.status === "exchanging";
  const providerHint = () => {
    if (providerId === "openrouter") {
      return "Or paste an existing OpenRouter key. Its current limits and expiry stay in place.";
    }
    if (providerId === "deepseek") {
      return "Paste your DeepSeek API key from platform.deepseek.com. Usage is billed to your DeepSeek account.";
    }
    return "Paste your OpenAI API key. API usage is billed separately from ChatGPT subscriptions.";
  };
  return <Modal title="Add AI connector" description="Connect a provider account for ongoing use in your workspaces." onClose={() => { if (!busy && oauth.status !== "exchanging") onClose(); }} wide>
    <form aria-label="Add AI connector" className="flex min-h-0 flex-col" onSubmit={event => { event.preventDefault(); void save(key); }}>
      <ModalBody>
        <TextField id="connector-name" label="Connector name" placeholder="Personal, work, or a project name" maxLength={100} required autoFocus value={name} disabled={busy || connecting} onChange={event => setName(event.target.value)} />
        <label className="block text-sm font-medium">Model provider
          <Select aria-label="Model provider" className="mt-1.5 w-full" value={providerId} disabled={busy || connecting} onChange={event => setProviderId(event.target.value)}>
            {providers.map(provider => <option key={provider.id} value={provider.id}>{provider.name}</option>)}
          </Select>
        </label>
        <AiProviderNotice accepted={accepted} onChange={setAccepted} disabled={busy || connecting} />
        {providerId === "openrouter" && <div className="space-y-4 rounded-lg border border-zinc-200 p-4 dark:border-zinc-800">
          <div><h3 className="text-sm font-semibold">Create a new OpenRouter key</h3><p className="mt-1 text-xs leading-5 text-zinc-500">These settings prefill OpenRouter’s approval screen. Confirm the final values there. They do not change an existing key you paste below.</p></div>
          <div className="grid gap-4 sm:grid-cols-2">
            <TextField id="connector-limit" label="Suggested spending limit (USD)" inputMode="decimal" placeholder="No suggested limit" value={limit} disabled={busy || connecting} error={limitValid ? null : "Use $0.01–$999,999.99, with up to two decimal places."} onChange={event => setLimit(event.target.value)} />
            <label className="block text-sm font-medium">Suggested expiry
              <Select aria-label="Suggested expiry" className="mt-1.5 w-full" value={expiration} disabled={busy || connecting} onChange={event => setExpiration(event.target.value)}>
                <option value="never">No expiry</option><option value="1-day">1 day</option><option value="7-days">7 days</option><option value="30-days">30 days</option><option value="90-days">90 days</option><option value="1-year">1 year</option>
              </Select>
            </label>
          </div>
          <Button label="Connect OpenRouter" icon={Plug} variant="secondary" busy={oauth.status === "exchanging"} disabled={!name.trim() || !accepted || !limitValid || busy} onClick={() => {
            if (!accepted || !limitValid) return;
            oauthName.current = name.trim();
            oauth.connect(async () => `workspaced: ${oauthName.current}`, { limit: limit || undefined, expiration });
          }} />
        </div>}
        {connecting && <output className="block text-sm text-zinc-500">{oauth.status === "waiting" ? "Approve the key in the OpenRouter window." : "Getting your key from OpenRouter…"}</output>}
        {(oauth.status === "blocked" || oauth.status === "failed") && <p role="alert" className="text-sm text-rose-600">{oauth.status === "blocked" ? "Allow pop-ups for this site and try again." : "OpenRouter did not issue a key. Try again or paste a key."}</p>}
        {providerId === "deepseek" && <a href="https://platform.deepseek.com/api_keys" target="_blank" rel="noopener noreferrer" className="block text-sm underline underline-offset-4">Create a DeepSeek API key</a>}
        <TextField id="connector-key" label="API key" hint={providerHint()} type="password" autoComplete="off" maxLength={1000} value={key} disabled={busy || connecting} onChange={event => setKey(event.target.value)} />
        {error && <p role="alert" className="text-sm text-rose-600">{error}</p>}
      </ModalBody>
      <ModalFooter>
        <Button label="Cancel" variant="secondary" disabled={busy || oauth.status === "exchanging"} onClick={onClose} />
        <Button label="Save connector" type="submit" busy={busy} disabled={!name.trim() || !key.trim() || !accepted || connecting} />
      </ModalFooter>
    </form>
  </Modal>;
}
