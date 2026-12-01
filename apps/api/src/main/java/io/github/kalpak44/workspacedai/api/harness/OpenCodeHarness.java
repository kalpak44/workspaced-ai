package io.github.kalpak44.workspacedai.api.harness;

import static io.github.kalpak44.workspacedai.api.util.UrlPaths.withoutTrailingSlashes;

import io.github.kalpak44.workspacedai.api.runtime.AgentHubClient;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceTerminal;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Talks to OpenCode V2 through the hub, and sends internal hub control messages. */
@Component
public class OpenCodeHarness implements Harness {
  static final String DELETE_VALUE = "DELETE";
  static final String CURSOR_QUERY = "&cursor=";
  static final String ASCENDING_ORDER_QUERY = "&order=asc";
  static final String CURSOR = "cursor";
  static final String INPUT = "input";
  static final String REASONING = "reasoning";
  static final String COMPLETED = "completed";
  static final String MODEL = "model";
  static final String PROVIDER_ID = "providerID";
  static final String MODEL_VALUE = "/model";
  static final String RM_F = "rm -f -- ";
  static final String FS_READ_PATH = String.join("/", "", "api", "fs", "read", "");
  static final String MKDIR_COMMAND = "mkdir -p -- ";
  static final String RUNNING = "running";
  static final String ERROR_FIELD = "error";
  static final String CONTENT = "content";
  static final String MESSAGE_FIELD = "message";
  static final String SESSION_PATH = String.join("/", "", "api", "session", "");
  static final String API_PTY = "/api/pty/";
  static final String CONTENT_TYPE = "Content-Type";
  static final String COMMAND = "command";
  static final String STATUS = "status";
  static final String FORM_CREATED = "form.created";
  static final String TITLE = "title";
  static final String ASSISTANT_MESSAGE_ID = "assistantMessageID";
  static final String ASSISTANT = "assistant";

  static final Logger LOG = LoggerFactory.getLogger(OpenCodeHarness.class);
  static final String USER = "opencode";
  // What the agent hub knows this API by; it never reaches the VM.
  static final String CALLER_TOKEN = "X-Agent-Hub-Token";
  static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
  static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
  static final Duration SHELL_TIMEOUT = Duration.ofSeconds(30);
  static final Duration SHELL_POLL = Duration.ofMillis(200);
  // A file moves at the speed of the user's connection, not the harness's.
  static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(10);
  static final String CONFIG_DIRECTORY = HOME + "/.config/opencode";
  static final String MCP_CONFIG = "opencode.jsonc";
  static final String MARKDOWN = ".md";
  static final Pattern INSTRUCTION_NAME = Pattern.compile(INSTRUCTION_NAME_PATTERN);
  static final String EVENT_TYPES =
      String.join(
          ",",
          "session.renamed",
          "session.inbox.delivered",
          "session.revert.committed",
          "session.execution.started",
          "session.execution.succeeded",
          "session.execution.failed",
          "session.execution.interrupted",
          "session.text.started",
          "session.text.delta",
          "session.text.ended",
          "session.reasoning.started",
          "session.reasoning.delta",
          "session.reasoning.ended",
          "session.tool.input.started",
          "session.tool.called",
          "session.tool.progress",
          "session.tool.success",
          "session.tool.failed",
          FORM_CREATED,
          "form.replied",
          "form.cancelled");

  private final HttpClient http =
      HttpClient.newBuilder()
          .version(HttpClient.Version.HTTP_1_1)
          .connectTimeout(CONNECT_TIMEOUT)
          .build();
  private final JsonMapper json;

  public OpenCodeHarness(JsonMapper json) {
    this.json = json;
  }

  @Override
  public void activateOpenAiConnection(
      HarnessEndpoint endpoint, String id, String label, String value, boolean oauth) {
    var connections =
        call(endpoint, "GET", withLocation("/api/integration/openai", PROJECT_ROOT), null)
            .path("data")
            .path("connections");
    boolean exists = false;
    for (var connection : connections)
      if (id.equals(connection.path("id").asString(""))) exists = true;
    if (!exists) {
      // OAuth values may have rotated in OpenCode. Only seed a missing credential, never overwrite
      // it.
      Object credential = oauth ? json.readTree(value) : Map.of("type", "key", "key", value);
      call(
          endpoint,
          "POST",
          "/api/credential",
          Map.of(
              "id",
              id,
              "integrationID",
              "openai",
              "label",
              label,
              "value",
              credential,
              "activate",
              true));
    }
    call(endpoint, "POST", "/api/credential/" + encode(id) + "/activate", null);
  }

  @Override
  public void removeOpenAiConnection(HarnessEndpoint endpoint, String id) {
    call(endpoint, DELETE_VALUE, "/api/credential/" + encode(id), null);
  }

  @Override
  public void validate(HarnessEndpoint endpoint, String directory) {
    var info = call(endpoint, "GET", "/api/info", null);
    var version = text(info, "version");
    if (version == null || !version.startsWith("2.")) {
      throw new HarnessUnavailableException("the workspace is not running OpenCode V2");
    }
    call(endpoint, "GET", withLocation("/api/location", directory), null);
  }

  /**
   * The cursor anchors on each session's last update, so a session that changes while the pages are
   * read comes back on a later page. The later copy wins, and a page with nothing new ends it.
   */
  @Override
  public List<HarnessSession> sessions(HarnessEndpoint endpoint) {
    var result = new LinkedHashMap<String, HarnessSession>();
    String cursor = null;
    do {
      var path = String.join("/", "", "api", "session") + "?limit=100&parentID=null";
      if (cursor != null) {
        path += CURSOR_QUERY + encode(cursor);
      } else {
        path += ASCENDING_ORDER_QUERY;
      }
      var page = call(endpoint, "GET", path, null);
      var fresh = false;
      for (var session : page.path("data")) {
        var created = number(session.path("time"), "created");
        var updated = number(session.path("time"), "updated");
        var id = text(session, "id");
        fresh |=
            result.put(
                    id,
                    new HarnessSession(
                        id,
                        text(session, TITLE),
                        text(session.path("location"), "directory"),
                        created == null ? Instant.now() : instant(created),
                        updated == null ? null : instant(updated)))
                == null;
      }
      cursor = fresh ? nullableText(page.path(CURSOR), "next") : null;
    } while (cursor != null);
    return List.copyOf(result.values());
  }

