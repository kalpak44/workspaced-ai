package io.github.kalpak44.workspacedai.agenthub.agent;

import java.util.Arrays;
import java.util.Objects;

/**
 * A request from a VM's agent as it arrived, headers unparsed so a malformed one is refused like a
 * bad signature rather than as a bad request.
 *
 * @param path the request path as sent, context path included and query string excluded
 * @param body the raw body, empty when there was none
 */
public record SignedRequest(
    String vmId, String timestamp, String signature, String method, String path, byte[] body) {
  public SignedRequest {
    body = body == null ? null : body.clone();
  }

  @Override
  public byte[] body() {
    return body == null ? null : body.clone();
  }

  @Override
  public boolean equals(Object other) {
    return other
            instanceof
            SignedRequest(
                var otherVmId,
                var otherTimestamp,
                var otherSignature,
                var otherMethod,
                var otherPath,
                var otherBody)
        && Objects.equals(vmId, otherVmId)
        && Objects.equals(timestamp, otherTimestamp)
        && Objects.equals(signature, otherSignature)
        && Objects.equals(method, otherMethod)
        && Objects.equals(path, otherPath)
        && Arrays.equals(body, otherBody);
  }

  @Override
  public int hashCode() {
    return Objects.hash(vmId, timestamp, signature, method, path, Arrays.hashCode(body));
  }

  @Override
  public String toString() {
    return "SignedRequest[vmId=" + vmId + ", body=" + (body == null ? 0 : body.length) + " bytes]";
  }
}
