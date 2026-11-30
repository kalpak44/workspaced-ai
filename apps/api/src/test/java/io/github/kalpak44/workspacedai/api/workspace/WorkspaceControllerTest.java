package io.github.kalpak44.workspacedai.api.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.github.kalpak44.workspacedai.api.TestDatabase;
import io.github.kalpak44.workspacedai.api.TestRuntime;
import io.github.kalpak44.workspacedai.api.TestUsers;
import io.github.kalpak44.workspacedai.api.compute.ComputeProvider;
import io.github.kalpak44.workspacedai.api.provider.ApiKeyCheck;
import io.github.kalpak44.workspacedai.api.provider.ModelProvider;
import io.github.kalpak44.workspacedai.api.provider.ProviderUnreachableException;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceEnvironment;
import io.github.kalpak44.workspacedai.api.runtime.WorkspaceRuntime;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
@Import({TestDatabase.class, TestRuntime.class})
class WorkspaceControllerTest {

  private static final JsonMapper JSON = JsonMapper.builder().build();

  @LocalServerPort int port;

  @Autowired WorkspaceRepository repository;
  @MockitoBean ApiKeyCheck keyCheck;
  @MockitoSpyBean WorkspaceRuntime runtime;

  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void emptyTable() {
    repository.deleteAll();
    when(keyCheck.accepts(any(), any())).thenReturn(true);
  }

  @Test
  void createsAChatGptWorkspaceWithoutAnyProviderKey() throws Exception {
    var response =
        send(
            "POST",
            "",
            "{\"name\":\"Plan workspace\",\"modelProvider\":\"openai\",\"useChatGptPlan\":true}");
    assertThat(response.statusCode()).isEqualTo(201);
    var created = JSON.readValue(response.body(), Workspace.class);
    assertThat(repository.findById(created.id()).orElseThrow().isChatGptSetup()).isTrue();
    var environment = ArgumentCaptor.forClass(WorkspaceEnvironment.class);
    verify(runtime).start(eq(created.id()), any(), any(), any(), environment.capture());
    assertThat(environment.getValue().config())
        .containsEntry("WORKSPACED_AI_PROVIDER", "openai-chatgpt");
    assertThat(environment.getValue().secrets())
        .doesNotContainKeys("OPENROUTER_API_KEY", "OPENAI_API_KEY");
    verify(keyCheck, never()).accepts(any(), any());
  }

  @Test
  void refusesAChatGptSetupWithAnApiKey() throws Exception {
    assertThat(
            send(
                    "POST",
                    "",
                    "{\"name\":\"Plan workspace\",\"modelProvider\":\"openai\",\"useChatGptPlan\":true,\"apiKey\":\"not-a-key\"}")
                .statusCode())
        .isEqualTo(400);
  }

  @Test
  void createsAndListsInCreationOrder() throws Exception {
    var created = send("POST", "", body("  Research  ", "openrouter", " sk-or-1\\n"));
    assertThat(created.statusCode()).isEqualTo(201);
    var research = JSON.readValue(created.body(), Workspace.class);
    assertThat(research.name()).isEqualTo("Research");
    assertThat(research.modelProvider()).isEqualTo("openrouter");
    // The key is checked as it would be used, without the whitespace a paste brings along.
    verify(keyCheck).accepts(ModelProvider.OPENROUTER, "sk-or-1");
    // Outside the cluster nothing is started, so a workspace is usable at once.
    assertThat(research.status()).isEqualTo(WorkspaceStatus.READY);
    assertThat(created.headers().firstValue("Location"))
        .hasValueSatisfying(l -> assertThat(l).endsWith("/api/v1/workspaces/" + research.id()));

    create("Docs");

    assertThat(list()).extracting(Workspace::name).containsExactly("Research", "Docs");
  }

  @Test
  void createsNothingWithAKeyTheProviderRejects() throws Exception {
    when(keyCheck.accepts(ModelProvider.OPENROUTER, "sk-bad")).thenReturn(false);
    var refused = send("POST", "", body("Research", "openrouter", "sk-bad"));
    assertThat(refused.statusCode()).isEqualTo(422);
    assertThat(JSON.readTree(refused.body()).get("detail").asString())
        .isEqualTo("OpenRouter rejected the API key");
    assertThat(list()).isEmpty();
  }

