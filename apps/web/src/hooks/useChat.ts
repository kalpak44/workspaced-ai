import { ApiError } from "../api/http";
import { useEffect, useRef, useState } from "react";
import {
  abortSession,
  editMessage,
  type ChatMessage,
  type ChatPart,
  listMessages,
  sendMessage,
  sessionEventsUrl,
  type SessionEvents,
  type AgentForm,
  type FormAnswer,
  listForms,
  settleForm,
} from "../api/sessionsApi";

export type { ChatMessage, ChatPart } from "../api/sessionsApi";
export type { AgentForm, FormAnswer, FormField, FormValue } from "../api/sessionsApi";

type Messages = readonly ChatMessage[];

// A prompt typed before its session's page was open. The page sends it once its stream is
// listening, so not a token of the reply is missed. It stays here until the request settles,
// so a page that remounts meanwhile, as in development, still shows it instead of sending again.
const queued = new Map<string, { readonly text: string; request?: Promise<unknown>; }>();

/** Hands `text` to the chat that opens `sessionId` next. */
export function queuePrompt(sessionId: string, text: string): void {
  queued.set(sessionId, { text });
}

function upsertMessage(messages: Messages, id: string, role?: ChatMessage["role"]): ChatMessage[] {
  if (messages.some((m) => m.id === id)) {
    return messages.map((m) => (m.id === id && role ? { ...m, role } : m));
  }
  return [...messages, { id, role: role ?? "assistant", parts: [] }];
}

function updatePart(
  messages: Messages,
  messageId: string,
  partId: string,
  change: (part: ChatPart | undefined) => ChatPart,
): ChatMessage[] {
  return upsertMessage(messages, messageId).map((m) => {
    if (m.id !== messageId) {
      return m;
    }
    const hasPart = m.parts.some((p) => p.id === partId);
    const parts = hasPart
      ? m.parts.map((p) => (p.id === partId ? change(p) : p))
      : [...m.parts, change(undefined)];
    return { ...m, parts };
  });
}

/** User messages that already have their text; an announced message may still be empty. */
function sentCount(messages: Messages): number {
  return messages.filter((m) => m.role === "user" && m.parts.length > 0).length;
}

/** A message being sent, shown at once until the server's copy of it arrives. */
interface Pending {
  readonly text: string;
  /** How many user messages there were when it was sent; one more means it arrived. */
  readonly after: number;
}

/**
 * The history is authoritative for every message it holds; a message only the stream has
 * seen so far is newer than the history, so it is kept after it.
 */
function merge(streamed: Messages, history: Messages): ChatMessage[] {
  const known = new Set(history.map((m) => m.id));
  return [...history, ...streamed.filter((m) => !known.has(m.id))];
}

/**
 * One session's conversation: its history, then every change pushed over server-sent
 * events while it is open. `onTitle` hears when the agent names the session.
 */
function reconcileHistory(current: Messages, history: Messages, known: ReadonlySet<string>): ChatMessage[] {
  return merge(current.filter(message => !known.has(message.id)), history);
}

