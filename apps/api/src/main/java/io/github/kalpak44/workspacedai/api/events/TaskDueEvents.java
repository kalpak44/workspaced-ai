package io.github.kalpak44.workspacedai.api.events;

import io.github.kalpak44.workspacedai.api.compute.VmManager;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import io.github.kalpak44.workspacedai.api.session.SessionService;
import io.github.kalpak44.workspacedai.api.task.TaskFile;
import io.github.kalpak44.workspacedai.api.task.TaskRunner;
import io.github.kalpak44.workspacedai.api.workspace.WorkspaceRepository;
import java.time.Instant;
import java.util.UUID;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** Business checks happen outside the short event-store transactions. */
@Component
class TaskDueEvents {
  private final VmEventStore events;
  private final VmManager manager;
  private final WorkspaceRepository workspaces;
  private final WorkspaceRuntime runtime;
  private final SessionService sessions;

  record Run(UUID vmId, UUID workspaceId, UUID sessionId, String prompt) {}

  TaskDueEvents(
      VmEventStore events,
      VmManager manager,
      WorkspaceRepository workspaces,
      WorkspaceRuntime runtime,
      SessionService sessions) {
    this.events = events;
    this.manager = manager;
    this.workspaces = workspaces;
    this.runtime = runtime;
    this.sessions = sessions;
  }

  Run prepare(VmEventEntity event) {
    var payload = event.getPayload();
    var task = payload.required("task").asString();
    var minute = Instant.parse(payload.required("minute").asString());
    if (events.taskProcessed(event.getVmId(), task, minute)) return null;
    if (events.taskPendingBefore(event, task, minute))
      throw new IllegalStateException("earlier task event is pending");
    var workspace = runnableWorkspace(event.getVmId());
    if (workspace == null) return null;
    var file = TaskFile.parse(task, payload.required("prompt").asString());
    if (file.prompt().isBlank()) return null;
    try {
      var session = sessions.createForTask(workspace, task);
      return new Run(event.getVmId(), workspace, session.id(), TaskRunner.prompt(file));
    } catch (ResponseStatusException e) {
      if (refused(e)) return null;
      throw e;
    }
  }

  void deliver(Run run) {
    if (!run.workspaceId().equals(runnableWorkspace(run.vmId()))) return;
    try {
      sessions.send(run.workspaceId(), run.sessionId(), run.prompt());
    } catch (ResponseStatusException e) {
      if (!refused(e)) throw e;
    }
  }

  private UUID runnableWorkspace(UUID vmId) {
    // Use a fresh VM-manager view so a deleted or stopped VM cannot authorize a session.
    var vms = manager.vms();
    if (vms.size() > 10_000) throw new IllegalStateException("VM snapshot exceeds its limit");
    var vm = vms.stream().filter(v -> v.id().equals(vmId)).findFirst().orElse(null);
    if (vm == null || !"READY".equals(vm.status())) return null;
    var workspace = vm.workspaceId();
    if (!workspaces.existsById(workspace)
        || manager.vmIdFor(workspace).filter(vmId::equals).isEmpty()
        || runtime.harness(workspace).isEmpty()) return null;
    return workspace;
  }

  private static boolean refused(ResponseStatusException e) {
    return switch (e.getStatusCode().value()) {
      case 402, 403, 404 -> true;
      default -> false;
    };
  }
}
