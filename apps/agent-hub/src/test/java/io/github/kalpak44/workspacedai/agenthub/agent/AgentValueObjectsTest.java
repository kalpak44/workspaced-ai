package io.github.kalpak44.workspacedai.agenthub.agent;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class AgentValueObjectsTest {
  @Test
  void arraysCannotBeChangedThroughConstructorArgumentsOrAccessors() {
    var body = new byte[] {1, 2};
    var hash = new byte[] {3, 4};
    var request = new SignedRequest("vm", "time", "signature", "POST", "/ready", body);
    var token = new EnrollmentToken(UUID.randomUUID(), hash, Instant.now());
    var requestHash = request.hashCode();
    var tokenHash = token.hashCode();
    body[0] = 9;
    hash[0] = 9;
    request.body()[1] = 9;
    token.hash()[1] = 9;
    assertThat(request.body()).containsExactly(1, 2);
    assertThat(token.hash()).containsExactly(3, 4);
    assertThat(request.hashCode()).isEqualTo(requestHash);
    assertThat(token.hashCode()).isEqualTo(tokenHash);
  }

  @Test
  void enrollmentTokensCompareTheirHashBytesAndKeepThemOutOfDiagnostics() {
    var vm = UUID.randomUUID();
    var expiry = Instant.now();
    var first = new EnrollmentToken(vm, new byte[] {1, 2}, expiry);
    var same = new EnrollmentToken(vm, new byte[] {1, 2}, expiry);
    assertThat(first).isEqualTo(same).hasSameHashCodeAs(same);
    for (var different :
        List.of(
            new EnrollmentToken(UUID.randomUUID(), new byte[] {1, 2}, expiry),
            new EnrollmentToken(vm, new byte[] {1, 3}, expiry),
            new EnrollmentToken(vm, new byte[] {1, 2}, expiry.plusSeconds(1)))) {
      assertThat(first).isNotEqualTo(different);
    }
    Object unrelated = new Object();
    assertThat(first)
        .isNotEqualTo(unrelated)
        .hasToString("EnrollmentToken[vmId=" + vm + ", hash=2 bytes]");
    var withoutHash = new EnrollmentToken(vm, null, expiry);
    assertThat(withoutHash)
        .isEqualTo(new EnrollmentToken(vm, null, expiry))
        .hasSameHashCodeAs(new EnrollmentToken(vm, null, expiry))
        .hasToString("EnrollmentToken[vmId=" + vm + ", hash=0 bytes]");
  }

  @Test
  void signedRequestsCompareEveryHeaderAndBodyWithoutPrintingCredentialsOrContent() {
    var body = "private body".getBytes(StandardCharsets.UTF_8);
    var first = new SignedRequest("vm", "time", "signature", "POST", "/ready", body);
    var same = new SignedRequest("vm", "time", "signature", "POST", "/ready", body.clone());
    assertThat(first).isEqualTo(same).hasSameHashCodeAs(same);
    for (var different :
        List.of(
            new SignedRequest("other", "time", "signature", "POST", "/ready", body),
            new SignedRequest("vm", "other", "signature", "POST", "/ready", body),
            new SignedRequest("vm", "time", "other", "POST", "/ready", body),
            new SignedRequest("vm", "time", "signature", "GET", "/ready", body),
            new SignedRequest("vm", "time", "signature", "POST", "/other", body),
            new SignedRequest("vm", "time", "signature", "POST", "/ready", new byte[] {1}))) {
      assertThat(first).isNotEqualTo(different);
    }
    Object unrelated = new Object();
    assertThat(first).isNotEqualTo(unrelated).hasToString("SignedRequest[vmId=vm, body=12 bytes]");
    var withoutBody = new SignedRequest("vm", "time", "signature", "POST", "/ready", null);
    assertThat(withoutBody)
        .isEqualTo(new SignedRequest("vm", "time", "signature", "POST", "/ready", null))
        .hasSameHashCodeAs(new SignedRequest("vm", "time", "signature", "POST", "/ready", null))
        .hasToString("SignedRequest[vmId=vm, body=0 bytes]");
  }
}
