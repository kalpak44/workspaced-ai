package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A PostgreSQL advisory lock held by the action's transaction, so an instance that dies holding it
 * frees it with its connection. The store's writes join that transaction and commit with it.
 *
 * <p>The transaction keeps one pooled connection through the action's calls to Hetzner and Vault,
 * so a create waiting its turn gives up after a while rather than holding a second one for as long
 * as the first takes.
 */
@Component
class PostgresWorkspaceLock implements WorkspaceLock {

  private final EntityManager entities;
  private final TransactionTemplate transactions;
  private final Duration wait;

  PostgresWorkspaceLock(
      EntityManager entities,
      TransactionTemplate transactions,
      @Value("${workspaced.vm.create-lock-wait:30s}") Duration wait) {
    this.entities = entities;
    this.transactions = transactions;
    this.wait = wait;
  }

  @Override
  public <T> T call(UUID workspaceId, Supplier<T> action) {
    return transactions.execute(
        _ -> {
          lock(workspaceId);
          return action.get();
        });
  }

  private void lock(UUID workspaceId) {
    // SET takes no bind parameter; the value is a number this app formats, never input.
    entities
        .createNativeQuery("SET LOCAL lock_timeout = '" + wait.toMillis() + "ms'")
        .executeUpdate();
    try {
      entities
          .createNativeQuery("SELECT COUNT(*) FROM pg_advisory_xact_lock(:key)")
          .setParameter("key", key(workspaceId))
          .getSingleResult();
    } catch (PersistenceException e) {
      if (lockTimedOut(e)) {
        throw new WorkspaceBusyException();
      }
      throw e;
    }
    entities.createNativeQuery("SET LOCAL lock_timeout = 0").executeUpdate();
  }

  // PostgreSQL's lock_not_available, which lock_timeout raises.
  private static boolean lockTimedOut(Throwable e) {
    for (var cause = e; cause != null; cause = cause.getCause()) {
      if (cause instanceof SQLException sql && "55P03".equals(sql.getSQLState())) {
        return true;
      }
    }
    return false;
  }

  // All 128 bits folded into 64, so two workspaces share a lock only by a negligible chance.
  static long key(UUID workspaceId) {
    return workspaceId.getMostSignificantBits() ^ workspaceId.getLeastSignificantBits();
  }
}
