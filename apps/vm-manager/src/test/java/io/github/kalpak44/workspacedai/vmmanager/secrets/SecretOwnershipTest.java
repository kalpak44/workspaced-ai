package io.github.kalpak44.workspacedai.vmmanager.secrets;

import static org.assertj.core.api.Assertions.*;

import io.github.kalpak44.workspacedai.vmmanager.TestDatabase;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestDatabase.class)
class SecretOwnershipTest {
  @Autowired SecretOwnership ownership;
  @Autowired VmSecretStateRepository states;
  UUID vm;

  @BeforeEach
  void setup() {
    vm = UUID.randomUUID();
    states.saveAndFlush(new VmSecretState(vm));
  }

  @Test
  void serializesOperationsWithoutHoldingATransactionBetweenCalls() {
    var token = ownership.acquire(vm);
    assertThatThrownBy(() -> ownership.acquire(vm)).hasMessageContaining("in progress");
    ownership.remember(vm, token, "TOKEN");
    ownership.remember(vm, token, "TOKEN");
    assertThat(ownership.names(vm)).containsExactly("TOKEN");
    ownership.forget(vm, token, "TOKEN");
    assertThat(ownership.names(vm)).isEmpty();
    ownership.migrated(vm, token, Set.of("NEW"));
    ownership.release(vm, UUID.randomUUID());
    assertThatThrownBy(() -> ownership.acquire(vm)).hasMessageContaining("in progress");
    ownership.release(vm, token);
    assertThat(ownership.acquire(vm)).isNotEqualTo(token);
    assertThat(ownership.migrated(vm)).isTrue();
    assertThat(ownership.known(vm)).isTrue();
    assertThat(ownership.migrated(UUID.randomUUID())).isFalse();
  }

  @Test
  void capabilityReannouncementsPreserveMigrationNamesAndTheActiveLease() {
    var token = ownership.acquire(vm);
    ownership.migrated(vm, token, Set.of("TOKEN"));
    ownership.rememberCapability(vm);
    assertThat(ownership.status(vm))
        .isEqualTo(new SecretOwnership.Status(true, true, Set.of("TOKEN")));
    assertThatThrownBy(() -> ownership.acquire(vm)).hasMessageContaining("in progress");
    ownership.release(vm, token);
    ownership.delete(vm);
    assertThat(ownership.status(vm)).isEqualTo(new SecretOwnership.Status(false, false, Set.of()));
  }

  @Test
  void concurrentFirstAnnouncementsAreIdempotent() {
    var id = UUID.randomUUID();
    var one = CompletableFuture.runAsync(() -> ownership.rememberCapability(id));
    var two = CompletableFuture.runAsync(() -> ownership.rememberCapability(id));
    CompletableFuture.allOf(one, two).join();
    assertThat(ownership.status(id)).isEqualTo(new SecretOwnership.Status(true, false, Set.of()));
    var token = ownership.acquire(id);
    ownership.release(id, token);
  }

  @Test
  void expiredOwnerCannotCommitOrReleaseANewerLease() {
    var old = UUID.randomUUID();
    var state = states.findById(vm).orElseThrow();
    state.acquire(old, Instant.EPOCH);
    states.saveAndFlush(state);
    assertThatThrownBy(() -> ownership.remember(vm, old, "OLD")).hasMessageContaining("expired");
    var current = ownership.acquire(vm);
    assertThatThrownBy(() -> ownership.remember(vm, old, "OLD")).hasMessageContaining("expired");
    ownership.release(vm, old);
    ownership.remember(vm, current, "CURRENT");
    ownership.release(vm, current);
    assertThat(ownership.names(vm)).containsExactly("CURRENT");
  }
}
