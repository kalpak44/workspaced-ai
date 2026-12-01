package io.github.kalpak44.workspacedai.api.events;

import io.github.kalpak44.workspacedai.api.workspace.WorkspaceEvents;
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
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/** Dedicated LISTEN connection: JPA cannot receive PostgreSQL notifications. */
@Component
class VmEventChannel implements SmartLifecycle {

  static final String CHANNEL = "vm_event";
  static final String FILES_CHANNEL = "workspace_files_changed";

  private static final Logger LOG = LoggerFactory.getLogger(VmEventChannel.class);
  private static final int POLL_MILLIS = 5_000;
  private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);
  // A connection dropped without a reset only ever times out; a query on it fails instead.
  private static final long CHECK_NANOS = TimeUnit.SECONDS.toNanos(30);

  private final JdbcConnectionDetails database;
  private final VmEventConsumer consumer;
  private final WorkspaceEvents events;
  private final EventFeatures features;

  private volatile boolean running;
  private final AtomicReference<Connection> connection = new AtomicReference<>();
  private Thread receiver;
  // Only the receiver thread touches it.
  private long heardAt;

  VmEventChannel(
      JdbcConnectionDetails database,
      VmEventConsumer consumer,
      WorkspaceEvents events,
      EventFeatures features) {
    this.database = database;
    this.consumer = consumer;
    this.events = events;
    this.features = features;
  }

  @Override
  public boolean isAutoStartup() {
    return features.eventsV1();
  }

  /**
   * Listening before this returns, so a change made as soon as the application is up is not missed.
   * A database not reachable yet is retried by the receiver.
   */
  @Override
  public synchronized void start() {
    if (!features.eventsV1() || running) return;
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
          consumer.poll();
        }
        deliver(current);
      } catch (SQLException e) {
        if (!running) {
          return;
        }
        LOG.warn("lost the VM event channel; reconnecting", e);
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
    options.setProperty("connectTimeout", "5");
    // Bounds the liveness query on a black-holed connection; well above the poll's own wait.
    options.setProperty("socketTimeout", "60");
    var listening = DriverManager.getConnection(database.getJdbcUrl(), options);
    heardAt = System.nanoTime();
    try (var statement = listening.createStatement()) {
      statement.execute("LISTEN " + CHANNEL);
      statement.execute("LISTEN " + FILES_CHANNEL);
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
        if (FILES_CHANNEL.equals(notification.getName())) {
          deliver(notification.getParameter());
        }
      }
      consumer.poll();
      if (!running) {
        close();
      }
    } else if (System.nanoTime() - heardAt > CHECK_NANOS) {
      try (var statement = current.createStatement()) {
        statement.execute("SELECT 1");
      }
      heardAt = System.nanoTime();
    }
  }

  void deliver(String payload) {
    var parts = payload.split(":", 3);
    try {
      events.publishFilesChanged(UUID.fromString(parts[0]), parts[1], parts[2]);
    } catch (IllegalArgumentException | ArrayIndexOutOfBoundsException e) {
      LOG.warn("Ignored malformed workspace file notice");
    } catch (RuntimeException e) {
      LOG.warn("Could not relay workspace file notice", e);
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
