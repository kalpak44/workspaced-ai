package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Where VMs are kept, shared by every instance.
 *
 * @see JpaVmRepository
 */
public interface VmRepository {

  /** Oldest first. */
  List<Vm> findAll();

  /** Oldest first. */
  List<Vm> findByWorkspaceId(UUID workspaceId);

  Optional<Vm> findById(UUID id);

  Vm save(Vm vm);

  /** False when a VM with its id is already kept, which is then left as it is. */
  boolean insertIfAbsent(Vm vm);

  /** Applies the change atomically; empty when there is no such VM. */
  Optional<Vm> update(UUID id, UnaryOperator<Vm> change);

  /** False when there was no such VM. */
  boolean deleteById(UUID id);
}
