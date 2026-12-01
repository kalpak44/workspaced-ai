package io.github.kalpak44.workspacedai.agenthub.tunnel;

import io.github.kalpak44.workspacedai.agenthub.streams.HarnessStream;
import io.github.kalpak44.workspacedai.agenthub.streams.StreamConnection;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Arrays;

/** Upload and response run independently: a harness may respond before reading the whole body. */
final class StreamHttpProxy {
  private StreamHttpProxy() {}

  static void carry(
      StreamConnection connection,
      HarnessTarget target,
      HttpServletRequest request,
      HttpServletResponse response) {
    try (var stream =
        connection.open(
            "http", request.getMethod(), target.path(), ProxyHeaders.ofRequest(request))) {
      var upload =
          Thread.ofVirtual().name("harness-stream-upload").start(() -> upload(stream, request));
      try {
        answer(stream, response);
      } finally {
        stream.close();
        upload.interrupt();
      }
    }
  }

  private static void upload(HarnessStream stream, HttpServletRequest request) {
    try (var body = request.getInputStream()) {
      var buffer = new byte[HarnessStream.CHUNK];
      int read;
      while ((read = body.read(buffer)) >= 0) {
        if (read > 0) stream.send(Arrays.copyOf(buffer, read));
      }
      stream.endRequest();
    } catch (IOException _) {
      stream.abort(1);
    } catch (RuntimeException _) {
      stream.close();
    }
  }

  private static void answer(HarnessStream stream, HttpServletResponse response) {
    var head = stream.awaitHead();
    response.setStatus(head.path("status").asInt());
    for (var entry : head.path("headers").properties()) {
      if (!ProxyHeaders.dropped(entry.getKey())) {
        for (var value : entry.getValue()) response.addHeader(entry.getKey(), value.asString());
      }
    }
    try {
      response.flushBuffer();
      var out = response.getOutputStream();
      byte[] bytes;
      while ((bytes = stream.next()) != null) {
        out.write(bytes);
        out.flush();
        stream.consumed(bytes.length);
      }
    } catch (IOException _) {
      stream.abort(1);
    }
  }
}
