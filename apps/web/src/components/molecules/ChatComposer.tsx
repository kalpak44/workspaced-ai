import { FileWarning, Mic, MicOff, Paperclip, SendHorizontal, Square, X } from "lucide-react";
import { type DragEvent, type KeyboardEvent, type ReactNode, type SubmitEvent, useEffect, useRef, useState } from "react";
import { useDictation } from "../../hooks/useDictation";
import type { Attachment } from "../../hooks/useSessionFiles";
import { IconButton, Spinner } from "../atoms";

// The one action the composer exists for, so it is filled rather than a quiet icon.
const SEND =
  "inline-flex size-9 shrink-0 items-center justify-center rounded-xl bg-zinc-900 text-white shadow-sm transition-colors hover:bg-zinc-700 disabled:cursor-not-allowed disabled:bg-zinc-200 disabled:text-zinc-400 disabled:shadow-none dark:bg-white dark:text-zinc-900 dark:hover:bg-zinc-200 dark:disabled:bg-zinc-800 dark:disabled:text-zinc-500";

// The API refuses anything longer.
const MAX_TEXT = 100000;

interface Props {
  /** While the agent replies, the send button becomes a stop button. */
  readonly busy: boolean;
  readonly disabled?: boolean;
  readonly placeholder?: string;
  /** Focus on mount, for a page whose whole point is typing. */
  readonly autoFocus?: boolean;
  readonly modelControl?: ReactNode;
  /** Resolves true once accepted; the text is kept on false so nothing typed is lost. */
  readonly onSend: (text: string) => Promise<boolean>;
  readonly onStop: () => void;
  /** Files picked to go with the next message; without onAttach there is no attach button. */
  readonly attachments?: readonly Attachment[];
  readonly onAttach?: (files: File[]) => void;
  readonly onDetach?: (id: string) => void;
}

