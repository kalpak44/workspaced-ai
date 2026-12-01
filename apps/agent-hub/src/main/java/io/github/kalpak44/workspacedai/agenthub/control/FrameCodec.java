package io.github.kalpak44.workspacedai.agenthub.control;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Stateless connection framing. Stream lifecycle validation belongs to streams.v1. */
public final class FrameCodec {
  public static final int MAX_MESSAGE = 524293;
  private static final int[] LIMITS = {524288, 65536, 32768, 1024, 4};

  private FrameCodec() {}

  public record Frame(int type, long stream, byte[] payload) {
    @Override
    public boolean equals(Object other) {
      return other instanceof Frame frame
          && type == frame.type
          && stream == frame.stream
          && Arrays.equals(payload, frame.payload);
    }

    @Override
    public int hashCode() {
      int result = Integer.hashCode(type);
      result = 31 * result + Long.hashCode(stream);
      return 31 * result + Arrays.hashCode(payload);
    }

    @Override
    public String toString() {
      return "Frame[type="
          + type
          + ", stream="
          + stream
          + ", payload="
          + Arrays.toString(payload)
          + "]";
    }
  }

  public static Frame decode(ByteBuffer source) {
    var bytes = source.slice();
    if (bytes.remaining() > MAX_MESSAGE) fail(1009);
    if (bytes.remaining() < 5) fail(1002);
    int type = Byte.toUnsignedInt(bytes.get());
    long stream = Integer.toUnsignedLong(bytes.getInt());
    if (type > 4 || (type == 0) != (stream == 0)) fail(1002);
    if (bytes.remaining() > LIMITS[type]) fail(1009);
    if (type == 4 && bytes.remaining() != 4) fail(1002);
    var payload = new byte[bytes.remaining()];
    bytes.get(payload);
    return new Frame(type, stream, payload);
  }

  public static ByteBuffer encode(Frame frame) {
    if (frame.stream() < 0
        || frame.stream() > 0xffffffffL
        || (frame.type() < 0 || frame.type() > 4)) fail(1002);
    if (frame.payload().length > MAX_MESSAGE - 5) fail(1009);
    var bytes = ByteBuffer.allocate(5 + frame.payload().length);
    bytes.put((byte) frame.type()).putInt((int) frame.stream()).put(frame.payload()).flip();
    decode(bytes);
    return bytes;
  }

  private static void fail(int status) {
    throw new ProtocolException(status, "invalid_frame", null, true);
  }
}
