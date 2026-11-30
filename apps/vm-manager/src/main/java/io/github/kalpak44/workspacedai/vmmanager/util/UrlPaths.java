package io.github.kalpak44.workspacedai.vmmanager.util;

/** Path operations that do not interpret or decode URL components. */
public final class UrlPaths {
  private UrlPaths() {}

  public static String withoutTrailingSlashes(String value) {
    int end = value.length();
    while (end > 0 && value.charAt(end - 1) == '/') {
      end--;
    }
    return value.substring(0, end);
  }
}
