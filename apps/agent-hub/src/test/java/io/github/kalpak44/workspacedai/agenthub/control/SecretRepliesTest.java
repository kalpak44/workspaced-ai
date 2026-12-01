package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class SecretRepliesTest {
  final JsonMapper json = JsonMapper.builder().build();

  @Test
  void onlyTheExpectedCorrelatedReplyCompletesTheRequest() {
    var replies = new SecretReplies();
    var result = replies.register("request", "secrets.list");
    replies.accept(new EnvelopeCodec.Envelope("reply", "ack", "request", json.createObjectNode()));
    assertThat(result).isNotDone();
    replies.accept(
        new EnvelopeCodec.Envelope(
            "reply", "secrets.list.result", "another", json.createObjectNode()));
    assertThat(result).isNotDone();
    var payload = json.valueToTree(Map.of("names", new String[0]));
    replies.accept(new EnvelopeCodec.Envelope("reply", "secrets.list.result", "request", payload));
    assertThat(SecretReplies.await(result)).isEqualTo(payload);
    replies.remove("request");
  }

  @Test
  void remoteErrorsAndDisconnectsFailWaitingRequests() {
    var replies = new SecretReplies();
    var refused = replies.register("one", "secrets.put");
    replies.accept(new EnvelopeCodec.Envelope("reply", "error", "one", json.createObjectNode()));
    assertThatThrownBy(() -> SecretReplies.await(refused)).hasMessageContaining("retry");
    var disconnected = replies.register("two", "secrets.delete");
    replies.close();
    assertThatThrownBy(() -> SecretReplies.await(disconnected)).hasMessageContaining("retry");
  }

  @Test
  void pendingRequestsAreBoundedAndFreed() {
    var replies = new SecretReplies();
    for (int i = 0; i < 16; i++) replies.register("request" + i, "secrets.put");
    assertThatThrownBy(() -> replies.register("excess", "secrets.put"))
        .hasMessageContaining("too many");
    replies.remove("request0");
    assertThat(replies.register("replacement", "secrets.put")).isNotDone();
    replies.close();
  }
}
