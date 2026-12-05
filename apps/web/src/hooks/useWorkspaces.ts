import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { readProviderBindingStatus, type ProviderBindingStatus } from "../api/aiConnectorsApi";
import { acceptInvitation, acceptInvitationById, removeCollaborator } from "../api/collaboratorsApi";
import { ApiError } from "../api/http";
import {
  createDraftWorkspace,
  createWorkspace,
  type DeletedEvent,
  deleteWorkspace,
  EVENTS_URL,
  launchWorkspace,
  listWorkspaces,
  type NewWorkspace,
  renameWorkspace,
  restartWorkspace,
  type StartupStep,
  type StatusEvent,
  type Workspace,
  type WorkspaceStatus,
} from "../api/workspacesApi";
import { takeInvitation } from "../lib/invitation";
import { WORKSPACE_SETTINGS_CHANGED } from "../lib/workspaceChanges";
import { navigate } from "./useRoute";
import { BROWSER_TIME_ZONE } from "../lib/timeZones";

export type { NewWorkspace, StartupStep, Workspace, WorkspaceStatus } from "../api/workspacesApi";

/** "rejected" is the provider refusing the key, which the form can point at; "failed" is anything else. */
/**
 * `soldOut`: the size chosen ran out before the VM could be made. `noFunds`: the balance does not
 * cover a month of it. Nothing was created for either.
 */
export type CreateResult = "created" | "rejected" | "soldOut" | "noFunds" | "failed";

/** A draft's id, or why there is none; a draft has no key yet, so it cannot be "rejected". */
export type DraftResult = { readonly id: string; } | Exclude<CreateResult, "created" | "rejected">;

export const DEFAULT_NAME = "New Workspace";

/** "New Workspace", then "New Workspace 2", 3… so two never share a name. */
export function uniqueName(base: string, taken: readonly string[]): string {
  if (!taken.includes(base)) {
    return base;
  }
  let n = 2;
  while (taken.includes(`${base} ${n}`)) {
    n += 1;
  }
  return `${base} ${n}`;
}

/**
 * The list follows the server: state changes only after the API has accepted the change,
 * so what is shown is never something a reload would take away.
 */
