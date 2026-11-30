package io.github.kalpak44.workspacedai.vmmanager;

/** Query fields used by the HTTP fixtures; the last occurrence wins. */
public final class QueryParameters {
  private QueryParameters() {}

  public static String lastValue(String query, String name) {
    String value = query;
    for (var field : query.split("&")) {
      int equals = field.indexOf('=');
      if (equals >= 0 && field.substring(0, equals).equals(name))
        value = field.substring(equals + 1);
    }
    return value;
  }
}
