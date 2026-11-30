package io.github.kalpak44.workspacedai.vmmanager.vm;

import jakarta.persistence.EntityManager;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import org.postgresql.PGConnection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.jdbc.autoconfigure.JdbcConnectionDetails;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Carries each {@link VmEvent} to every instance as a {@link VmEventReceived}, so each tells its
 * own event streams. A stream is held by whichever instance it connected to, which is rarely the
 * one that took the heartbeat or the request.
 *
 * <p>PostgreSQL's NOTIFY does the carrying, sent with the change's transaction where there is one,
 * so a change rolled back is never announced. Each instance LISTENs on a connection of its own,
 * outside the pool, since JPA has no way to receive a notification. The notice names the VM, and
 * the receiver reads it as committed rather than as the sender saw it.
 */
@Component
class VmEventChannel implements SmartLifecycle {

  static final String CHANNEL = "vm_manager_vm_event";
  static final String CHANGED = "changed";
  static final String DELETED = "deleted";

  private static final Logger LOG = LoggerFactory.getLogger(VmEventChannel.class);
  private static final int POLL_MILLIS = 5_000;
  private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);
  // A connection dropped without a reset only ever times out; a query on it fails instead.
  private static final long CHECK_NANOS = TimeUnit.SECONDS.toNanos(30);

  private final EntityManager entities;
  private final TransactionTemplate transactions;
  private final JdbcConnectionDetails database;
  private final VmRepository vms;
  private final ApplicationEventPublisher events;

  private volatile boolean running;
  private final AtomicReference<Connection> connection = new AtomicReference<>();
  private Thread receiver;
  // Only the receiver thread touches it.
  private long heardAt;

  VmEventChannel(
      EntityManager entities,
      TransactionTemplate transactions,
      JdbcConnectionDetails database,
      VmRepository vms,
      ApplicationEventPublisher events) {
    this.entities = entities;
    this.transactions = transactions;
    this.database = database;
    this.vms = vms;
    this.events = events;
  }

  /** Joins the change's transaction when it has one, and runs in one of its own otherwise. */
  @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT, fallbackExecution = true)
  void announce(VmEvent event) {
    var payload =
        switch (event) {
          case VmEvent.Changed(var vm) -> CHANGED + ":" + vm.id();
          case VmEvent.Deleted(var id) -> DELETED + ":" + id;
        };
    transactions.executeWithoutResult(
        _ ->
            entities
                .createNativeQuery("SELECT COUNT(*) FROM pg_notify(:channel, :payload)")
                .setParameter("channel", CHANNEL)
                .setParameter("payload", payload)
                .getSingleResult());
  }

  /**
   * Listening before this returns, so a change made as soon as the application is up is not missed.
   * A database not reachable yet is retried by the receiver.
   */
  @Override
  public synchronized void start() {
    running = true;
    try {
      connection.set(listen());
    } catch (SQLException e) {
      LOG.warn("could not listen for VM events yet; retrying", e);
    }
    receiver = Thread.ofPlatform().daemon().name("vm-events").start(this::receive);
  }

  @Override
  public synchronized void stop() {
    running = false;
    close();
    if (receiver != null) {
      receiver.interrupt();
    }
  }

  @Override
  public boolean isRunning() {
    return running;
  }

  private void receive() {
    var lost = false;
    while (running) {
      try {
        var current = connection.get();
        if (current == null) {
          current = listen();
          connection.set(current);
          if (!running) {
            close();
            return;
          }
          // Whatever was sent while it was down never arrives; the streams start over instead.
          if (lost) {
            events.publishEvent(new VmEventsMissed());
          }
        }
        lost = false;
        deliver(current);
      } catch (SQLException e) {
        if (!running) {
          return;
        }
        LOG.warn("lost the VM event channel; reconnecting", e);
        lost = true;
        close();
        LockSupport.parkNanos(RETRY_NANOS);
      }
    }
  }

  private Connection listen() throws SQLException {
    var options = new Properties();
    options.setProperty("user", database.getUsername());
    options.setProperty("password", database.getPassword());
    options.setProperty("tcpKeepAlive", "true");
    // Bounds the liveness query on a black-holed connection; well above the poll's own wait.
    options.setProperty("socketTimeout", "60");
    var listening = DriverManager.getConnection(database.getJdbcUrl(), options);
    heardAt = System.nanoTime();
    try (var statement = listening.createStatement()) {
      statement.execute("LISTEN " + CHANNEL);
    } catch (SQLException e) {
      listening.close();
      throw e;
    }
    return listening;
  }

  private void deliver(Connection current) throws SQLException {
    var notifications = current.unwrap(PGConnection.class).getNotifications(POLL_MILLIS);
    if (notifications != null && notifications.length > 0) {
      heardAt = System.nanoTime();
      for (var notification : notifications) {
        deliver(notification.getParameter());
      }
    } else if (System.nanoTime() - heardAt > CHECK_NANOS) {
      try (var statement = current.createStatement()) {
        statement.execute("SELECT 1");
      }
      heardAt = System.nanoTime();
    }
  }

  void deliver(String payload) {
    var parts = payload.split(":", 2);
    try {
      var id = UUID.fromString(parts[1]);
      switch (parts[0]) {
        // A VM deleted since is left to its own notice, which follows.
        case CHANGED ->
            vms.findById(id)
                .ifPresent(vm -> events.publishEvent(new VmEventReceived(new VmEvent.Changed(vm))));
        case DELETED -> events.publishEvent(new VmEventReceived(new VmEvent.Deleted(id)));
        default -> LOG.warn("ignored a VM event notice of unknown kind {}", payload);
      }
    } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
      LOG.warn("ignored a malformed VM event notice {}", payload, e);
    } catch (RuntimeException e) {
      // One VM that cannot be read must not end the receiver for every other.
      LOG.warn("could not relay the VM event notice {}", payload, e);
    }
  }

  private void close() {
    var current = connection.getAndSet(null);
    if (current != null) {
      try {
        current.close();
      } catch (SQLException _) {
        // Already unusable; a new one is opened if still running.
      }
    }
  }
}
