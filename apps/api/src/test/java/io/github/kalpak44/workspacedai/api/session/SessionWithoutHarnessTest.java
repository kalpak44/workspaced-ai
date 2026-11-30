package io.github.kalpak44.workspacedai.api.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kalpak44.workspacedai.api.TestDatabase;
import io.github.kalpak44.workspacedai.api.TestRuntime;
import io.github.kalpak44.workspacedai.api.TestUsers;
import io.github.kalpak44.workspacedai.api.harness.HarnessUnavailableException;
import io.github.kalpak44.workspacedai.api.settings.SessionTtlSettings;
import io.github.kalpak44.workspacedai.api.settings.SettingsService;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceEntity;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** No harness configured, as for a workspace whose pod is gone. */
@SpringBootTest
@Import({TestDatabase.class, TestRuntime.class})
class SessionWithoutHarnessTest {

  @Autowired SessionService service;
  @Autowired WorkspaceRepository workspaces;
  @Autowired WorkspaceSessionRepository sessions;
  @Autowired SessionExpiryService expiry;
  @Autowired SessionExpiryScheduler cleanup;
  @Autowired SettingsService settings;

  UUID workspace;

  @BeforeEach
  void setUp() {
    workspaces.deleteAll();
    workspace =
        workspaces
            .save(new WorkspaceEntity(TestUsers.ADMIN, "Research", "openrouter", "UTC"))
            .getId();
  }

  @Test
  void defersAutomaticDeletionUntilTheHarnessCanCleanUpItsFiles() {
    var stored =
        sessions.save(
            new WorkspaceSessionEntity(
                UUID.randomUUID(), workspace, TestUsers.ADMIN, "/p", "ses_1"));
    settings.setSessionTtl(workspace, new SessionTtlSettings(true, 1));
    assertThat(expiry.candidates(workspace)).isEmpty();
    assertThat(expiry.expire(stored.getId())).isFalse();
    cleanup.cleanup();
    assertThat(sessions.existsById(stored.getId())).isTrue();
  }

  @Test
  void cannotStartOrChatInASessionWithNoHarness() {
    assertThatThrownBy(() -> service.create(workspace, TestUsers.ADMIN))
        .isInstanceOf(HarnessUnavailableException.class);
    var stored =
        sessions.save(
            new WorkspaceSessionEntity(
                UUID.randomUUID(), workspace, TestUsers.ADMIN, "/p", "ses_1"));
    var entityId = stored.getId();
    assertThatThrownBy(() -> service.send(workspace, entityId, "hi"))
        .isInstanceOf(HarnessUnavailableException.class);
    var entityId2 = stored.getId();
    assertThatThrownBy(() -> service.target(workspace, entityId2))
        .isInstanceOf(HarnessUnavailableException.class);
  }

  @Test
  void stillDeletesASessionWhoseHarnessIsGone() {
    var stored =
        sessions.save(
            new WorkspaceSessionEntity(
                UUID.randomUUID(), workspace, TestUsers.ADMIN, "/p", "ses_1"));
    service.delete(workspace, stored.getId());
    assertThat(sessions.findAll()).isEmpty();
  }
}
