package io.github.kalpak44.workspacedai.api.secret;

import io.github.kalpak44.workspacedai.api.harness.Harness;
import io.github.kalpak44.workspacedai.api.provider.ModelProvider;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceEntity;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

/**
 * Stores names only after VM-local writes are acknowledged, with a short database lease fencing
 * concurrent changes. Legacy runtimes retain their transactional update path. Each change marks the
 * workspace as needing a restart because the harness reads its environment only at startup.
 */
@Service
public class SecretService {
  private static final String NO_WORKSPACE_PREFIX = "no workspace ";

  /** How many a user may add to one workspace, the provider's key not counted. */
  public static final int MAX_SECRETS = 50;

  // Set by the API for the harness; a user secret of the same name would lock the API out.
  private static final Set<String> HARNESS_VARIABLES =
      Set.of(
          Harness.PASSWORD_VARIABLE,
          "OPENCODE_SERVER_PASSWORD",
          "OPENCODE_SERVER_USERNAME",
          Harness.TIME_ZONE_VARIABLE,
          Harness.HOSTNAME_VARIABLE,
          Harness.ADDRESS_VARIABLE);

  private final WorkspaceRepository workspaces;
  private final WorkspaceSecretRepository secrets;
  private final WorkspaceRuntime runtime;
  private final TransactionTemplate transactions;
  private final SecretOperations operations;

  public SecretService(
      WorkspaceRepository workspaces,
      WorkspaceSecretRepository secrets,
      WorkspaceRuntime runtime,
      TransactionTemplate transactions,
      SecretOperations operations) {
    this.transactions = transactions;
    this.operations = operations;
    this.workspaces = workspaces;
    this.secrets = secrets;
    this.runtime = runtime;
  }

  /** The provider's key first, which is not stored here, then the user's in the order added. */
  @Transactional(readOnly = true)
  public List<Secret> list(UUID workspaceId) {
    var workspace = workspace(workspaceId);
    var managed =
        ModelProvider.byId(workspace.getModelProvider()).stream()
            .map(p -> new Secret(p.apiKeyVariable(), true));
    var stored =
        secrets.findAllByWorkspaceIdOrderByCreatedAtAscNameAsc(workspaceId).stream()
            .map(e -> new Secret(e.getName(), false));
    return Stream.concat(managed, stored).toList();
  }

  public Secret add(UUID workspaceId, String name, String value) {
    if (runtime.secretsOnVm(workspaceId)) return addLocal(workspaceId, name, value);
    return transactions.execute(_ -> addLegacy(workspaceId, name, value));
  }

  private Secret addLegacy(UUID workspaceId, String name, String value) {
    var workspace =
        workspaces
            .findLockedById(workspaceId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND, NO_WORKSPACE_PREFIX + workspaceId));
    if (HARNESS_VARIABLES.contains(name)) {
      throw conflict(name + " is set by the workspace's harness");
    }
    if (reserved(name)) {
      throw conflict(name + " is set by the workspace's model provider");
    }
    if (secrets.findByWorkspaceIdAndName(workspaceId, name).isPresent()) {
      throw conflict("the workspace already has a secret " + name);
    }
    // The VM manager holds the same limit; checking here first spares it the call.
    if (secrets.countByWorkspaceId(workspaceId) >= MAX_SECRETS) {
      throw conflict("a workspace holds at most " + MAX_SECRETS + " secrets; remove one first");
    }
    secrets.saveAndFlush(new WorkspaceSecretEntity(workspaceId, name));
    workspace.setSecretsPendingRestart(true);
    try {
      runtime.putSecret(workspaceId, name, value);
    } catch (IllegalStateException e) {
      throw new ResponseStatusException(HttpStatus.CONFLICT, "the workspace has no VM yet", e);
    }
    return new Secret(name, false);
  }

  public void remove(UUID workspaceId, String name) {
    if (runtime.secretsOnVm(workspaceId)) {
      removeLocal(workspaceId, name);
      return;
    }
    transactions.executeWithoutResult(_ -> removeLegacy(workspaceId, name));
  }

  private void removeLegacy(UUID workspaceId, String name) {
    var workspace =
        workspaces
            .findLockedById(workspaceId)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND, NO_WORKSPACE_PREFIX + workspaceId));
    if (HARNESS_VARIABLES.contains(name)) {
      throw conflict(name + " is set by the workspace's harness");
    }
    if (reserved(name)) {
      throw conflict(name + " is set by the workspace's model provider");
    }
    var secret =
        secrets
            .findByWorkspaceIdAndName(workspaceId, name)
            .orElseThrow(
                () ->
                    new ResponseStatusException(
                        HttpStatus.NOT_FOUND, "the workspace has no secret " + name));
    secrets.delete(secret);
    secrets.flush();
    workspace.setSecretsPendingRestart(true);
    runtime.removeSecret(workspaceId, name);
  }

  private Secret addLocal(UUID id, String name, String value) {
    var token = operations.acquire(id);
    try {
      validateLocal(id, name, true);
      try {
        runtime.putSecret(id, name, value);
      } catch (IllegalStateException e) {
        throw new ResponseStatusException(
            HttpStatus.CONFLICT, "start the workspace first; the workspace has no connected VM", e);
      }
      transactions.executeWithoutResult(
          _ -> {
            operations.requireOwned(id, token);
            var workspace = workspaces.findLockedById(id).orElseThrow();
            secrets.saveAndFlush(new WorkspaceSecretEntity(id, name));
            workspace.setSecretsPendingRestart(true);
          });
      return new Secret(name, false);
    } finally {
      operations.release(id, token);
    }
  }

  private void removeLocal(UUID id, String name) {
    var token = operations.acquire(id);
    try {
      validateLocal(id, name, false);
      runtime.removeSecret(id, name);
      transactions.executeWithoutResult(
          _ -> {
            operations.requireOwned(id, token);
            var workspace = workspaces.findLockedById(id).orElseThrow();
            secrets.findByWorkspaceIdAndName(id, name).ifPresent(secrets::delete);
            workspace.setSecretsPendingRestart(true);
          });
    } finally {
      operations.release(id, token);
    }
  }

  private void validateLocal(UUID id, String name, boolean adding) {
    workspace(id);
    if (HARNESS_VARIABLES.contains(name) || name.startsWith("OPENCODE_"))
      throw conflict(name + " is set by the workspace's harness");
    if (reserved(name)) throw conflict(name + " is set by the workspace's model provider");
    var exists = secrets.findByWorkspaceIdAndName(id, name).isPresent();
    if (adding && exists) throw conflict("the workspace already has a secret " + name);
    if (!adding && !exists)
      throw new ResponseStatusException(
          HttpStatus.NOT_FOUND, "the workspace has no secret " + name);
    if (adding && secrets.countByWorkspaceId(id) >= MAX_SECRETS)
      throw conflict("a workspace holds at most 50 secrets; remove one first");
  }

  private WorkspaceEntity workspace(UUID id) {
    return workspaces
        .findById(id)
        .orElseThrow(
            () -> new ResponseStatusException(HttpStatus.NOT_FOUND, NO_WORKSPACE_PREFIX + id));
  }

  /** A user secret of the same name would shadow what the provider sets. */
  private static boolean reserved(String name) {
    return name.equals("WORKSPACED_AI_PROVIDER")
        || Arrays.stream(ModelProvider.values()).anyMatch(p -> p.reserves(name));
  }

  private static ResponseStatusException conflict(String detail) {
    return new ResponseStatusException(HttpStatus.CONFLICT, detail);
  }
}