  @Test
  void createsNothingWhenTheProviderCannotBeReached() throws Exception {
    when(keyCheck.accepts(eq(ModelProvider.OPENROUTER), any()))
        .thenThrow(new ProviderUnreachableException(ModelProvider.OPENROUTER, null));
    assertThat(send("POST", "", body("Research", "openrouter", "sk-or-1")).statusCode())
        .isEqualTo(502);
    assertThat(list()).isEmpty();
  }

  @Test
  void rejectsAnUnknownOrMissingProvider() throws Exception {
    assertThat(send("POST", "", body("Research", "nope", "sk-or-1")).statusCode()).isEqualTo(400);
    assertThat(send("POST", "", "{\"name\":\"Research\"}").statusCode()).isEqualTo(400);
    assertThat(list()).isEmpty();
  }

  @Test
  void createsNothingWithABlankKey() throws Exception {
    assertThat(send("POST", "", body("Blank", "openrouter", "  ")).statusCode()).isEqualTo(400);
    verify(keyCheck, never()).accepts(any(), any());
    assertThat(list()).isEmpty();
  }

  @Test
  void createsAnUnlistedDraftWithoutAKeyOrAVm() throws Exception {
    var created = send("POST", "", draftBody("Later"));

    assertThat(created.statusCode()).isEqualTo(201);
    var draft = JSON.readValue(created.body(), Workspace.class);
    assertThat(draft.status()).isEqualTo(WorkspaceStatus.DRAFT);
    assertThat(draft.serverType()).isEqualTo("cx23");
    verify(keyCheck, never()).accepts(any(), any());
    verify(runtime, never()).start(any(), any(), any(), any(), any());
    assertThat(list()).isEmpty();
  }

  @Test
  void launchesADraftWithItsKeyUnderTheSameId() throws Exception {
    var id = draft("Later");

    var launched = send("POST", "/" + id + "/launch", "{\"apiKey\":\" sk-or-2\\n\"}");

    assertThat(launched.statusCode()).isEqualTo(200);
    assertThat(JSON.readValue(launched.body(), Workspace.class).id()).isEqualTo(id);
    verify(keyCheck).accepts(ModelProvider.OPENROUTER, "sk-or-2");
    var environment = ArgumentCaptor.forClass(WorkspaceEnvironment.class);
    verify(runtime)
        .start(eq(id), any(), eq(ComputeProvider.HETZNER), eq("cx23"), environment.capture());
    assertThat(environment.getValue().secrets()).containsEntry("OPENROUTER_API_KEY", "sk-or-2");
    assertThat(list()).extracting(Workspace::id).containsExactly(id);
    // A second launch would start a second VM for the same workspace.
    assertThat(send("POST", "/" + id + "/launch", "{\"apiKey\":\"sk-or-2\"}").statusCode())
        .isEqualTo(409);
  }

  @Test
  void keepsADraftWhoseKeyTheProviderRejects() throws Exception {
    when(keyCheck.accepts(ModelProvider.OPENROUTER, "sk-bad")).thenReturn(false);
    var id = draft("Later");

    assertThat(send("POST", "/" + id + "/launch", "{\"apiKey\":\"sk-bad\"}").statusCode())
        .isEqualTo(422);
    assertThat(repository.findById(id)).hasValueSatisfying(w -> assertThat(w.isDraft()).isTrue());
    assertThat(send("POST", "/" + id + "/launch", "{\"apiKey\":\"sk-or-1\"}").statusCode())
        .isEqualTo(200);
  }

