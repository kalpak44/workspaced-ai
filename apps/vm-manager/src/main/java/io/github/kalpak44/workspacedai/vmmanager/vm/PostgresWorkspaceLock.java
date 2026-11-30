package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.EntityManager;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * A PostgreSQL advisory lock held by the action's transaction, so an instance that dies holding it
 * frees it with its connection. The store's writes join that transaction and commit with it.
 */
@Component
class PostgresWorkspaceLock implements WorkspaceLock {

  // The two-key form keeps these apart from any single-key advisory lock in the database.
  private static final int NAMESPACE = 0x766d6372;

  private final EntityManager entities;
  private final TransactionTemplate transactions;

  PostgresWorkspaceLock(EntityManager entities, TransactionTemplate transactions) {
    this.entities = entities;
    this.transactions = transactions;
  }

  @Override
  public <T> T call(UUID workspaceId, Supplier<T> action) {
    return transactions.execute(
        _ -> {
          entities
              .createNativeQuery("SELECT COUNT(*) FROM pg_advisory_xact_lock(:namespace, :key)")
              .setParameter("namespace", NAMESPACE)
              .setParameter("key", workspaceId.hashCode())
              .getSingleResult();
          return action.get();
        });
  }
}
