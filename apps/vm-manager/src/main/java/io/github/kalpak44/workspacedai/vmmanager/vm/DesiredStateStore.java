package io.github.kalpak44.workspacedai.vmmanager.vm;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;

/** Serializes snapshots with the parent VM row, including concurrent first documents. */
@Repository
@Transactional
class DesiredStateStore {
  private final DesiredStateRepository states;
  private final VmEntityRepository vms;
  private final JsonMapper json;

  DesiredStateStore(DesiredStateRepository states, VmEntityRepository vms, JsonMapper json) {
    this.states = states;
    this.vms = vms;
    this.json = json;
  }

  @Transactional(readOnly = true)
  public Optional<DesiredState> current(UUID id) {
    return states.findById(id).map(DesiredStateEntity::document);
  }

  @Transactional(readOnly = true)
  public Vm status(Vm vm) {
    var state = states.findById(vm.id()).filter(DesiredStateEntity::negotiated);
    if (vm.status() == VmStatus.STOPPED || state.isEmpty()) return vm;
    if (state.get().pending()) return vm.withStatus(VmStatus.RESTARTING);
    return vm.status() == VmStatus.RESTARTING ? vm.withStatus(VmStatus.READY) : vm;
  }

  @Transactional(readOnly = true)
  public boolean negotiated(UUID id) {
    return states.findById(id).map(DesiredStateEntity::negotiated).orElse(false);
  }

  @Transactional(readOnly = true)
  public boolean stalled(Instant before) {
    return states.existsByNegotiatedTrueAndBehindSinceBefore(before);
  }

  public DesiredState synchronize(
      UUID id, DesiredState.Harness harness, DesiredState.Firewall firewall, boolean restart) {
    vms.findLockedById(id).orElseThrow(() -> new VmNotFoundException(id));
    var state = states.findLockedByVmId(id).orElse(null);
    var old = state == null ? null : state.document();
    long generation = old == null ? 0 : old.harness().restartGeneration();
    var nextHarness =
        new DesiredState.Harness(
            harness.image(), harness.environment(), generation + (restart ? 1 : 0));
    if (old != null
        && nextHarness.equals(old.harness())
        && Objects.equals(firewall, old.firewall())) return old;
    long revision = old == null ? 1 : old.revision() + 1;
    if (revision > 9007199254740991L || nextHarness.restartGeneration() > 9007199254740991L)
      throw new IllegalStateException("Desired state revision exhausted");
    var document = new DesiredState(revision, nextHarness, firewall, new DesiredState.Tasks(true));
    if (json.writeValueAsBytes(document).length > 500000)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Desired state is too large");
    if (state == null) states.save(new DesiredStateEntity(id, document));
    else state.replace(document);
    return document;
  }

  public DesiredState observe(UUID id, long revision, boolean hello, boolean changed, Instant now) {
    var state = states.findLockedByVmId(id).orElseThrow();
    if (hello) state.negotiate(true);
    state.observe(revision, now);
    if (!hello && !changed && !state.resendDue(now)) return null;
    state.pushed(now);
    return state.document();
  }

  public void unselect(UUID id) {
    states.findLockedByVmId(id).ifPresent(state -> state.negotiate(false));
  }

  public boolean pushed(UUID id, long revision, Instant now) {
    var state = states.findLockedByVmId(id).orElseThrow();
    if (!state.negotiated() || state.document().revision() != revision) return false;
    state.pushed(now);
    return true;
  }

  public Duration applied(UUID id, long revision, boolean success, Instant now) {
    var state = states.findLockedByVmId(id).orElseThrow();
    return state.negotiated() ? state.applied(revision, success, now) : null;
  }
}
