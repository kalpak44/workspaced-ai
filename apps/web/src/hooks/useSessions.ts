import { useEffect, useState } from "react";
import { createSession, deleteSession, listSessions, type Session } from "../api/sessionsApi";

export type { Session } from "../api/sessionsApi";

/**
 * A workspace's chat sessions. Like the workspace list, it changes only once the API has
 * accepted the change. Pass null while the workspace has no running harness to ask.
 */
export function useSessions(workspaceId: string | null) {
  const [sessions, setSessions] = useState<Session[]>([]);
  // Loading from the first render, so nothing reads "no sessions" before the fetch began.
  const [loading, setLoading] = useState(workspaceId !== null);
  const [error, setError] = useState<string | null>(null);
  const [deleting, setDeleting] = useState<ReadonlySet<string>>(new Set());

  useEffect(() => {
    setSessions([]);
    setError(null);
    if (workspaceId === null) {
      setLoading(false);
      return undefined;
    }
    let active = true;
    setLoading(true);
    listSessions(workspaceId)
      .then((list) => active && setSessions(list))
      .catch(() => active && setError("Could not load the sessions"))
      .finally(() => active && setLoading(false));
    return () => {
      active = false;
    };
  }, [workspaceId]);

  /** Resolves the new session once it exists, or null when the API refused it. */
  const create = (): Promise<Session | null> => {
    if (workspaceId === null) {
      return Promise.resolve(null);
    }
    return createSession(workspaceId).then(
      (session) => {
        setSessions((current) => [...current, session]);
        return session;
      },
      () => {
        setError("Could not start a session. Is the workspace ready?");
        return null;
      },
    );
  };

  /** Resolves once the session is gone, or the deletion failed and was reported. */
  const remove = async (id: string): Promise<boolean> => {
    if (workspaceId === null) {
      return false;
    }
    const settle = () =>
      setDeleting((current) => {
        const next = new Set(current);
        next.delete(id);
        return next;
      });
    setDeleting((current) => new Set(current).add(id));
    try {
      await deleteSession(workspaceId, id);
      setSessions((current) => current.filter((s) => s.id !== id));
      return true;
    } catch {
      setError("Could not delete the session");
      return false;
    } finally {
      settle();
    }
  };

  /**
   * Deletes several, a few at a time, so a long list does not flood the workspace. Each that fails
   * stays in the list; the count of those is reported once.
   */
  const removeMany = async (ids: readonly string[]): Promise<void> => {
    if (workspaceId === null) return;
    setDeleting((current) => new Set([...current, ...ids]));
    const queue = [...ids];
    let failed = 0;
    const worker = async (): Promise<void> => {
      const id = queue.shift();
      if (id === undefined) return;

      try {
        await deleteSession(workspaceId, id);
        setSessions((current) => current.filter((s) => s.id !== id));
      } catch {
        failed++;
      }
      setDeleting((current) => {
        const next = new Set(current);
        next.delete(id);
        return next;
      });
      return worker();
    };
    await Promise.all(Array.from({ length: Math.min(4, ids.length) }, worker));
    if (failed > 0) {
      setError(failed === 1 ? "Could not delete 1 session" : `Could not delete ${failed} sessions`);
    }
  };

  /** The agent named a session; nothing to send, the API stored it already. */
  const retitle = (id: string, title: string) =>
    setSessions((current) => current.map((s) => (s.id === id ? { ...s, title } : s)));

  return {
    sessions,
    loading,
    deleting,
    error,
    dismissError: () => setError(null),
    create,
    remove,
    removeMany,
    retitle,
  };
}