export function useChat(
  workspaceId: string | null,
  sessionId: string | null,
  onTitle: (sessionId: string, title: string) => void,
) {
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [busy, setBusy] = useState(false);
  const [forms, setForms] = useState<AgentForm[]>([]);
  const [pending, setPending] = useState<Pending | null>(null);
  const reloadForms = useRef<() => Promise<unknown>>(() => Promise.resolve());
  const formRevision = useRef(0);
  // Loading from the first render, so an empty conversation is never shown for a full one.
  const [loading, setLoading] = useState(workspaceId !== null && sessionId !== null);
  const [error, setError] = useState<string | null>(null);
  // Held in a ref so a new callback each render does not reopen the stream.
  const reload = useRef<() => Promise<unknown>>(() => Promise.resolve());
  const revision = useRef(0);
  const latestMessages = useRef<Messages>(messages);
  latestMessages.current = messages;
  const titled = useRef(onTitle);
  titled.current = onTitle;

  useEffect(() => {
    setMessages([]);
    setPending(null);
    setBusy(false);
    setForms([]);
    setError(null);
    if (workspaceId === null || sessionId === null) {
      return undefined;
    }
    let active = true;
    const load = (replace = false) => {
      const version = ++revision.current;
      // Reverts can remove history. Ordinary reconciliation still retains messages only
      // the stream has seen; a refresh drops prior history but preserves newly arriving ids.
      const known = new Set(replace ? latestMessages.current.map((m) => m.id) : []);
      return listMessages(workspaceId, sessionId).then(
        (history) => {
          if (active && version === revision.current) {
            setMessages((current) => {
              const next = reconcileHistory(current, history, known);
              return next;
            });
          }
        },
        () => active && version === revision.current && setError("Could not load the conversation"),
      );
    };
    reload.current = () => load(true);
    const loadForms = () => {
      const version = ++formRevision.current;
      return listForms(workspaceId, sessionId).then(
        (pending) => {
          if (active && version === formRevision.current) {
            setForms(pending);
            if (pending.length) setBusy(true);
          }
        },
        () => active && version === formRevision.current && setError("Could not load the agent's questions. Reconnect to try again."),
      );
    };
    reloadForms.current = loadForms;
    void loadForms();
    const prompt = queued.get(sessionId);
    // A queued prompt means a new session: it has no history to wait for.
    setLoading(prompt === undefined);
    void load().finally(() => active && setLoading(false));

    const source = new EventSource(sessionEventsUrl(workspaceId, sessionId));
    source.addEventListener("open", () => { void load(); void loadForms(); });
    const on = <K extends keyof SessionEvents>(name: K, handle: (data: SessionEvents[K]) => void) =>
      source.addEventListener(name, (event) => handle(JSON.parse(event.data) as SessionEvents[K]));
    on("message", ({ id, role }) => setMessages((current) => upsertMessage(current, id, role)));
    on("part", ({ messageId, part }) =>
      setMessages((current) => updatePart(current, messageId, part.id, () => part)),
    );
    on("delta", ({ messageId, partId, delta }) =>
      setMessages((current) =>
        updatePart(current, messageId, partId, (part) => ({
          id: partId,
          type: "text",
          tool: null,
          status: null,
          ...part,
          text: (part?.text ?? "") + delta,
        })),
      ),
    );
    on("status", ({ busy: working }) => {
      setBusy(working);
      // A reply that finished is reconciled with the history, in case the stream opened
      // after it had started and missed its beginning.
      if (!working) {
        void load();
      }
    });
    on("title", ({ title }) => titled.current(sessionId, title));
    on("error", ({ message }) => setError(message));
    on("refresh", () => void load(true));
    on("forms", () => void loadForms());

    if (prompt !== undefined) {
      setBusy(true);
      setPending({ text: prompt.text, after: 0 });
      prompt.request ??= sendMessage(workspaceId, sessionId, prompt.text).finally(() => queued.delete(sessionId));
      prompt.request.catch((cause: unknown) => {
        if (active) {
          setBusy(false);
          setPending(null);
          setError(cause instanceof ApiError && cause.status === 402 ? "AI credits have run out. Ask the workspace owner to top up or choose a funded connector." : "Could not send the message");
        }
      });
    }
    return () => {
      active = false;
      source.close();
    };
  }, [workspaceId, sessionId]);

  /**
   * The reply, and the message itself, arrive over the stream; only the request's own
   * failure is reported here.
   */
  const send = (text: string): Promise<boolean> => {
    if (workspaceId === null || sessionId === null) {
      return Promise.resolve(false);
    }
    setBusy(true);
    setError(null);
    setPending({ text, after: sentCount(latestMessages.current) });
    return sendMessage(workspaceId, sessionId, text).then(
      () => true,
      (cause: unknown) => {
        setBusy(false);
        setPending(null);
        setError(cause instanceof ApiError && cause.status === 402 ? "AI credits have run out. Ask the workspace owner to top up or choose a funded connector." : "Could not send the message");
        return false;
      },
    );
  };

  const edit = async (messageId: string, text: string): Promise<boolean> => {
    if (workspaceId === null || sessionId === null || busy) return false;
    ++revision.current;
    setBusy(true);
    setError(null);
    try {
      await editMessage(workspaceId, sessionId, messageId, text);
      // The server history now excludes the replaced turn; reconcile even if no SSE arrived.
      setMessages((current) => {
        const index = current.findIndex((m) => m.id === messageId);
        return index < 0 ? current : current.slice(0, index);
      });
      await reload.current();
      return true;
    } catch (cause) {
      setBusy(false);
      await reload.current();
      setError(cause instanceof ApiError && cause.status === 402 ? "AI credits have run out. Ask the workspace owner to top up or choose a funded connector." : "Could not edit the message. Reload the conversation before retrying.");
      return false;
    }
  };

  const stop = () => {
    if (workspaceId !== null && sessionId !== null) {
      abortSession(workspaceId, sessionId).catch(() => setError("Could not stop the reply"));
    }
  };

  const answerForm = async (formId: string, answer?: FormAnswer): Promise<boolean> => {
    if (workspaceId === null || sessionId === null) return false;
    try {
      await settleForm(workspaceId, sessionId, formId, answer);
      ++formRevision.current;
      setForms((current) => current.filter((form) => form.id !== formId));
      void reloadForms.current();
      return true;
    } catch {
      // Keep the question and its draft available so the user can retry.
      void reloadForms.current();
      return false;
    }
  };

  const shown: Messages = pending && sentCount(messages) <= pending.after
    ? [...messages, { id: "pending", role: "user", parts: [{ id: "pending", type: "text", text: pending.text, tool: null, status: null }] }]
    : messages;

  return {
    messages: shown, forms, answerForm, busy, loading, error,
    reconnect: async () => { setError(null); await reload.current(); await reloadForms.current(); }, dismissError: () => setError(null), send, edit, stop
  };
}
