package io.github.kalpak44.workspacedai.agenthub.events;

import static org.assertj.core.api.Assertions.*;

import io.github.kalpak44.workspacedai.agenthub.TestDatabase;
import io.github.kalpak44.workspacedai.agenthub.control.EnvelopeCodec.Envelope;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest
@Import(TestDatabase.class)
class VmEventStoreTest {
  @Autowired VmEventStore store;
  @Autowired VmEventRepository events;
  @Autowired EventRetention retention;
  @Autowired TransactionTemplate transactions;
  @Autowired JdbcConnectionDetails database;
  @Autowired JdbcTemplate jdbc;
  @Autowired Clock clock;
  private final JsonMapper json = JsonMapper.builder().build();

  @Test
  void duplicatesAreContentCheckedAndCommitNotifiesOnlyOnce() throws Exception {
    var vm = UUID.randomUUID();
    var event = event("{\"area\":\"tasks\",\"future\":1}");
    try (var listener =
        DriverManager.getConnection(
            database.getJdbcUrl(), database.getUsername(), database.getPassword())) {
      listener.createStatement().execute("LISTEN vm_event");
      assertThat(store.accept(vm, event)).isEqualTo(VmEventStore.Outcome.STORED);
      assertThat(events.findById(event.id()))
          .get()
          .satisfies(
              row -> {
                assertThat(row.getId()).isEqualTo(event.id());
                assertThat(row.getVmId()).isEqualTo(vm);
                assertThat(row.getType()).isEqualTo(event.type());
                assertThat(row.getPayload()).isEqualTo(event.payload());
                assertThat(row.getReceivedAt()).isBeforeOrEqualTo(clock.instant());
                assertThat(row.getProcessedAt()).isNull();
              });
      var reordered =
          new Envelope(
              event.id(), event.type(), null, json.readTree("{\"future\":1,\"area\":\"tasks\"}"));
      assertThat(store.accept(vm, reordered)).isEqualTo(VmEventStore.Outcome.DUPLICATE);
      assertThat(store.accept(UUID.randomUUID(), event)).isEqualTo(VmEventStore.Outcome.CONFLICT);
      assertThat(
              store.accept(
                  vm,
                  new Envelope(
                      event.id(), event.type(), null, json.readTree("{\"area\":\"services\"}"))))
          .isEqualTo(VmEventStore.Outcome.CONFLICT);
      assertThat(
              store.accept(
                  vm, new Envelope(event.id(), "event.services.status", null, event.payload())))
          .isEqualTo(VmEventStore.Outcome.CONFLICT);
      transactions.executeWithoutResult(_ -> events.notifyStored("barrier"));
      var notices = listener.unwrap(PGConnection.class).getNotifications(1000);
      assertThat(Arrays.stream(notices).map(n -> n.getParameter()))
          .containsExactly(event.id(), "barrier");
      assertThat(events.findAll().stream().filter(e -> e.getId().equals(event.id()))).hasSize(1);
    }
  }

  @Test
  void rollbackLeavesNeitherRowNorNotification() throws Exception {
    var event = event("{\"area\":\"tasks\"}");
    try (var listener =
        DriverManager.getConnection(
            database.getJdbcUrl(), database.getUsername(), database.getPassword())) {
      listener.createStatement().execute("LISTEN vm_event");
      transactions.executeWithoutResult(
          status -> {
            assertThat(store.accept(UUID.randomUUID(), event))
                .isEqualTo(VmEventStore.Outcome.STORED);
            status.setRollbackOnly();
          });
      assertThat(events.findById(event.id())).isEmpty();
      transactions.executeWithoutResult(_ -> events.notifyStored("barrier"));
      assertThat(
              Arrays.stream(listener.unwrap(PGConnection.class).getNotifications(1000))
                  .map(n -> n.getParameter()))
          .containsExactly("barrier");
    }
  }

  @Test
  void concurrentRetriesStoreOneRow() throws Exception {
    var vm = UUID.randomUUID();
    var event = event("{\"area\":\"tasks\"}");
    var results =
        IntStream.range(0, 12)
            .mapToObj(_ -> CompletableFuture.supplyAsync(() -> store.accept(vm, event)))
            .toList();
    CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
    assertThat(results.stream().map(CompletableFuture::join))
        .containsOnly(VmEventStore.Outcome.STORED, VmEventStore.Outcome.DUPLICATE)
        .filteredOn(o -> o == VmEventStore.Outcome.STORED)
        .hasSize(1);
  }

  @Test
  void retentionDeletesOnlyRowsProcessedMoreThanSevenDaysAgoAndIsLocked() {
    var now = clock.instant();
    var old = event("{}");
    var recent = event("{}");
    var unprocessed = event("{}");
    var oldReceipt = now.minus(Duration.ofDays(30));
    for (var event : new Envelope[] {old, recent, unprocessed}) {
      transactions.executeWithoutResult(
          _ -> events.insert(event.id(), UUID.randomUUID(), event.type(), "{}", oldReceipt));
    }
    jdbc.update(
        "UPDATE vm_event SET processed_at = ? WHERE id = ?",
        Timestamp.from(now.minus(Duration.ofDays(8))),
        old.id());
    jdbc.update(
        "UPDATE vm_event SET processed_at = ? WHERE id = ?",
        Timestamp.from(now.minus(Duration.ofDays(6))),
        recent.id());
    // A held lease on the shared table prevents this replica from running the same job.
    jdbc.update(
        """
        INSERT INTO shedlock(name,lock_until,locked_at,locked_by)
        VALUES ('agent-hub-event-retention', (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') + interval '1 hour',
                CURRENT_TIMESTAMP AT TIME ZONE 'UTC', 'peer')
        ON CONFLICT(name) DO UPDATE SET lock_until=excluded.lock_until
        """);
    retention.deleteProcessed();
    assertThat(events.existsById(old.id())).isTrue();
    jdbc.update(
        """
        UPDATE shedlock SET lock_until = (CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - interval '1 second'
        WHERE name='agent-hub-event-retention'
        """);
    retention.deleteProcessed();
    assertThat(events.existsById(old.id())).isFalse();
    assertThat(events.existsById(recent.id())).isTrue();
    assertThat(events.existsById(unprocessed.id())).isTrue();
  }

  private Envelope event(String payload) {
    return new Envelope(
        UUID.randomUUID().toString(), "event.files.changed", null, json.readTree(payload));
  }
}