  @Test
  void refusesToLaunchWithoutAKeyOrAWorkspace() throws Exception {
    var id = draft("Later");
    assertThat(send("POST", "/" + id + "/launch", "{\"apiKey\":\" \"}").statusCode())
        .isEqualTo(400);
    assertThat(send("POST", "/" + id + "/launch", "{}").statusCode()).isEqualTo(400);
    assertThat(
            send("POST", "/" + UUID.randomUUID() + "/launch", "{\"apiKey\":\"sk-or-1\"}")
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void deletesADraftWithoutTouchingTheRuntime() throws Exception {
    var id = draft("Abandoned");

    assertThat(send("DELETE", "/" + id, null).statusCode()).isEqualTo(204);
    assertThat(repository.existsById(id)).isFalse();
    verify(runtime, never()).stop(id);
  }

  @Test
  void cleansUpOnlyDraftsOlderThanTheirMaxAge() throws Exception {
    var draft = draft("Abandoned");
    var launched = create("Kept");

    new DraftCleanup(repository, Duration.ofHours(1)).run();
    assertThat(repository.existsById(draft)).isTrue();

    new DraftCleanup(repository, Duration.ofSeconds(-60)).run();
    assertThat(repository.existsById(draft)).isFalse();
    assertThat(repository.existsById(launched)).isTrue();
  }

  @Test
  void listsTheSupportedModelProviders() throws Exception {
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/model-providers"))
            .header("Authorization", TestUsers.adminBearer())
            .build();
    var providers = JSON.readTree(http.send(request, BodyHandlers.ofString()).body());
    assertThat(providers).hasSize(1);
    assertThat(providers.get(0).get("id").asString()).isEqualTo("openrouter");
    assertThat(providers.get(0).get("baseUrl").asString())
        .isEqualTo("https://openrouter.ai/api/v1");
    assertThat(providers.get(0).get("apiKeyVariable").asString()).isEqualTo("OPENROUTER_API_KEY");
  }

  @Test
  void renames() throws Exception {
    var id = create("Old");
    var renamed = send("PUT", "/" + id, "{\"name\":\"New\"}");
    assertThat(renamed.statusCode()).isEqualTo(200);
    assertThat(JSON.readValue(renamed.body(), Workspace.class))
        .isEqualTo(
            new Workspace(
                id,
                "New",
                "openrouter",
                null,
                null,
                "UTC",
                WorkspaceStatus.READY,
                false,
                false,
                null,
                TestUsers.ADMIN));
    assertThat(list()).extracting(Workspace::name).containsExactly("New");
  }

  @Test
  void startsTheHarnessInTheZoneItWasCreatedWith() throws Exception {
    var created =
        send(
            "POST",
            "",
            "{\"name\":\"Here\",\"modelProvider\":\"openrouter\",\"apiKey\":\"sk-or-1\","
                + "\"timeZone\":\"Europe/Sofia\"}");
    var workspace = JSON.readValue(created.body(), Workspace.class);

    assertThat(workspace.timeZone()).isEqualTo("Europe/Sofia");
    var environment = ArgumentCaptor.forClass(WorkspaceEnvironment.class);
    verify(runtime).start(eq(workspace.id()), any(), any(), any(), environment.capture());
    assertThat(environment.getValue().config()).containsEntry("USER_TIMEZONE", "Europe/Sofia");
    // One with none is in UTC rather than in no zone at all.
    var elsewhere = create("Elsewhere");
    assertThat(list())
        .filteredOn(w -> w.id().equals(elsewhere))
        .extracting(Workspace::timeZone)
        .containsExactly("UTC");
  }

  @Test
  void changesTheZoneAndAsksForARestartOnlyWhenItMoves() throws Exception {
    var id = create("Research");

    var same = send("PUT", "/" + id + "/time-zone", "{\"timeZone\":\"UTC\"}");
    assertThat(JSON.readValue(same.body(), Workspace.class).restartRequired()).isFalse();
    verify(runtime, never()).setSystemVariable(any(), any(), any());

    var moved = send("PUT", "/" + id + "/time-zone", "{\"timeZone\":\"America/New_York\"}");
    assertThat(moved.statusCode()).isEqualTo(200);
    var workspace = JSON.readValue(moved.body(), Workspace.class);
    assertThat(workspace.timeZone()).isEqualTo("America/New_York");
    assertThat(workspace.restartRequired()).isTrue();
    verify(runtime).setSystemVariable(id, "USER_TIMEZONE", "America/New_York");

    send("POST", "/" + id + "/restart", null);
    assertThat(list().getFirst().restartRequired()).isFalse();
  }

  @Test
  void refusesWhatIsNotARegionZone() throws Exception {
    var id = create("Research");
    for (var zone : List.of("Mars/Olympus", "+02:00", "", "CET1")) {
      assertThat(
              send("PUT", "/" + id + "/time-zone", "{\"timeZone\":\"" + zone + "\"}").statusCode())
          .as(zone)
          .isEqualTo(400);
    }
    assertThat(
            send(
                    "POST",
                    "",
                    "{\"name\":\"X\",\"modelProvider\":\"openrouter\",\"apiKey\":\"k\",\"timeZone\":\"Nowhere\"}")
                .statusCode())
        .isEqualTo(400);
    assertThat(
            send("PUT", "/" + UUID.randomUUID() + "/time-zone", "{\"timeZone\":\"UTC\"}")
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void deletes() throws Exception {
    var id = create("Gone");
    assertThat(send("DELETE", "/" + id, null).statusCode()).isEqualTo(204);
    assertThat(list()).isEmpty();
  }

  @Test
  void restarts() throws Exception {
    var id = create("Running");
    assertThat(send("POST", "/" + id + "/restart", null).statusCode()).isEqualTo(202);
    assertThat(send("POST", "/" + UUID.randomUUID() + "/restart", null).statusCode())
        .isEqualTo(404);
  }

  @Test
  void refusesToRestartAPausedWorkspace() throws Exception {
    var id = create("Paused");
    runtime.pause(id);

    assertThat(send("POST", "/" + id + "/restart", null).statusCode()).isEqualTo(409);
    verify(runtime, never()).restart(id);
  }

  @Test
  void answersNotFoundForAnUnknownIdAsAProblemDetail() throws Exception {
    var id = UUID.randomUUID();
    var renamed = send("PUT", "/" + id, "{\"name\":\"x\"}");
    assertThat(renamed.statusCode()).isEqualTo(404);
    assertThat(renamed.headers().firstValue("Content-Type")).hasValue("application/problem+json");
    var problem = JSON.readTree(renamed.body());
    assertThat(problem.get("status").asInt()).isEqualTo(404);
    assertThat(problem.get("detail").asString()).isEqualTo("no workspace " + id);
    assertThat(send("DELETE", "/" + id, null).statusCode()).isEqualTo(404);
  }

  @Test
  void rejectsABlankOrOverlongName() throws Exception {
    assertThat(send("POST", "", body("   ", "openrouter", "k")).statusCode()).isEqualTo(400);
    assertThat(send("POST", "", body("x".repeat(101), "openrouter", "k")).statusCode())
        .isEqualTo(400);
    assertThat(send("POST", "", "{}").statusCode()).isEqualTo(400);
    assertThat(send("PUT", "/" + create("Kept"), "{\"name\":\"   \"}").statusCode()).isEqualTo(400);
  }

  @Test
  void rejectsAnIdThatIsNotAUuid() throws Exception {
    assertThat(send("DELETE", "/not-a-uuid", null).statusCode()).isEqualTo(400);
  }

  private UUID create(String name) throws Exception {
    var response = send("POST", "", body(name, "openrouter", "sk-or-1"));
    return JSON.readValue(response.body(), Workspace.class).id();
  }

  private UUID draft(String name) throws Exception {
    return JSON.readValue(send("POST", "", draftBody(name)).body(), Workspace.class).id();
  }

  private static String draftBody(String name) {
    return "{\"name\":\"" + name + "\",\"modelProvider\":\"openrouter\",\"serverType\":\"cx23\"}";
  }

  private static String body(String name, String provider, String apiKey) {
    return "{\"name\":\""
        + name
        + "\",\"modelProvider\":\""
        + provider
        + "\",\"apiKey\":\""
        + apiKey
        + "\"}";
  }

  private List<Workspace> list() throws Exception {
    return JSON.readValue(send("GET", "", null).body(), new TypeReference<>() {});
  }

  private HttpResponse<String> send(String method, String path, String json) throws Exception {
    var body = json == null ? BodyPublishers.noBody() : BodyPublishers.ofString(json);
    var request =
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/workspaces" + path))
            .header("Authorization", TestUsers.adminBearer())
            .header("Content-Type", "application/json")
            .method(method, body)
            .build();
    return http.send(request, BodyHandlers.ofString());
  }
}
