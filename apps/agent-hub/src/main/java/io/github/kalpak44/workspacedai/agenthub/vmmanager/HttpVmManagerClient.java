package io.github.kalpak44.workspacedai.agenthub.vmmanager;

import static io.github.kalpak44.workspacedai.agenthub.util.UrlPaths.withoutTrailingSlashes;

import io.github.kalpak44.workspacedai.agenthub.AgentHubProperties;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Calls the VM manager's routes over HTTP; it is internal, so no credential is sent. */
@Component
public class HttpVmManagerClient implements VmManagerClient {

  private final AgentHubProperties properties;
  private final HttpClient http;
  private final JsonMapper json;

  public HttpVmManagerClient(AgentHubProperties properties, HttpClient http, JsonMapper json) {
    this.properties = properties;
    this.http = http;
    this.json = json;
  }

  @Override
  public void ready(UUID vmId) {
    send(vmId, "POST", "ready", null);
  }

  @Override
  public void ready(UUID vmId, Long revision) {
    if (revision == null) ready(vmId);
    else send(vmId, "POST", "ready-binding", json.writeValueAsString(Map.of("revision", revision)));
  }

  @Override
  public Heartbeat heartbeat(UUID vmId, VmMemory memory) {
    return heartbeat(vmId, memory, null);
  }

  @Override
  public Heartbeat heartbeat(UUID vmId, VmMemory memory, JsonNode supervisor) {
    return heartbeat(vmId, memory, supervisor, null);
  }

  @Override
  public Heartbeat heartbeat(
      UUID vmId, VmMemory memory, JsonNode supervisor, JsonNode firewallReport) {
    var values = new HashMap<String, Object>();
    if (firewallReport != null && firewallReport.isObject())
      values.put("firewallReport", firewallReport);
    if (memory != null) values.put("memory", memory);
    if (supervisor != null && supervisor.isObject()) values.put("supervisor", supervisor);
    var report = values.isEmpty() ? null : json.writeValueAsString(values);
    var body = send(vmId, "POST", "heartbeat", report);
    try {
      var answer = json.readTree(body);
      var status = answer.path("status");
      if (status.isString()) {
        var firewall = answer.path("firewall");
        return new Heartbeat(status.asString(), firewall.isArray() ? firewall : null);
      }
    } catch (JacksonException e) {
      throw new VmManagerException("VM manager answered a heartbeat that is not JSON", e);
    }
    throw new VmManagerException("VM manager answered a heartbeat without a status");
  }

  @Override
  public byte[] harness(UUID vmId) {
    return send(vmId, "GET", "harness", null);
  }

  @Override
  public JsonNode observeState(UUID vmId, long revision, boolean hello, boolean selected) {
    var body =
        send(
            vmId,
            "POST",
            "state/observe",
            json.writeValueAsString(
                Map.of("observedRevision", revision, "hello", hello, "selected", selected)));
    return body.length == 0 ? null : json.readTree(body);
  }

  @Override
  public void rememberSecretCapability(UUID vmId) {
    send(vmId, "POST", "secret-ownership/capability", null);
  }

  @Override
  public void stateApplied(UUID vmId, long revision, String result) {
    send(
        vmId,
        "POST",
        "state/applied",
        json.writeValueAsString(Map.of("revision", revision, "result", result)));
  }

  @Override
  public void progress(UUID vmId, String step) {
    send(vmId, "POST", "progress", json.writeValueAsString(Map.of("step", step)));
  }

  // Only the status goes into a failure: the harness body carries the VM's secret values.
  private byte[] send(UUID vmId, String method, String route, String body) {
    var base = withoutTrailingSlashes(properties.vmManagerUrl().toString());
    var request =
        HttpRequest.newBuilder(URI.create(base + "/vms/" + vmId + "/" + route))
            .timeout(properties.vmManagerTimeout())
            .header("Accept", "application/json");
    if (body == null) {
      request.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      request
          .header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(body));
    }
    HttpResponse<byte[]> response;
    try {
      response = http.send(request.build(), BodyHandlers.ofByteArray());
    } catch (IOException e) {
      throw new VmManagerException("VM manager unreachable: " + e.getMessage(), e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new VmManagerException("interrupted calling the VM manager", e);
    }
    var status = response.statusCode();
    if (status == 404) {
      throw new VmNotFoundException(vmId);
    }
    if (status == 503) {
      throw new VmManagerException.Unavailable("VM manager is unavailable for " + route);
    }
    if (status != 200) {
      throw new VmManagerException("VM manager answered " + status + " to " + route);
    }
    return response.body();
  }
}