export function useWorkspaces() {
  const [workspaces, setWorkspaces] = useState<Workspace[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  // Ids whose delete is in flight; the API answers only once the pod is gone.
  const [deleting, setDeleting] = useState<ReadonlySet<string>>(new Set());
  // The latest status seen per id. A status event can beat the create response that
  // introduces its workspace, and this is where it waits until then.
  const latest = useRef(new Map<string, WorkspaceStatus>());
  // The step that came with it, kept for the same reason so a first start opens on its real step.
  const latestStep = useRef(new Map<string, StartupStep | null>());
  const [restartChecks, setRestartChecks] = useState<ReadonlySet<string>>(new Set());
  // Ids whose restart is swapping the AI connector. That swap keeps the VM up, so the event
  // stream goes on saying READY; until the binding settles they are shown starting.
  const [applying, setApplying] = useState<ReadonlySet<string>>(new Set());

  // Runtime READY can arrive before the API reconciles the provider receipt. Keep reading
  // authoritative configuration state until that transition settles, including rollback.
  useEffect(() => {
    if (restartChecks.size === 0) return;
    let active = true;
    let reading = false;
    const refresh = async () => {
      if (reading) return;
      reading = true;
      try {
        await Promise.all([...restartChecks].map(async id => {
          try {
            const binding = await readProviderBindingStatus(id);
            if (!active) return;
            setWorkspaces(current => applyProviderBinding(current, id, binding));
            if (binding.phase !== "APPLYING" && binding.phase !== "ROLLING_BACK") {
              setApplying(current => without(current, id));
              setRestartChecks(current => {
                const next = new Set(current);
                next.delete(id);
                return next;
              });
            }
          } catch (cause) {
            // A refusal will not change on retry, e.g. a collaborator cannot read the binding:
            // the event stream's status stands. Transient failures retry without claiming anything.
            if (active && cause instanceof ApiError && cause.status < 500) {
              setApplying(current => without(current, id));
              setRestartChecks(current => without(current, id));
            }
          }
        }));
      } finally { reading = false; }
    };
    void refresh();
    const interval = setInterval(() => void refresh(), 3000);
    return () => { active = false; clearInterval(interval); };
  }, [restartChecks]);

  useEffect(() => {
    // StrictMode runs this twice in development; only the live run may set state.
    let active = true;
    // The list and the end of loading are set together: a render between them would show the
    // workspace's page without its header, then remount it once loading ended.
    listWorkspaces()
      .then((list) => {
        if (!active) return;
        setWorkspaces(list);
        setLoading(false);
      })
      .catch(() => {
        if (!active) return;
        setError("Could not load workspaces");
        setLoading(false);
      });
    return () => {
      active = false;
    };
  }, []);

  useEffect(() => {
    let active = true;
    const refresh = () => { void listWorkspaces().then(list => { if (active) setWorkspaces(list); }).catch(() => { if (active) setError("Could not refresh workspace settings"); }); };
    globalThis.addEventListener(WORKSPACE_SETTINGS_CHANGED, refresh);
    return () => { active = false; globalThis.removeEventListener(WORKSPACE_SETTINGS_CHANGED, refresh); };
  }, []);

  /** Joins the workspace an invitation opens, then opens it; home, saying why, if it cannot. */
  const join = useCallback((accepting: Promise<{ readonly workspaceId: string; }>) => {
    accepting
      .then(async ({ workspaceId }) => {
        setWorkspaces(await listWorkspaces());
        navigate({ name: "workspace", workspaceId }, { replace: true });
      })
      .catch((error_: unknown) => {
        setError(acceptFailure(error_));
        navigate({ name: "home" }, { replace: true });
      });
  }, []);

  // An invitation link opened before signing in is accepted once the list is in, then opened.
  useEffect(() => {
    if (loading) return;
    const code = takeInvitation();
    if (code === null) return;
    join(acceptInvitation(code));
  }, [loading, join]);

  /** Accepts an invitation from its notification. */
  const acceptById = useCallback((invitationId: string) => join(acceptInvitationById(invitationId)), [join]);

  // Pushed rather than polled. EventSource reconnects by itself, and every connection
  // opens with a full snapshot, so a dropped stream cannot leave a status stale.
  useEffect(() => {
    if (loading) {
      return undefined;
    }
    const source = new EventSource(EVENTS_URL);
    source.addEventListener("status", (event) => {
      const { id, status, step } = JSON.parse(event.data) as StatusEvent;
      latest.current.set(id, status);
      latestStep.current.set(id, step ?? null);
      setWorkspaces((current) => current.map((w) => (w.id === id ? { ...w, status, startupStep: step ?? null } : w)));
    });
    // Another tab's delete; this tab's own delete removes the workspace on its response.
    source.addEventListener("deleted", (event) => {
      const { id } = JSON.parse(event.data) as DeletedEvent;
      setWorkspaces((current) => current.filter((w) => w.id !== id));
    });
    return () => source.close();
  }, [loading]);

  // Plain functions, not async ones: they are handed to click handlers that expect no
  // return value, so each settles its own promise, failure included.
  // A rejected key, a sold-out size or a short balance is left to the form to show; any other
  // failure goes to the banner.
  const refusal = (error_: unknown): Exclude<CreateResult, "created"> => {
    if (error_ instanceof ApiError && error_.status === 422) {
      return "rejected";
    }
    if (error_ instanceof ApiError && error_.status === 409) {
      return "soldOut";
    }
    if (error_ instanceof ApiError && error_.status === 402) {
      return "noFunds";
    }
    setError("Could not create the workspace");
    return "failed";
  };

  const added = (created: Workspace, onCreated?: (workspace: Workspace) => void): CreateResult => {
    const workspace = { ...created, status: latest.current.get(created.id) ?? created.status, startupStep: latestStep.current.get(created.id) ?? null };
    setWorkspaces((current) => [...current, workspace]);
    setSelectedId(workspace.id);
    onCreated?.(workspace);
    return "created";
  };

  /** `onCreated` hears the new workspace, e.g. to open it. */
  const create = (
    request: NewWorkspace,
    onCreated?: (workspace: Workspace) => void,
  ): Promise<CreateResult> =>
    createWorkspace({ timeZone: BROWSER_TIME_ZONE, ...request, name: request.name.trim(), apiKey: request.apiKey.trim() }).then(
      (created) => added(created, onCreated),
      refusal,
    );

  /** Reserves the id a provider key can be labelled with; nothing is listed or charged yet. */
  const draft = (request: Omit<NewWorkspace, "apiKey">): Promise<DraftResult> =>
    createDraftWorkspace({ timeZone: BROWSER_TIME_ZONE, ...request, name: request.name.trim() }).then(
      ({ id }) => ({ id }),
      (error_: unknown) => refusal(error_) as Exclude<CreateResult, "created" | "rejected">,
    );

  /** Gives a draft its key and VM; it then joins the list as {@link create} would add it. */
  const launch = (id: string, apiKey: string, onCreated?: (workspace: Workspace) => void, connectorId?: string): Promise<CreateResult> =>
    launchWorkspace(id, apiKey.trim(), connectorId).then((created) => added(created, onCreated), refusal);

  // Best effort: the API deletes a draft nobody launched on its own after a while.
  const discardDraft = (id: string) => {
    deleteWorkspace(id).catch(() => undefined);
  };

  /** A name for a new workspace that no existing one already has. */
  const suggestName = (base: string = DEFAULT_NAME) =>
    uniqueName(
      base,
      workspaces.map((w) => w.name),
    );

  const rename = (id: string, name: string) => {
    const trimmed = name.trim();
    if (!trimmed || workspaces.some((w) => w.id === id && w.name === trimmed)) {
      return;
    }
    renameWorkspace(id, trimmed).then(
      (renamed) => setWorkspaces((current) => current.map((w) => (w.id === id ? renamed : w))),
      () => setError("Could not rename the workspace"),
    );
  };

  // Shown starting from the click, ahead of the API: the event stream then follows the new pod
  // to READY, and a refused restart puts back the status it had.
  // `force` restarts one that is starting too, which recovering a blocked AI connector needs.
  const restart = (id: string, force = false) => {
    const before = workspaces.find((w) => w.id === id)?.status;
    if (before === "INITIALIZING" && !force) {
      return;
    }
    patch(id, { status: "INITIALIZING", startupStep: "RESTARTING" });
    // Until the first binding read says whether this restart swaps the connector or reboots.
    setApplying(current => new Set(current).add(id));
    restartWorkspace(id).then(() => {
      setRestartChecks(current => new Set(current).add(id));
    }).catch(() => {
      setApplying(current => without(current, id));
      if (before) {
        patch(id, { status: latest.current.get(id) ?? before });
      }
      setError("Could not restart the workspace");
    });
  };

  /** Drops the workspace from the list once the request has gone through, or says it failed. */
  const drop = (id: string, request: Promise<void>, failed: string) => {
    const settle = () =>
      setDeleting((current) => {
        const next = new Set(current);
        next.delete(id);
        return next;
      });
    setDeleting((current) => new Set(current).add(id));
    request.then(
      () => {
        setWorkspaces((current) => current.filter((w) => w.id !== id));
        settle();
      },
      () => {
        settle();
        setError(failed);
      },
    );
  };

  const remove = (id: string) => drop(id, deleteWorkspace(id), "Could not delete the workspace");

  /** Leaves a workspace shared with the user; its owner's own is never left, only deleted. */
  const leave = (id: string, userId: string) =>
    drop(id, removeCollaborator(id, userId), "Could not leave the workspace");

  /** A change the API has already accepted elsewhere, e.g. a new model from the settings page. */
  const patch = (id: string, changes: Partial<Workspace>) =>
    setWorkspaces((current) => current.map((w) => (w.id === id ? { ...w, ...changes } : w)));

  const shown = useMemo(
    () => applying.size === 0 ? workspaces : workspaces.map((w) => applying.has(w.id) && w.status === "READY" ? { ...w, status: "INITIALIZING" as const, startupStep: "PROFILE_CHECK" as const } : w),
    [workspaces, applying],
  );

  // Falls back to the first workspace, which also covers the selected one being deleted.
  const selected = shown.find((w) => w.id === selectedId) ?? shown.at(0) ?? null;

  return {
    workspaces: shown,
    selected,
    loading,
    deleting,
    error,
    dismissError: () => setError(null),
    select: setSelectedId,
    create,
    draft,
    launch,
    discardDraft,
    suggestName,
    rename,
    restart,
    remove,
    leave,
    acceptById,
    patch,
  };
}

function acceptFailure(error: unknown): string {
  if (error instanceof ApiError && error.status === 403) {
    return "That invitation was sent to another email address. Sign in with that address to accept it.";
  }
  if (error instanceof ApiError && error.status === 404) {
    return "That invitation has expired or was already used. Ask for a new one.";
  }
  if (error instanceof ApiError && error.status === 409) {
    return "That workspace already has as many collaborators as it can. Ask its owner to make room.";
  }
  return "Could not accept the invitation";
}

function without(ids: ReadonlySet<string>, id: string): ReadonlySet<string> {
  if (!ids.has(id)) return ids;
  const next = new Set(ids);
  next.delete(id);
  return next;
}

function applyProviderBinding(workspaces: readonly Workspace[], id: string, binding: ProviderBindingStatus): Workspace[] {
  return workspaces.map(workspace => workspace.id === id ? {
    ...workspace,
    restartRequired: binding.restartRequired,
    modelProvider: binding.active?.provider ?? workspace.modelProvider,
  } : workspace);
}
