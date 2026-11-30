package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps VMs in PostgreSQL, so every instance sees the same ones. A change goes through the row
 * locked first, so two instances changing one VM apply one after the other.
 */
@Repository
@Transactional
class JpaVmRepository implements VmRepository {

  private final VmEntityRepository vms;

  JpaVmRepository(VmEntityRepository vms) {
    this.vms = vms;
  }

  @Override
  @Transactional(readOnly = true)
  public List<Vm> findAll() {
    return vms.findAllByOrderByCreatedAtAscIdAsc().stream().map(VmEntity::toVm).toList();
  }

  @Override
  @Transactional(readOnly = true)
  public List<Vm> findByWorkspaceId(UUID workspaceId) {
    return vms.findByWorkspaceIdOrderByCreatedAtAscIdAsc(workspaceId).stream()
        .map(VmEntity::toVm)
        .toList();
  }

  @Override
  @Transactional(readOnly = true)
  public Optional<Vm> findById(UUID id) {
    return vms.findById(id).map(VmEntity::toVm);
  }

  @Override
  public Vm save(Vm vm) {
    var entity = vms.findLockedById(vm.id()).orElseGet(() -> new VmEntity(vm));
    entity.replace(vm);
    vms.save(entity);
    return vm;
  }

  @Override
  public boolean insertIfAbsent(Vm vm) {
    return vms.insertIfAbsent(
            vm.id(),
            vm.workspaceId(),
            vm.userId(),
            vm.serverType(),
            vm.serverId(),
            vm.status().name(),
            vm.ipv4(),
            vm.ipv6(),
            vm.createdAt(),
            vm.lastSeenAt())
        == 1;
  }

  @Override
  public Optional<Vm> update(UUID id, UnaryOperator<Vm> change) {
    return vms.findLockedById(id)
        .map(
            entity -> {
              var changed = change.apply(entity.toVm());
              entity.replace(changed);
              return changed;
            });
  }

  @Override
  public boolean deleteById(UUID id) {
    return vms.findLockedById(id)
        .map(
            entity -> {
              vms.delete(entity);
              return true;
            })
        .orElse(false);
  }
}
