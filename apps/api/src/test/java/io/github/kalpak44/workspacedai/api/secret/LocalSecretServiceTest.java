package io.github.kalpak44.workspacedai.api.secret;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.github.kalpak44.workspacedai.api.TestDatabase;
import io.github.kalpak44.workspacedai.api.TestRuntime;
import io.github.kalpak44.workspacedai.api.TestUsers;
import io.github.kalpak44.workspacedai.api.compute.VmSecretRefusedException;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceEntity;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@SpringBootTest
@Import({TestDatabase.class, TestRuntime.class})
class LocalSecretServiceTest {
  @MockitoBean WorkspaceRuntime runtime;
  @Autowired SecretService service;
  @Autowired WorkspaceRepository workspaces;
  @Autowired WorkspaceSecretRepository secrets;
  @Autowired SecretOperations operations;
  UUID id;

  @BeforeEach
  void setup() {
    id =
        workspaces
            .saveAndFlush(
                new WorkspaceEntity(TestUsers.ADMIN, "Local secrets", "openrouter", "UTC"))
            .getId();
    when(runtime.secretsOnVm(id)).thenReturn(true);
  }

  @Test
  void waitsForAcknowledgementOutsideATransactionAndThenStoresOnlyTheName() {
    doAnswer(
            _ -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              assertThat(secrets.findByWorkspaceIdAndName(id, "TOKEN")).isEmpty();
              return null;
            })
        .when(runtime)
        .putSecret(id, "TOKEN", "private-value");
    service.add(id, "TOKEN", "private-value");
    assertThat(service.list(id)).extracting(Secret::name).contains("TOKEN");
    assertThat(workspaces.findById(id).orElseThrow().isSecretsPendingRestart()).isTrue();
    doAnswer(
            _ -> {
              assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
              return null;
            })
        .when(runtime)
        .removeSecret(id, "TOKEN");
    service.remove(id, "TOKEN");
    assertThat(service.list(id)).extracting(Secret::name).doesNotContain("TOKEN");
  }

  @Test
  void stoppedWriteReturnsClear409WithoutRecordingAName() {
    doThrow(new VmSecretRefusedException("start the workspace first; the VM is not connected"))
        .when(runtime)
        .putSecret(id, "TOKEN", "x");
    assertThatThrownBy(() -> service.add(id, "TOKEN", "x"))
        .hasMessageContaining("409")
        .hasMessageContaining("start the workspace first");
    assertThat(secrets.findByWorkspaceIdAndName(id, "TOKEN")).isEmpty();
    doThrow(new IllegalStateException("no VM")).when(runtime).putSecret(id, "OTHER", "x");
    assertThatThrownBy(() -> service.add(id, "OTHER", "x"))
        .hasMessageContaining("start the workspace first");
  }

  @Test
  void stoppedDeleteRetainsTheNameAndReleasesTheOperation() {
    secrets.saveAndFlush(new WorkspaceSecretEntity(id, "TOKEN"));
    doThrow(new VmSecretRefusedException("start the workspace first"))
        .when(runtime)
        .removeSecret(id, "TOKEN");
    assertThatThrownBy(() -> service.remove(id, "TOKEN")).hasMessageContaining("409");
    assertThat(secrets.findByWorkspaceIdAndName(id, "TOKEN")).isPresent();
    var lease = operations.acquire(id);
    operations.release(id, lease);
  }

  @Test
  void rejectsReservedDuplicateMissingAndConcurrentChangesBeforeCallingVm() {
    for (var name : new String[] {"OPENCODE_CUSTOM", "USER_TIMEZONE", "OPENROUTER_API_KEY"})
      assertThatThrownBy(() -> service.add(id, name, "x")).hasMessageContaining("409");
    secrets.saveAndFlush(new WorkspaceSecretEntity(id, "TOKEN"));
    assertThatThrownBy(() -> service.add(id, "TOKEN", "x")).hasMessageContaining("already has");
    assertThatThrownBy(() -> service.remove(id, "MISSING")).hasMessageContaining("404");
    var lease = operations.acquire(id);
    assertThatThrownBy(() -> service.add(id, "OTHER", "x")).hasMessageContaining("in progress");
    operations.release(id, UUID.randomUUID());
    assertThatThrownBy(() -> operations.acquire(id)).hasMessageContaining("in progress");
    operations.release(id, lease);
    verify(runtime, never()).putSecret(any(), any(), any());
    verify(runtime, never()).removeSecret(any(), any());
  }
}
