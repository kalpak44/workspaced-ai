package io.github.kalpak44.workspacedai.api;

import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.util.List;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Test-only database fixtures, executed through JPA in their own committed transaction. */
public final class JpaFixtures {
  private final EntityManager entities;
  private final TransactionTemplate transactions;

  JpaFixtures(EntityManager entities, PlatformTransactionManager manager) {
    this.entities = entities;
    transactions = new TransactionTemplate(manager);
  }

  public void update(String sql, Object... values) {
    transactions.executeWithoutResult(_ -> query(sql, values).executeUpdate());
  }

  public <T> T queryForObject(String sql, Class<T> type, Object... values) {
    return transactions.execute(_ -> type.cast(query(sql, values).getSingleResult()));
  }

  public <T> List<T> queryForList(String sql, Class<T> type, Object... values) {
    return transactions.execute(
        _ -> query(sql, values).getResultList().stream().map(type::cast).toList());
  }

  private Query query(String sql, Object[] values) {
    // Fixture SQL has positional placeholders and no question marks in quoted literals.
    var numbered = new StringBuilder();
    int position = 1;
    for (char c : sql.toCharArray()) {
      if (c == '?') numbered.append('?').append(position++);
      else numbered.append(c);
    }
    var query = entities.createNativeQuery(numbered.toString());
    for (int i = 0; i < values.length; i++) query.setParameter(i + 1, values[i]);
    return query;
  }
}
