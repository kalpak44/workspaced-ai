package io.github.kalpak44.workspacedai.vmmanager.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class UrlPathsTest {
  @ParameterizedTest
  @CsvSource({
    "'',''",
    "'///',''",
    "'https://example.com/','https://example.com'",
    "'https://example.com/prefix///','https://example.com/prefix'",
    "'https://example.com/a/b','https://example.com/a/b'"
  })
  void removesOnlyTrailingSlashes(String input, String expected) {
    assertThat(UrlPaths.withoutTrailingSlashes(input)).isEqualTo(expected);
  }
}
