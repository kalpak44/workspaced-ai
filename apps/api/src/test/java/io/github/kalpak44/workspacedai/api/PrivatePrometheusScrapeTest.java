package io.github.kalpak44.workspacedai.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = "workspaced.metrics.scrape-host=traefik.internal.pavel-usanli.online")
@Import({TestDatabase.class, TestRuntime.class})
class PrivatePrometheusScrapeTest {

  @LocalServerPort int port;

  private final HttpClient http = HttpClient.newHttpClient();

  @Test
  void allowsTheConfiguredScrapeHostWithoutUserAuthentication() throws Exception {
    for (var host :
        new String[] {
          "traefik.internal.pavel-usanli.online", "TRAEFIK.INTERNAL.PAVEL-USANLI.ONLINE:443"
        }) {
      assertThat(
              send(get("/actuator/prometheus")
                      .header("X-Forwarded-Host", host)
                      .header("Authorization", "Bearer stale-token"))
                  .statusCode())
          .as(host)
          .isEqualTo(200);
    }
  }

  @Test
  void hidesPrometheusFromThePublicHostEvenWithAUserToken() throws Exception {
    for (var token : new String[] {"Bearer invalid-token", TestUsers.adminBearer()}) {
      var response =
          send(
              get("/actuator/prometheus")
                  .header("X-Forwarded-Host", "ai.workspaced.online")
                  .header("Authorization", token));
      assertThat(response.statusCode()).isEqualTo(404);
      assertThat(response.body()).doesNotContain("control_plane_job");
      assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
    }
  }

  @Test
  void rejectsAmbiguousOrUnconfiguredForwardedHosts() throws Exception {
    for (var host :
        new String[] {
          "", "other.internal", "traefik.internal.pavel-usanli.online, ai.workspaced.online"
        }) {
      assertThat(send(get("/actuator/prometheus").header("X-Forwarded-Host", host)).statusCode())
          .as(host)
          .isEqualTo(404);
    }
    assertThat(
            send(get("/actuator/prometheus")
                    .header("X-Forwarded-Host", "traefik.internal.pavel-usanli.online")
                    .header("X-Forwarded-Host", "ai.workspaced.online"))
                .statusCode())
        .isEqualTo(404);
  }

  @Test
  void keepsReadinessPublic() throws Exception {
    var response =
        send(get("/actuator/health/readiness").header("X-Forwarded-Host", "ai.workspaced.online"));
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).contains("\"status\":\"UP\"");
  }

  @Test
  void doesNotExposeTheMetricsActuatorEvenToAnAdmin() throws Exception {
    var response = send(get("/actuator/metrics").header("Authorization", TestUsers.adminBearer()));
    assertThat(response.statusCode()).isEqualTo(404);
  }

  private HttpRequest.Builder get(String path) {
    return HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1" + path));
  }

  private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
    return http.send(request.build(), BodyHandlers.ofString());
  }
}