/** Enter sends and Shift+Enter starts a new line, as in most chat apps. */
export function ChatComposer({
  busy,
  disabled = false,
  placeholder = "Ask the agent to do something…",
  autoFocus = false,
  modelControl,
  onSend,
  onStop,
  attachments = [],
  onAttach,
  onDetach,
}: Props) {
  const [text, setText] = useState("");
  const picker = useRef<HTMLInputElement>(null);
  const uploading = attachments.some((a) => a.status === "uploading");
  const attached = attachments.some((a) => a.status === "ready" || a.status === "queued");
  const [dragging, setDragging] = useState(false);
  const [pending, setPending] = useState(false);
  const field = useRef<HTMLTextAreaElement>(null);
  const dictation = useDictation((spoken) => {
    setText((current) => `${current}${current && !/\s$/.test(current) ? " " : ""}${spoken}`.slice(0, MAX_TEXT));
    field.current?.focus();
  }, disabled || busy || pending);

  useEffect(() => {
    if (autoFocus) {
      field.current?.focus();
    }
  }, [autoFocus]);

  const submit = async () => {
    const message = text.trim();
    if ((!message && !attached) || uploading || disabled || busy || pending || dictation.listening) {
      return;
    }
    setPending(true);
    try {
      if (await onSend(message).catch(() => false)) {
        setText("");
      }
    } finally {
      setPending(false);
    }
  };

  const onKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
    if (event.key === "Enter" && !event.shiftKey && !event.nativeEvent.isComposing) {
      event.preventDefault();
      void submit();
    }
  };

  return (
    <>
      <form
        onSubmit={(event: SubmitEvent) => {
          event.preventDefault();
          void submit();
        }}
        onDragOver={onAttach && !disabled ? (event: DragEvent) => {
          if (!event.dataTransfer.types.includes("Files")) return;
          event.preventDefault();
          setDragging(true);
        } : undefined}
        onDragLeave={(event: DragEvent) => {
          // Leaving for a child of the form is not leaving the form.
          if (!event.currentTarget.contains(event.relatedTarget as Node | null)) setDragging(false);
        }}
        onDrop={onAttach && !disabled ? (event: DragEvent) => {
          event.preventDefault();
          setDragging(false);
          onAttach([...event.dataTransfer.files]);
        } : undefined}
        data-dragging={dragging || undefined}
        className="data-[dragging]:border-dashed data-[dragging]:border-zinc-500 data-[dragging]:bg-zinc-50 dark:data-[dragging]:bg-zinc-800/60 flex flex-col gap-2 rounded-2xl focus-within:ring-4 focus-within:ring-zinc-900/5 dark:focus-within:ring-white/5 border border-zinc-300 bg-white p-2 shadow-[0_10px_35px_-18px_rgba(0,0,0,0.35)] transition focus-within:border-zinc-500 focus-within:shadow-[0_14px_40px_-18px_rgba(0,0,0,0.4)] dark:border-zinc-700 dark:bg-zinc-900 dark:focus-within:border-zinc-500"
      >
        {dictation.listening && (
          <output className="flex items-start gap-2 rounded-xl bg-rose-50 px-3 py-2 text-sm dark:bg-rose-950/40">
            <span className="relative mt-1.5 flex size-2.5 shrink-0">
              <span className="absolute inline-flex size-full animate-ping rounded-full bg-rose-400 opacity-75" />
              <span className="relative inline-flex size-2.5 rounded-full bg-rose-500" />
            </span>
            <span className="shrink-0 font-medium tabular-nums text-rose-600">
              {Math.floor(dictation.seconds / 60)}:{String(dictation.seconds % 60).padStart(2, "0")}
            </span>
            <span className={`min-w-0 flex-1 break-words ${dictation.transcript ? "text-zinc-700 dark:text-zinc-200" : "text-zinc-500"}`}>
              {dictation.transcript || "Listening… Stop to add what you said to your message."}
            </span>
          </output>
        )}
        {dragging && <p className="px-2 text-xs font-medium text-zinc-600 dark:text-zinc-300">Drop files to attach them</p>}
        {attachments.length > 0 && (
          <ul aria-label="Attached files" className="flex flex-wrap gap-1.5 px-1">
            {attachments.map((a) => (
              <li key={a.id} title={a.error ?? a.name}
                className={`flex max-w-56 items-center gap-1.5 rounded-lg border px-2 py-1 text-xs ${a.status === "failed" ? "border-rose-300 text-rose-600 dark:border-rose-900 dark:text-rose-400" : "border-zinc-200 text-zinc-700 dark:border-zinc-700 dark:text-zinc-300"}`}>
                {a.status === "uploading" && <Spinner label={`Uploading ${a.name}`} className="size-3" />}
                {a.status === "failed" && <FileWarning aria-hidden className="size-3.5 shrink-0" />}
                {(a.status === "ready" || a.status === "queued") && <Paperclip aria-hidden className="size-3.5 shrink-0" />}
                <span className="min-w-0 truncate">{a.name}</span>
                {a.status === "failed" && <span className="shrink-0">· {a.error}</span>}
                {onDetach && <button type="button" aria-label={`Remove ${a.name}`} onClick={() => onDetach(a.id)} className="shrink-0 rounded text-zinc-400 hover:text-zinc-700 dark:hover:text-zinc-200"><X aria-hidden className="size-3.5" /></button>}
              </li>
            ))}
          </ul>
        )}
        <textarea
          ref={field}
          aria-label="Message"
          rows={2}
          value={text}
          maxLength={MAX_TEXT}
          disabled={disabled}
          placeholder={placeholder}
          onChange={(e) => setText(e.currentTarget.value)}
          onKeyDown={onKeyDown}
          className="max-h-48 min-h-12 w-full resize-none bg-transparent px-2 py-1 text-sm leading-6 outline-none [field-sizing:content] placeholder:text-zinc-400 disabled:cursor-not-allowed"
        />
        <div className="flex min-w-0 flex-wrap items-center justify-end gap-1">
          {onAttach && <>
            <IconButton label="Attach files" title="Attach files" icon={Paperclip} disabled={disabled || pending}
              onClick={() => picker.current?.click()} className="mr-auto" />
            <input ref={picker} type="file" multiple aria-label="Files to attach" className="hidden"
              onChange={(event) => { onAttach([...(event.target.files ?? [])]); event.target.value = ""; }} />
          </>}
          {modelControl}
          {dictation.supported && <IconButton
            label={dictation.listening ? "Stop dictation" : "Dictate message"}
            title={dictation.listening ? "Stop dictation" : "Dictate message"}
            icon={dictation.listening ? MicOff : Mic} aria-pressed={dictation.listening}
            disabled={disabled || busy || pending} onClick={dictation.toggle}
            className={dictation.listening ? "bg-rose-100 text-rose-600 dark:bg-rose-950" : ""}
          />}
          {busy ? (
            <button type="button" aria-label="Stop" title="Stop the agent" onClick={onStop} className={SEND}>
              <Square aria-hidden className="size-3.5 fill-current" />
            </button>
          ) : (
            <button type="submit" aria-label="Send" title="Send (Enter)" className={SEND}
              disabled={disabled || pending || uploading || dictation.listening || (!text.trim() && !attached)}>
              <SendHorizontal aria-hidden className="size-4" />
            </button>
          )}
        </div>
      </form>
      {dictation.error && <p role="alert" className="mt-2 text-xs text-rose-600">{dictation.error}</p>}
    </>
  );
}
