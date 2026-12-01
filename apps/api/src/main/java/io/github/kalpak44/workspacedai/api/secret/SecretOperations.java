package io.github.kalpak44.workspacedai.api.secret;

import java.time.Clock;
import java.time.Duration;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
@Transactional
class SecretOperations {
  private final SecretOperationRepository operations;
  private final Clock clock;

  SecretOperations(SecretOperationRepository operations, Clock clock) {
    this.operations = operations;
    this.clock = clock;
  }

  UUID acquire(UUID id) {
    operations.prepare(id);
    var operation =
        operations
            .findLockedById(id)
            .orElseThrow(
                () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no workspace " + id));
    if (operation.active(clock.instant()))
      throw new ResponseStatusException(
          HttpStatus.CONFLICT, "secret operation in progress; retry shortly");
    var token = UUID.randomUUID();
    operation.acquire(token, clock.instant().plus(Duration.ofMinutes(2)));
    return token;
  }

  void release(UUID id, UUID token) {
    operations.findLockedById(id).filter(o -> o.owned(token)).ifPresent(SecretOperation::release);
  }

  void requireOwned(UUID id, UUID token) {
    var operation = operations.findLockedById(id).orElseThrow();
    if (!operation.owned(token) || !operation.active(clock.instant()))
      throw new ResponseStatusException(HttpStatus.CONFLICT, "secret operation expired; retry");
  }
}
