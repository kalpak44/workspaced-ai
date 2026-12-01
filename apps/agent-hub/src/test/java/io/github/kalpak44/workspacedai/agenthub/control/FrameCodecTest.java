package io.github.kalpak44.workspacedai.agenthub.control;

import static org.assertj.core.api.Assertions.*;

import java.nio.ByteBuffer;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

class FrameCodecTest {
  private static final HexFormat HEX = HexFormat.of();

  @Test
  void sharedGoldenFramesRoundTripWithoutChangingOneByte() {
    for (var vector : ProtocolVectors.ALL.path("frames")) {
      var encoded = HEX.parseHex(vector.path("hex").asText());
      var frame = FrameCodec.decode(ByteBuffer.wrap(encoded));
      var decoded = vector.path("decoded");
      assertThat(frame.type())
          .as(vector.path("name").asText())
          .isEqualTo(decoded.path("type").asInt());
      assertThat(frame.stream()).isEqualTo(decoded.path("streamId").asLong());
      if (decoded.has("envelope"))
        assertThat(ProtocolVectors.JSON.readTree(frame.payload()))
            .isEqualTo(decoded.path("envelope"));
      if (decoded.has("json"))
        assertThat(ProtocolVectors.JSON.readTree(frame.payload())).isEqualTo(decoded.path("json"));
      if (decoded.has("payloadHex"))
        assertThat(HEX.formatHex(frame.payload())).isEqualTo(decoded.path("payloadHex").asText());
      if (decoded.has("credit"))
        assertThat(Integer.toUnsignedLong(ByteBuffer.wrap(frame.payload()).getInt()))
            .isEqualTo(decoded.path("credit").asLong());
      assertThat(FrameCodec.encode(frame)).isEqualTo(ByteBuffer.wrap(encoded));
    }
  }

  @Test
  void sharedInvalidAndOversizedFramesUseTheSpecifiedCloseCodes() {
    for (var vector : ProtocolVectors.ALL.path("invalidFrames")) {
      assertThatThrownBy(
              () -> FrameCodec.decode(ByteBuffer.wrap(HEX.parseHex(vector.path("hex").asText()))))
          .isInstanceOfSatisfying(
              ProtocolException.class,
              e -> assertThat(e.closeCode()).isEqualTo(vector.path("closeCode").asInt()));
    }
    for (var vector : ProtocolVectors.ALL.path("oversizeFrames")) {
      var bytes = ByteBuffer.allocate(5 + vector.path("payloadBytes").asInt());
      bytes
          .put((byte) vector.path("type").asInt())
          .putInt(vector.path("streamId").asInt())
          .rewind();
      assertThatThrownBy(() -> FrameCodec.decode(bytes))
          .isInstanceOfSatisfying(
              ProtocolException.class, e -> assertThat(e.closeCode()).isEqualTo(1009));
    }
  }

  @Test
  void streamIdsAreUnsignedAndDecodeDoesNotConsumeTheCallerBuffer() {
    var encoded = FrameCodec.encode(new FrameCodec.Frame(2, 0xffffffffL, new byte[0]));
    assertThat(FrameCodec.decode(encoded).stream()).isEqualTo(0xffffffffL);
    assertThat(encoded.position()).isZero();
    for (long id : new long[] {-1, 0x100000000L})
      assertThatThrownBy(() -> FrameCodec.encode(new FrameCodec.Frame(2, id, new byte[0])))
          .isInstanceOf(ProtocolException.class);
    for (int type : new int[] {-1, 5, 256})
      assertThatThrownBy(() -> FrameCodec.encode(new FrameCodec.Frame(type, 2, new byte[0])))
          .isInstanceOf(ProtocolException.class);
  }

  @Test
  void exactPayloadLimitsAreAccepted() {
    int[] limits = {524288, 65536, 32768, 1024, 4};
    for (int type = 0; type < limits.length; type++) {
      var frame = new FrameCodec.Frame(type, type == 0 ? 0 : 2, new byte[limits[type]]);
      assertThat(FrameCodec.decode(FrameCodec.encode(frame)).payload()).hasSize(limits[type]);
    }
  }
}
