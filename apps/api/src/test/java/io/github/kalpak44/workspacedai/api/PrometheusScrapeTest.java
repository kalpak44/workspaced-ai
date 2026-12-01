package io.github.kalpak44.workspacedai.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;

@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    properties = "workspaced.metrics.scrape-host=")
@Import({TestDatabase.class, TestRuntime.class})
class PrometheusScrapeTest {

  @LocalServerPort int port;
  @Autowired JobMetrics metrics;

  private final HttpClient http = HttpClient.newHttpClient();

  @Test
  void exportsJobMetersWithThePodLabelToInClusterCallers() throws Exception {
    try (var pass = metrics.start("PrometheusScrapeTest")) {
      pass.visit();
    }
    var response = scrape(null);
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body())
        .contains("control_plane_job_duration_seconds_count", "control_plane_job_visited_count");
    assertThat(response.body().lines().filter(line -> line.startsWith("control_plane_job")))
        .allSatisfy(line -> assertThat(line).contains("pod=\""));
  }

  @Test
  void emptyScrapeHostRefusesEveryForwardedHost() throws Exception {
    for (var host :
        new String[] {"traefik.internal.pavel-usanli.online", "ai.workspaced.online", ""}) {
      var response = scrape(host);
      assertThat(response.statusCode()).as("forwarded host: %s", host).isEqualTo(404);
      assertThat(response.body()).doesNotContain("control_plane_job");
      assertThat(response.headers().firstValue("WWW-Authenticate")).isEmpty();
    }
  }

  private HttpResponse<String> scrape(String host) throws Exception {
    var request =
        HttpRequest.newBuilder(
            URI.create("http://localhost:" + port + "/api/v1/actuator/prometheus"));
    if (host != null) {
      request.header("X-Forwarded-Host", host);
    }
    return http.send(request.build(), BodyHandlers.ofString());
  }
}