  @Override
  public String createSession(HarnessEndpoint endpoint, String directory, String title) {
    var body = new LinkedHashMap<String, Object>();
    body.put("location", Map.of("directory", directory));
    if (title != null) {
      body.put(TITLE, title);
    }
    return text(call(endpoint, "POST", "/api/session", body).path("data"), "id");
  }

  @Override
  public List<HarnessAgent> agents(HarnessEndpoint endpoint, String directory) {
    var result = new ArrayList<HarnessAgent>();
    for (var agent :
        call(endpoint, "GET", withLocation("/api/agent", directory), null).path("data")) {
      result.add(
          new HarnessAgent(
              text(agent, "id"),
              text(agent, "name"),
              text(agent, "description"),
              text(agent, "mode"),
              agent.path("hidden").asBoolean()));
    }
    return List.copyOf(result);
  }

  @Override
  public String sessionAgent(HarnessEndpoint endpoint, String sessionId) {
    return text(
        call(endpoint, "GET", SESSION_PATH + encode(sessionId), null).path("data"), "agent");
  }

  @Override
  public void switchAgent(HarnessEndpoint endpoint, String sessionId, String agentId) {
    call(endpoint, "POST", SESSION_PATH + encode(sessionId) + "/agent", Map.of("agent", agentId));
  }

  @Override
  public void deleteSession(HarnessEndpoint endpoint, String directory, String sessionId) {
    var response = send(request(endpoint, SESSION_PATH + encode(sessionId)).DELETE());
    if (response.statusCode() != 404) {
      check(response);
    }
  }

  @Override
  public void createDirectory(HarnessEndpoint endpoint, String directory) {
    shell(endpoint, MKDIR_COMMAND + quote(directory));
  }

  @Override
  public void removeDirectory(HarnessEndpoint endpoint, String directory) {
    var path = Path.of(directory).normalize();
    if (!path.isAbsolute() || !Path.of(SESSIONS_ROOT).equals(path.getParent())) {
      throw new IllegalArgumentException("not a session directory: " + directory);
    }
    // Its MCP servers and other services keep running until the project is let go.
    send(request(endpoint, withLocation("/api/debug/location", path.toString())).DELETE());
    shell(endpoint, "rm -rf -- " + quote(path.toString()));
  }

  @Override
  public void uploadFile(HarnessEndpoint endpoint, String path, InputStream content, long length) {
    shell(endpoint, MKDIR_COMMAND + quote(Path.of(path).getParent().toString()));
    var request =
        request(endpoint, "/api/experimental/fs/write?path=" + encode(path))
            .timeout(TRANSFER_TIMEOUT)
            .header(CONTENT_TYPE, "application/octet-stream")
            .POST(
                BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(() -> content), length));
    check(send(request));
  }

  @Override
  public Optional<HarnessFile> downloadFile(
      HarnessEndpoint endpoint, String directory, String relativePath) {
    var segments =
        Arrays.stream(relativePath.split("/"))
            .map(segment -> encode(segment).replace("+", "%20"))
            .collect(Collectors.joining("/"));
    var request =
        request(endpoint, withLocation(FS_READ_PATH + segments, directory))
            .timeout(TRANSFER_TIMEOUT)
            .GET()
            .build();
    HttpResponse<InputStream> response;
    try {
      response = http.send(request, BodyHandlers.ofInputStream());
    } catch (IOException e) {
      throw new HarnessUnavailableException("the workspace's OpenCode service is not answering", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new HarnessUnavailableException("interrupted calling OpenCode", e);
    }
    if (response.statusCode() == 404) {
      close(response.body());
      return Optional.empty();
    }
    if (response.statusCode() / 100 != 2) {
      close(response.body());
      throw new HarnessUnavailableException("OpenCode V2 answered " + response.statusCode());
    }
    var length = response.headers().firstValueAsLong("Content-Length").orElse(-1);
    return Optional.of(new HarnessFile(response.body(), length));
  }

  static void close(InputStream stream) {
    try {
      stream.close();
    } catch (IOException e) {
      LOG.debug("could not close a response from OpenCode", e);
    }
  }

  /** Runs one command to completion, failing unless it exits with 0. */
  private void shell(HarnessEndpoint endpoint, String command) {
    if (shellExit(endpoint, command) != 0) {
      throw new HarnessUnavailableException("the workspace could not run: " + command);
    }
  }

  /** Runs one command to completion and answers its exit code. */
  private int shellExit(HarnessEndpoint endpoint, String command) {
    var info =
        call(
                endpoint,
                "POST",
                withLocation("/api/shell", PROJECT_ROOT),
                Map.of(COMMAND, command, "timeout", SHELL_TIMEOUT.toMillis()))
            .path("data");
    var id = text(info, "id");
    var deadline = Instant.now().plus(SHELL_TIMEOUT).plus(CONNECT_TIMEOUT);
    while (RUNNING.equals(text(info, STATUS))) {
      if (Instant.now().isAfter(deadline)) {
        throw new HarnessUnavailableException("the workspace did not finish: " + command);
      }
      try {
        Thread.sleep(SHELL_POLL);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new HarnessUnavailableException("interrupted waiting for: " + command, e);
      }
      info =
          call(endpoint, "GET", withLocation("/api/shell/" + encode(id), PROJECT_ROOT), null)
              .path("data");
    }
    var exit = number(info, "exit");
    if (!"exited".equals(text(info, STATUS)) || exit == null) {
      throw new HarnessUnavailableException("the workspace could not run: " + command);
    }
    return exit.intValue();
  }

  static String quote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  @Override
  public List<ChatMessage> messages(HarnessEndpoint endpoint, String directory, String sessionId) {
    var result = new ArrayList<ChatMessage>();
    String cursor = null;
    do {
      var path = SESSION_PATH + encode(sessionId) + "/message?limit=100";
      if (cursor != null) {
        path += CURSOR_QUERY + encode(cursor);
      } else {
        path += ASCENDING_ORDER_QUERY;
      }
      var page = call(endpoint, "GET", path, null);
      for (var message : page.path("data")) {
        var mapped = message(message);
        if (mapped != null) result.add(mapped);
      }
      cursor = nullableText(page.path(CURSOR), "next");
    } while (cursor != null);
    return result;
  }

  @Override
  public List<UsageMessage> usageHistory(HarnessEndpoint endpoint, String sessionId) {
    var result = new ArrayList<UsageMessage>();
    String cursor = null;
    var cursors = new HashSet<String>();
    var deadline = Instant.now().plusSeconds(30);
    do {
      var path =
          SESSION_PATH
              + encode(sessionId)
              + "/message?limit=100"
              + (cursor == null ? ASCENDING_ORDER_QUERY : CURSOR_QUERY + encode(cursor));
      var page = call(endpoint, "GET", path, null);
      for (var message : page.path("data")) result.add(usageMessage(message));
      cursor = nullableText(page.path(CURSOR), "next");
      if (cursor != null && (!cursors.add(cursor) || Instant.now().isAfter(deadline)))
        throw new HarnessUnavailableException(
            "Usage history pagination did not converge; collection deferred");
    } while (cursor != null);
    return result;
  }

  @Override
  public boolean busy(HarnessEndpoint endpoint, String sessionId) {
    var time =
        call(endpoint, "GET", SESSION_PATH + encode(sessionId), null).path("data").path("time");
    return time.hasNonNull("busy")
        && (!time.hasNonNull("idle") || time.path("busy").asLong() > time.path("idle").asLong());
  }

  @Override
  public Optional<String> title(HarnessEndpoint endpoint, String directory, String sessionId) {
    var response = call(endpoint, "GET", SESSION_PATH + encode(sessionId), null);
    return Optional.ofNullable(text(response.path("data"), TITLE));
  }

  @Override
  public List<AgentForm> forms(HarnessEndpoint endpoint, String sessionId) {
    var result = new ArrayList<AgentForm>();
    for (var form :
        call(endpoint, "GET", SESSION_PATH + encode(sessionId) + "/form", null).path("data")) {
      result.add(new AgentForm(text(form, "id"), text(form, TITLE), form.path("fields")));
    }
    return result;
  }

  @Override
  public void replyForm(
      HarnessEndpoint endpoint, String sessionId, String formId, Map<String, Object> answer) {
    call(
        endpoint,
        "POST",
        SESSION_PATH + encode(sessionId) + "/form/" + encode(formId) + "/reply",
        Map.of("answer", answer));
  }

  @Override
  public void replyForm(
      HarnessEndpoint endpoint,
      String sessionId,
      String formId,
      Map<String, Object> answer,
      ModelRef model) {
    call(
        endpoint,
        "POST",
        SESSION_PATH + encode(sessionId) + MODEL_VALUE,
        Map.of(MODEL, Map.of(PROVIDER_ID, model.providerId(), "id", model.modelId())));
    replyForm(endpoint, sessionId, formId, answer);
  }

  @Override
  public void cancelForm(HarnessEndpoint endpoint, String sessionId, String formId) {
    call(
        endpoint, DELETE_VALUE, SESSION_PATH + encode(sessionId) + "/form/" + encode(formId), null);
  }

  @Override
  public void prompt(
      HarnessEndpoint endpoint, String directory, String sessionId, String text, ModelRef model) {
    prompt(endpoint, directory, sessionId, text, model, null);
  }

  @Override
  public void prompt(
      HarnessEndpoint endpoint,
      String directory,
      String sessionId,
      String text,
      ModelRef model,
      String inputId) {
    if (model != null) {
      call(
          endpoint,
          "POST",
          SESSION_PATH + encode(sessionId) + MODEL_VALUE,
          Map.of(MODEL, Map.of(PROVIDER_ID, model.providerId(), "id", model.modelId())));
    }
    call(
        endpoint,
        "POST",
        SESSION_PATH + encode(sessionId) + "/prompt",
        inputId == null ? Map.of("text", text) : Map.of("text", text, "id", inputId));
  }

  @Override
  public void editMessage(
      HarnessEndpoint endpoint,
      String directory,
      String sessionId,
      String messageId,
      String text,
      ModelRef model) {
    editMessage(endpoint, directory, sessionId, messageId, text, model, null);
  }

  @Override
  public void editMessage(
      HarnessEndpoint endpoint,
      String directory,
      String sessionId,
      String messageId,
      String text,
      ModelRef model,
      String inputId) {
    var path = SESSION_PATH + encode(sessionId);
    if (model != null) {
      call(
          endpoint,
          "POST",
          path + MODEL_VALUE,
          Map.of(MODEL, Map.of(PROVIDER_ID, model.providerId(), "id", model.modelId())));
    }
    call(endpoint, "POST", path + "/revert/stage", Map.of("messageID", messageId, "files", false));
    call(endpoint, "POST", path + "/revert/commit", Map.of());
    prompt(endpoint, directory, sessionId, text, null, inputId);
  }

  @Override
  public ModelCatalogue models(HarnessEndpoint endpoint, String providerId) {
    var response = call(endpoint, "GET", withLocation("/api/model", PROJECT_ROOT), null);
    var models = new ArrayList<ModelOption>();
    for (var model : response.path("data")) {
      if (!providerId.equals(text(model, PROVIDER_ID))
          || !model.path("enabled").asBoolean(true)
          || !model.path("capabilities").path("tools").asBoolean(false)) {
        continue;
      }
      var costs = model.path("cost");
      var cost = costs.isArray() && !costs.isEmpty() ? costs.get(0) : json.missingNode();
      models.add(
          new ModelOption(
              text(model, "id"),
              text(model, "name"),
              longNumber(model.path("limit"), "context"),
              number(cost, INPUT),
              number(cost, "output")));
    }
    models.sort(Comparator.comparing(ModelOption::name, String.CASE_INSENSITIVE_ORDER));
    var defaultModel =
        call(endpoint, "GET", withLocation("/api/model/default", PROJECT_ROOT), null);
    return new ModelCatalogue(text(defaultModel.path("data"), "id"), models);
  }

  @Override
  public Map<String, String> mcpStatus(HarnessEndpoint endpoint) {
    var statuses = new TreeMap<String, String>();
    for (var server :
        call(endpoint, "GET", withLocation("/api/mcp", PROJECT_ROOT), null).path("data")) {
      statuses.put(text(server, "name"), text(server.path(STATUS), STATUS));
    }
    return statuses;
  }

  /**
   * The servers go into a global configuration file of their own: {@code start.sh} replaces the
   * image's {@code opencode.json} on every start but leaves this one, which OpenCode reads on top
   * of it. Reloading applies it to every loaded project; it also cancels pending permission and
   * form requests, which sessions see as cancelled.
   */
  @Override
  public boolean configureMcp(HarnessEndpoint endpoint, Map<String, McpServerConfig> servers) {
    if (servers.isEmpty()) {
      return false;
    }
    var config = readConfig(endpoint);
    var configured = config.withObjectProperty("mcp").withObjectProperty("servers");
    servers.forEach((name, server) -> configured.set(name, json.valueToTree(mcpConfig(server))));
    writeConfig(endpoint, config);
    reload(endpoint);
    return true;
  }

  static Map<String, Object> mcpConfig(McpServerConfig server) {
    return switch (server) {
      case McpServerConfig.Remote(var url, var headers) ->
          Map.of("type", "remote", "url", url, "headers", headers);
      case McpServerConfig.Local(var command, var environment) ->
          Map.of("type", "local", COMMAND, command, "environment", environment);
    };
  }

  @Override
  public void removeMcp(HarnessEndpoint endpoint, String name) {
    var config = readConfig(endpoint);
    if (config.path("mcp").path("servers") instanceof ObjectNode configured
        && configured.has(name)) {
      configured.remove(name);
      writeConfig(endpoint, config);
      reload(endpoint);
      return;
    }
    call(
        endpoint,
        DELETE_VALUE,
        withLocation("/api/experimental/mcp/" + encode(name), PROJECT_ROOT),
        null);
  }

  @Override
  public List<String> instructionFiles(HarnessEndpoint endpoint) {
    return markdownFiles(endpoint, INSTRUCTIONS_DIRECTORY);
  }

  /** The names, without ".md", of the plainly named Markdown files in the directory. */
  private List<String> markdownFiles(HarnessEndpoint endpoint, String directory) {
    var response = send(request(endpoint, withLocation("/api/fs/list", directory)).GET());
    if (response.statusCode() == 404) {
      return List.of();
    }
    var names = new ArrayList<String>();
    for (var entry : json.readTree(check(response).body()).path("data")) {
      var path = entry.path("path").asString("");
      if ("file".equals(entry.path("type").asString(""))
          && path.endsWith(MARKDOWN)
          && INSTRUCTION_NAME
              .matcher(path.substring(0, path.length() - MARKDOWN.length()))
              .matches()) {
        names.add(path.substring(0, path.length() - MARKDOWN.length()));
      }
    }
    names.sort(null);
    return names;
  }

  @Override
  public Optional<String> readInstructions(HarnessEndpoint endpoint, String name) {
    return readFile(endpoint, INSTRUCTIONS_DIRECTORY, instructionFile(name));
  }

  /**
   * OpenCode reads the instruction files, their contents included, when it loads a project, so a
   * save or a deleted reaches no session already open, and none in a shared folder such as the
   * project root, until the projects reload. The reload cancels questions the agent is waiting on,
   * the price of instructions that take effect on the next message.
   */
  @Override
  public void writeInstructions(HarnessEndpoint endpoint, String name, String content) {
    writeMarkdown(endpoint, INSTRUCTIONS_DIRECTORY, name, content);
    reload(endpoint);
  }

  @Override
  public void deleteInstructions(HarnessEndpoint endpoint, String name) {
    shell(endpoint, RM_F + quote(INSTRUCTIONS_DIRECTORY + "/" + instructionFile(name)));
    reload(endpoint);
  }

  /**
   * The reload answers before the projects are rebuilt; reading the project root waits for that, so
   * a message sent right after it already runs with the new configuration.
   */
  private void reload(HarnessEndpoint endpoint) {
    call(endpoint, "POST", "/api/location/reload", null);
    call(endpoint, "GET", withLocation("/api/location", PROJECT_ROOT), null);
  }

  @Override
  public Optional<String> readVariables(HarnessEndpoint endpoint) {
    var file = Path.of(VARIABLES_FILE);
    return readFile(endpoint, file.getParent().toString(), file.getFileName().toString());
  }

  @Override
  public void writeVariables(HarnessEndpoint endpoint, String content) {
    shell(endpoint, MKDIR_COMMAND + quote(Path.of(VARIABLES_FILE).getParent().toString()));
    writeFile(endpoint, VARIABLES_FILE, content);
  }

  @Override
  public List<String> taskFiles(HarnessEndpoint endpoint) {
    return markdownFiles(endpoint, TASKS_DIRECTORY);
  }

  @Override
  public Optional<String> readTask(HarnessEndpoint endpoint, String name) {
    return readFile(endpoint, TASKS_DIRECTORY, instructionFile(name));
  }

  @Override
  public void writeTask(HarnessEndpoint endpoint, String name, String content) {
    writeMarkdown(endpoint, TASKS_DIRECTORY, name, content);
  }

  @Override
  public void deleteTask(HarnessEndpoint endpoint, String name) {
    shell(endpoint, RM_F + quote(TASKS_DIRECTORY + "/" + instructionFile(name)));
  }

  @Override
  public List<String> recipeDrafts(HarnessEndpoint endpoint) {
    return markdownFiles(endpoint, RECIPES_DIRECTORY);
  }

  @Override
  public Optional<String> readRecipeDraft(HarnessEndpoint endpoint, String name) {
    return readFile(endpoint, RECIPES_DIRECTORY, instructionFile(name));
  }

  @Override
  public void writeRecipeDraft(HarnessEndpoint endpoint, String name, String content) {
    writeMarkdown(endpoint, RECIPES_DIRECTORY, name, content);
  }

  @Override
  public void deleteRecipeDraft(HarnessEndpoint endpoint, String name) {
    shell(endpoint, RM_F + quote(RECIPES_DIRECTORY + "/" + instructionFile(name)));
  }

  private void writeMarkdown(
      HarnessEndpoint endpoint, String directory, String name, String content) {
    var file = instructionFile(name);
    // A workspace from before the folder existed has none yet.
    if (!markdownFiles(endpoint, directory).contains(name)) {
      shell(endpoint, MKDIR_COMMAND + quote(directory));
    }
    writeFile(endpoint, directory + "/" + file, content);
  }

  /** Refuses any name that is not a plain file name, so no other path can be reached. */
  static String instructionFile(String name) {
    if (name == null || !INSTRUCTION_NAME.matcher(name).matches()) {
      throw new IllegalArgumentException("not an instruction or task file name: " + name);
    }
    return name + MARKDOWN;
  }

  @Override
  public Optional<String> firewallRequest(HarnessEndpoint endpoint) {
    return readFile(endpoint, FIREWALL_DIRECTORY, "request");
  }

  @Override
  public void answerFirewallRequest(HarnessEndpoint endpoint, String result) {
    writeFile(endpoint, FIREWALL_DIRECTORY + "/result", result + "\n");
    shell(endpoint, RM_F + quote(FIREWALL_DIRECTORY + "/request"));
  }

  @Override
  public void writeDomains(HarnessEndpoint endpoint, String content) {
    writeFile(endpoint, DOMAINS_FILE, content);
  }

  /** The file's text, or empty when it does not exist. */
  private Optional<String> readFile(HarnessEndpoint endpoint, String directory, String name) {
    var response = send(request(endpoint, withLocation(FS_READ_PATH + name, directory)).GET());
    return response.statusCode() == 404 ? Optional.empty() : Optional.of(check(response).body());
  }

  private void writeFile(HarnessEndpoint endpoint, String path, String content) {
    check(
        send(
            request(endpoint, "/api/experimental/fs/write?path=" + encode(path))
                .header(CONTENT_TYPE, "application/octet-stream")
                .POST(BodyPublishers.ofString(content))));
  }

  /** An object, empty while the file does not exist yet. */
  private ObjectNode readConfig(HarnessEndpoint endpoint) {
    var response =
        send(request(endpoint, withLocation(FS_READ_PATH + MCP_CONFIG, CONFIG_DIRECTORY)).GET());
    if (response.statusCode() == 404) {
      return json.createObjectNode();
    }
    if (check(response).body().isBlank()) {
      return json.createObjectNode();
    }
    if (json.readTree(response.body()) instanceof ObjectNode config) {
      return config;
    }
    throw new HarnessUnavailableException(
        CONFIG_DIRECTORY + "/" + MCP_CONFIG + " is not an object");
  }

  private void writeConfig(HarnessEndpoint endpoint, ObjectNode config) {
    writeFile(
        endpoint,
        CONFIG_DIRECTORY + "/" + MCP_CONFIG,
        json.writerWithDefaultPrettyPrinter().writeValueAsString(config));
  }

  @Override
  public void abort(HarnessEndpoint endpoint, String directory, String sessionId) {
    call(endpoint, "POST", SESSION_PATH + encode(sessionId) + "/interrupt", Map.of());
  }

  @Override
  public WorkspaceTerminal terminal(
      HarnessEndpoint endpoint, String directory, OutputStream output, Runnable onExit) {
    var created = createTerminal(endpoint, directory, "Workspace terminal");
    WorkspaceTerminal connection;
    try {
      connection = connectTerminal(endpoint, directory, created.id(), output, onExit);
    } catch (RuntimeException error) {
      deleteTerminal(endpoint, directory, created.id());
      throw error;
    }
    return new WorkspaceTerminal() {
      public void input(byte[] bytes) throws IOException {
        connection.input(bytes);
      }

      public void resize(int columns, int rows) {
        connection.resize(columns, rows);
      }

      public void close() {
        try {
          connection.close();
        } finally {
          deleteTerminal(endpoint, directory, created.id());
        }
      }
    };
  }

  @Override
  public List<TerminalSession> terminals(HarnessEndpoint endpoint, String directory) {
    var result = new ArrayList<TerminalSession>();
    for (var item : call(endpoint, "GET", withLocation("/api/pty", directory), null).path("data")) {
      result.add(terminalSession(item));
    }
    return List.copyOf(result);
  }

  @Override
  public Optional<TerminalSession> terminalInfo(
      HarnessEndpoint endpoint, String directory, String id) {
    var response = send(request(endpoint, withLocation(API_PTY + encode(id), directory)).GET());
    if (response.statusCode() == 404) {
      return Optional.empty();
    }
    return Optional.of(terminalSession(json.readTree(check(response).body()).path("data")));
  }

  @Override
  public void deleteTerminal(HarnessEndpoint endpoint, String directory, String id) {
    var response = send(request(endpoint, withLocation(API_PTY + encode(id), directory)).DELETE());
    if (response.statusCode() != 404) {
      check(response);
    }
  }

  static TerminalSession terminalSession(JsonNode node) {
    return new TerminalSession(
        text(node, "id"),
        text(node, TITLE),
        text(node, COMMAND),
        text(node, "cwd"),
        text(node, STATUS),
        node.path("pid").asLong(),
        node.path("exitCode").isNumber() ? node.path("exitCode").asInt() : null);
  }

  @Override
  public TerminalSession createTerminal(HarnessEndpoint endpoint, String directory, String title) {
    validate(endpoint, directory);
    var created =
        call(
                endpoint,
                "POST",
                withLocation("/api/pty", directory),
                Map.of(COMMAND, "/bin/bash", "args", List.of("-l"), "cwd", directory, TITLE, title))
            .path("data");
    return terminalSession(created);
  }

  @Override
  public WorkspaceTerminal connectTerminal(
      HarnessEndpoint endpoint,
      String directory,
      String ptyId,
      OutputStream output,
      Runnable onExit) {
    var tokenResponse =
        check(
            send(
                request(
                        endpoint,
                        withLocation(API_PTY + encode(ptyId) + "/connect-token", directory))
                    .header("x-opencode-ticket", "1")
                    .header(CONTENT_TYPE, "application/json")
                    .POST(BodyPublishers.ofString("{}"))));
    var ticket = text(json.readTree(tokenResponse.body()).path("data"), "ticket");
    var socketUri =
        websocket(
            endpoint.baseUrl(),
            withLocation(API_PTY + encode(ptyId) + "/connect", directory)
                + "&ticket="
                + encode(ticket));
    var closed = new AtomicBoolean();
    WebSocket socket;
    try {
      var builder = http.newWebSocketBuilder().connectTimeout(CONNECT_TIMEOUT);
      callerToken(endpoint).ifPresent(token -> builder.header(CALLER_TOKEN, token));
      socket =
          builder
              .buildAsync(socketUri, new OpenCodeHarnessTerminalListener(output, closed, onExit))
              .join();
    } catch (RuntimeException error) {
      throw new HarnessUnavailableException("could not connect to the terminal", error);
    }
    return new WorkspaceTerminal() {
      @Override
      public void input(byte[] bytes) {
        socket.sendBinary(ByteBuffer.wrap(bytes), true).join();
      }

      @Override
      public void resize(int columns, int rows) {
        call(
            endpoint,
            "PUT",
            withLocation(API_PTY + encode(ptyId), directory),
            Map.of("size", Map.of("cols", columns, "rows", rows)));
      }

      @Override
      public void close() {
        if (closed.compareAndSet(false, true)) {
          socket.sendClose(WebSocket.NORMAL_CLOSURE, "closed");
        }
      }
    };
  }

  @Override
  public AutoCloseable stream(
      HarnessEndpoint endpoint, Consumer<HarnessEventEnvelope> onEvent, Runnable onEnd) {
    var closed = new AtomicBoolean();
    var body = new AtomicReference<InputStream>();
    var request =
        request(endpoint, "/api/event?types=" + EVENT_TYPES.replace(",", "&types="))
            .timeout(Duration.ofDays(1))
            .header("Accept", "text/event-stream")
            .GET()
            .build();
    var reader =
        Thread.ofVirtual()
            .name("opencode-v2-events")
            .start(() -> readEvents(request, body, onEvent, closed, onEnd));
    return () -> {
      if (closed.compareAndSet(false, true)) {
        var stream = body.get();
        if (stream != null) {
          stream.close();
        }
        reader.interrupt();
      }
    };
  }

  private void read(InputStream body, Consumer<HarnessEventEnvelope> onEvent, AtomicBoolean closed)
      throws IOException {
    var tools = new TreeMap<String, ChatPart>();
    try (var lines = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
      String line;
      while (!closed.get() && (line = lines.readLine()) != null) {
        if (line.startsWith(":")) {
          onEvent.accept(new HarnessEventEnvelope(null, new HarnessEvent.Heartbeat()));
        } else if (line.startsWith("data:")) {
          events(json.readTree(line.substring(5)), tools).forEach(onEvent);
        }
      }
    }
  }

  /**
   * @param tools the tool parts of this stream still running, by id: a part replaces the whole
   *     state the browser holds, so later events carry forward what earlier ones said
   */
  static List<HarnessEventEnvelope> events(JsonNode event, Map<String, ChatPart> tools) {
    var type = text(event, "type");
    var data = event.path("data");
    var sessionId = text(FORM_CREATED.equals(type) ? data.path("form") : data, "sessionID");
    if (type == null || sessionId == null) {
      return List.of();
    }
    var result = new ArrayList<HarnessEvent>();
    switch (type) {
      case FORM_CREATED, "form.replied", "form.cancelled" -> result.add(new HarnessEvent.Forms());
      case "session.renamed" -> result.add(new HarnessEvent.Title(text(data, TITLE)));
      case "session.inbox.delivered", "session.revert.committed" ->
          result.add(new HarnessEvent.Refresh());
      case "session.execution.started" -> result.add(new HarnessEvent.Status(true));
      case "session.execution.succeeded", "session.execution.interrupted" ->
          result.add(new HarnessEvent.Status(false));
      case "session.execution.failed" -> {
        result.add(new HarnessEvent.Error(error(data.path(ERROR_FIELD))));
        result.add(new HarnessEvent.Status(false));
      }
      case "session.text.started", "session.reasoning.started" -> {
        var messageId = text(data, ASSISTANT_MESSAGE_ID);
        var partType = partType(type);
        result.add(new HarnessEvent.Message(messageId, ASSISTANT));
        result.add(
            new HarnessEvent.Part(
                messageId, new ChatPart(partId(partType, data), partType, "", null, null)));
      }
      case "session.text.delta", "session.reasoning.delta" -> {
        var partType = partType(type);
        result.add(
            new HarnessEvent.Delta(
                text(data, ASSISTANT_MESSAGE_ID), partId(partType, data), text(data, "delta")));
      }
      case "session.text.ended", "session.reasoning.ended" -> {
        var partType = partType(type);
        result.add(
            new HarnessEvent.Part(
                text(data, ASSISTANT_MESSAGE_ID),
                new ChatPart(partId(partType, data), partType, text(data, "text"), null, null)));
      }
      case "session.tool.input.started" -> {
        var id = text(data, "id");
        var name = text(data, "name");
        var part = new ChatPart(id, "tool", name, name, "pending");
        tools.put(id, part);
        result.add(new HarnessEvent.Part(text(data, ASSISTANT_MESSAGE_ID), part));
      }
      case "session.tool.called", "session.tool.progress" -> {
        var id = text(data, "id");
        var input = data.path(INPUT).isObject() ? data.path(INPUT) : null;
        var part = tool(tools.get(id), id).with(RUNNING, input, null);
        tools.put(id, part);
        result.add(new HarnessEvent.Part(text(data, ASSISTANT_MESSAGE_ID), part));
      }
      case "session.tool.success", "session.tool.failed" -> {
        var id = text(data, "id");
        var failed = type.endsWith("failed");
        var output = output(data.path(CONTENT), failed ? data.path(ERROR_FIELD) : null);
        var part = tool(tools.remove(id), id).with(failed ? ERROR_FIELD : COMPLETED, null, output);
        result.add(new HarnessEvent.Part(text(data, ASSISTANT_MESSAGE_ID), part));
      }
      default -> {
        return List.of();
      }
    }
    return result.stream().map(e -> new HarnessEventEnvelope(sessionId, e)).toList();
  }

  static ChatMessage message(JsonNode message) {
    var id = text(message, "id");
    var type = text(message, "type");
    if ("user".equals(type)) {
      return new ChatMessage(
          id,
          "user",
          List.of(new ChatPart(id + ":text", "text", text(message, "text"), null, null)));
    }
    if (!ASSISTANT.equals(type)) {
      return null;
    }
    var parts = new ArrayList<ChatPart>();
    var ordinal = 0;
    for (var content : message.path(CONTENT)) {
      var mapped = part(id, ordinal++, content);
      if (mapped != null) {
        parts.add(mapped);
      }
    }
    return new ChatMessage(id, ASSISTANT, parts);
  }

  static ChatPart part(String messageId, int ordinal, JsonNode content) {
    var type = text(content, "type");
    if ("text".equals(type) || REASONING.equals(type)) {
      return new ChatPart(
          messageId + ":" + type + ":" + ordinal, type, text(content, "text"), null, null);
    }
    if (!"tool".equals(type)) {
      return null;
    }
    var name = text(content, "name");
    var state = content.path("state");
    var status = text(state, STATUS);
    if ("streaming".equals(status)) {
      status = "pending";
    }
    var input = state.path(INPUT).isObject() ? state.path(INPUT) : null;
    var finished = COMPLETED.equals(status) || ERROR_FIELD.equals(status);
    var error = ERROR_FIELD.equals(status) ? state.path(ERROR_FIELD) : null;
    var output = finished ? output(state.path(CONTENT), error) : null;
    return new ChatPart(text(content, "id"), "tool", name, name, status, input, output);
  }

  /** A tool part this stream has not seen start, as when it was opened mid-call. */
  static ChatPart tool(ChatPart known, String id) {
    return known != null ? known : new ChatPart(id, "tool", null, null, RUNNING);
  }

  /**
   * The text a tool returned, then the error it failed with, if any; files it returned are left
   * out. Cut to {@link ChatPart#MAX_OUTPUT} characters, keeping the end, where errors usually are.
   */
  static String output(JsonNode content, JsonNode error) {
    var output = new StringBuilder();
    for (var item : content) {
      var text = text(item, "text");
      if ("text".equals(text(item, "type")) && text != null) {
        output.append(output.isEmpty() ? "" : "\n").append(text);
      }
    }
    if (error != null && text(error, MESSAGE_FIELD) != null) {
      output.append(output.isEmpty() ? "" : "\n").append(text(error, MESSAGE_FIELD));
    }
    if (output.length() > ChatPart.MAX_OUTPUT) {
      return "…" + output.substring(output.length() - ChatPart.MAX_OUTPUT + 1);
    }
    return output.toString();
  }

  static String partId(String type, JsonNode data) {
    return text(data, ASSISTANT_MESSAGE_ID) + ":" + type + ":" + data.path("ordinal").asInt();
  }

  private JsonNode call(HarnessEndpoint endpoint, String method, String path, Object body) {
    var publisher =
        body == null
            ? BodyPublishers.noBody()
            : BodyPublishers.ofString(json.writeValueAsString(body));
    var response =
        check(
            send(
                request(endpoint, path)
                    .header(CONTENT_TYPE, "application/json")
                    .method(method, publisher)));
    return response.body() == null || response.body().isBlank()
        ? json.nullNode()
        : json.readTree(response.body());
  }

  private HttpRequest.Builder request(HarnessEndpoint endpoint, String path) {
    var credentials = USER + ":" + endpoint.password();
    var request =
        HttpRequest.newBuilder(URI.create(endpoint.baseUrl() + path))
            .timeout(REQUEST_TIMEOUT)
            .header(
                "Authorization",
                "Basic "
                    + Base64.getEncoder()
                        .encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
    callerToken(endpoint).ifPresent(token -> request.header(CALLER_TOKEN, token));
    return request;
  }

  /**
   * Uses the existing hub transport and rotated credential, without harness basic authentication.
   */
  @Override
  public void sendHubMessage(URI target, Path tokenFile, Object message) {
    var token =
        AgentHubClient.callerToken(tokenFile)
            .orElseThrow(
                () -> new HarnessUnavailableException("agent hub caller token is unavailable"));
    var body = json.writeValueAsBytes(message);
    if (body.length > 524_288)
      throw new HarnessUnavailableException("agent hub message exceeds its limit");
    var request =
        HttpRequest.newBuilder(target)
            .timeout(REQUEST_TIMEOUT)
            .header(CALLER_TOKEN, token)
            .header(CONTENT_TYPE, "application/json")
            .POST(BodyPublishers.ofByteArray(body))
            .build();
    try {
      var response = http.send(request, BodyHandlers.discarding());
      if (response.statusCode() != 202) {
        throw new HarnessUnavailableException(
            "agent hub message answered " + response.statusCode());
      }
    } catch (IOException e) {
      throw new HarnessUnavailableException("agent hub message is unavailable", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new HarnessUnavailableException("interrupted sending agent hub message", e);
    }
  }

  // Absent outside a cluster, where the hub refuses the call and says so.
  static Optional<String> callerToken(HarnessEndpoint endpoint) {
    return AgentHubClient.callerToken(endpoint.callerToken());
  }

  private HttpResponse<String> send(HttpRequest.Builder request) {
    try {
      return http.send(request.build(), BodyHandlers.ofString());
    } catch (IOException e) {
      throw new HarnessUnavailableException("the workspace's OpenCode service is not answering", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new HarnessUnavailableException("interrupted calling OpenCode", e);
    }
  }

  static HttpResponse<String> check(HttpResponse<String> response) {
    if (response.statusCode() / 100 != 2) {
      throw new HarnessUnavailableException("OpenCode V2 answered " + response.statusCode());
    }
    return response;
  }

  static String withLocation(String path, String directory) {
    return path + (path.contains("?") ? "&" : "?") + "location%5Bdirectory%5D=" + encode(directory);
  }

  static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  // Keeps the base's own path, which is the tunnel's prefix for a harness on a VM.
  static URI websocket(URI base, String path) {
    var scheme = "https".equals(base.getScheme()) ? "wss" : "ws";
    var prefix = base.getRawPath() == null ? "" : withoutTrailingSlashes(base.getRawPath());
    return URI.create(scheme + "://" + base.getAuthority() + prefix + path);
  }

  static Instant instant(Number millis) {
    return Instant.ofEpochMilli(millis.longValue());
  }

  static Long longNumber(JsonNode node, String field) {
    var value = node.get(field);
    return value == null || !value.isNumber() ? null : value.asLong();
  }

  static Double number(JsonNode node, String field) {
    var value = node.get(field);
    return value == null || !value.isNumber() ? null : value.asDouble();
  }

  static String nullableText(JsonNode node, String field) {
    var value = node.get(field);
    return value == null || value.isNull() ? null : value.asString();
  }

  static String text(JsonNode node, String field) {
    return nullableText(node, field);
  }

  static String error(JsonNode error) {
    var message = text(error, MESSAGE_FIELD);
    if (message == null) {
      message = text(error.path("data"), MESSAGE_FIELD);
    }
    return message == null ? "The reply failed" : message;
  }

  private static UsageMessage usageMessage(JsonNode message) {

    var tokens = message.path("tokens");
    var values =
        List.of(
            tokens.path(INPUT),
            tokens.path("output"),
            tokens.path(REASONING),
            tokens.path("cache").path("read"),
            tokens.path("cache").path("write"));
    boolean valid =
        values.stream()
            .allMatch(v -> v.isIntegralNumber() && v.canConvertToLong() && v.asLong() >= 0);
    var completed = message.path("time").path(COMPLETED);
    return new UsageMessage(
        text(message, "id"),
        text(message, "type"),
        text(message.path(MODEL), PROVIDER_ID),
        text(message.path(MODEL), "id"),
        completed.isNumber() && completed.asLong() >= 0 ? completed.asLong() : null,
        valid
            ? new UsageMessage.Tokens(
                values.get(0).asLong(),
                values.get(1).asLong(),
                values.get(2).asLong(),
                values.get(3).asLong(),
                values.get(4).asLong())
            : null);
  }

  private static String partType(String eventType) {
    return eventType.contains(REASONING) ? REASONING : "text";
  }

  private void readEvents(
      HttpRequest request,
      AtomicReference<InputStream> body,
      Consumer<HarnessEventEnvelope> onEvent,
      AtomicBoolean closed,
      Runnable onEnd) {

    try {
      var response = http.send(request, BodyHandlers.ofInputStream());
      body.set(response.body());
      if (response.statusCode() / 100 != 2) {
        throw new IOException("event stream answered " + response.statusCode());
      }
      read(response.body(), onEvent, closed);
    } catch (IOException e) {
      if (!closed.get()) {
        LOG.info("OpenCode V2 event stream ended: {}", e.getMessage());
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    } finally {
      if (!closed.get()) {
        onEnd.run();
      }
    }
  }
}
