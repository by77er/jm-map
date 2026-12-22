package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The messages of shared-map.proto, as the mod writes and reads them, with no gRPC library. */
class GrpcCodecTest {
  private static final HexFormat HEX = HexFormat.of();

  @Test
  void writesWhatProtocolBuffersWould() {
    // HelloRequest{protocol: 2}
    assertEquals("0802", HEX.formatHex(new Proto.Writer().number(1, 2).done()));
    // sint32 -1 is zigzag 1, and 300 is two bytes
    assertEquals("1001", HEX.formatHex(new Proto.Writer().signed(2, -1).done()));
    assertEquals("08ac02", HEX.formatHex(new Proto.Writer().number(1, 300).done()));
    // fixed64 is little-endian
    assertEquals(
        "290807060504030201",
        HEX.formatHex(new Proto.Writer().fixed(5, 0x0102030405060708L).done()));
    // an empty inner message still says it is there: Upload{gone: {}}
    assertEquals(
        "08002200",
        HEX.formatHex(new Proto.Writer().number(1, 0).message(4, new Proto.Writer()).done()));
  }

  @Test
  void readsBackWhatItWrites() {
    byte[] m =
        new Proto.Writer()
            .signed(1, -123456)
            .signed(2, Integer.MIN_VALUE)
            .signed(3, Integer.MAX_VALUE)
            .fixed(4, -2L)
            .text(5, "minecraft:overworld")
            .number(6, Long.MAX_VALUE)
            .done();
    var r = new Proto.Reader(m);
    assertTrue(r.next());
    assertEquals(-123456, r.signed());
    assertTrue(r.next());
    assertEquals(Integer.MIN_VALUE, r.signed());
    assertTrue(r.next());
    assertEquals(Integer.MAX_VALUE, r.signed());
    assertTrue(r.next());
    assertEquals(-2L, r.fixed());
    assertTrue(r.next());
    assertEquals("minecraft:overworld", r.text());
    assertTrue(r.next());
    assertEquals(Long.MAX_VALUE, r.number());
    assertFalse(r.next());
  }

  @Test
  void refusesWhatIsMalformed() {
    assertThrows(IllegalArgumentException.class, () -> read("0a05abcd")); // cut short
    assertThrows(IllegalArgumentException.class, () -> read("0080")); // field 0
    assertThrows(IllegalArgumentException.class, () -> read("0bff")); // wire type 3
    assertThrows(IllegalArgumentException.class, () -> read("08ffffffffffffffffffff01"));
  }

  private static void read(String hex) {
    var r = new Proto.Reader(HEX.parseHex(hex));
    while (r.next()) {
      r.skip();
    }
  }

  @Test
  void frames() {
    byte[] framed = Proto.framed(HEX.parseHex("0802"));
    assertEquals("00000000020802", HEX.formatHex(framed));
    assertArrayEquals(HEX.parseHex("0802"), Proto.only(framed).orElseThrow());
    assertTrue(Proto.only(HEX.parseHex("01000000020802")).isEmpty(), "compressed");
    assertTrue(Proto.only(HEX.parseHex("000000000208020000")).isEmpty(), "more than one message");
    assertTrue(Proto.only(HEX.parseHex("000000")).isEmpty());
  }

  @Test
  void acks() {
    assertEquals(
        new Answer.Accepted(), ack(new Proto.Writer().number(1, 7).message(2, new Proto.Writer())));
    assertEquals(7, GrpcMapServer.seqOf(new Proto.Reader(ackOf(7, 2, new Proto.Writer()))));
    // Needed, packed as proto3 writes it, and one by one as it may too
    var packed = new Proto.Writer().bytes(1, HEX.parseHex("00020a"));
    assertEquals(
        new Answer.Needed(List.of(0, 2, 10)),
        ack(new Proto.Writer().number(1, 1).message(3, packed)));
    var single = new Proto.Writer().number(1, 0).number(1, 5);
    assertEquals(new Answer.Needed(List.of(0, 5)), ack(new Proto.Writer().message(3, single)));
    assertEquals(
        new Answer.Needed(List.of()), ack(new Proto.Writer().message(3, new Proto.Writer())));
    assertEquals(new Answer.BadBody(), ack(refused(1, 0)));
    assertEquals(new Answer.TooBig(), ack(refused(2, 0)));
    assertEquals(new Answer.SlowDown(Duration.ofMillis(2500)), ack(refused(3, 2500)));
    assertEquals(new Answer.SlowDown(Duration.ofSeconds(30)), ack(refused(3, 0)));
    assertEquals(new Answer.SlowDown(Duration.ofSeconds(1)), ack(refused(3, 5)));
    assertEquals(new Answer.Stop(Link.Reason.FULL), ack(refused(4, 0)));
    assertEquals(new Answer.Failed(Link.Problem.BROKEN), ack(refused(99, 0)));
    assertEquals(new Answer.Failed(Link.Problem.NOT_A_MAP), ack(new Proto.Writer().number(1, 3)));
  }

  private static byte[] ackOf(long seq, int field, Proto.Writer inner) {
    return new Proto.Writer().number(1, seq).message(field, inner).done();
  }

  private static Proto.Writer refused(int why, int retryAfterMs) {
    var r = new Proto.Writer().number(1, why).text(2, "for people");
    if (retryAfterMs > 0) {
      r.number(3, retryAfterMs);
    }
    return new Proto.Writer().number(1, 1).message(4, r);
  }

  private static Answer ack(Proto.Writer w) {
    return GrpcMapServer.ack(new Proto.Reader(w.done()));
  }

  @Test
  void refusalsInTheHeaders() {
    assertEquals(Optional.empty(), refusal(Map.of()));
    assertEquals(Optional.empty(), refusal(Map.of("grpc-status", "0")));
    assertEquals(
        Optional.of(new Answer.Stop(Link.Reason.BAD_KEY)),
        refusal(Map.of("grpc-status", "16", "sharedmap-error", "bad_key")));
    assertEquals(
        Optional.of(new Answer.WrongWorld()),
        refusal(Map.of("grpc-status", "7", "sharedmap-error", "wrong_world")));
    assertEquals(
        Optional.of(new Answer.Stop(Link.Reason.NOT_OPEN)),
        refusal(Map.of("grpc-status", "9", "sharedmap-error", "not_open")));
    assertEquals(
        Optional.of(new Answer.Stop(Link.Reason.OLD_MOD)),
        refusal(Map.of("grpc-status", "9", "sharedmap-error", "old_protocol")));
    assertEquals(
        Optional.of(new Answer.SlowDown(Duration.ofMillis(4000))),
        refusal(
            Map.of("grpc-status", "8", "sharedmap-error", "slow_down", "retry-after-ms", "4000")));
    // Not in the map's own words: something in between, so only "no answer"
    assertEquals(
        Optional.of(new Answer.Failed(Link.Problem.NO_ANSWER)),
        refusal(Map.of("grpc-status", "16")));
    assertEquals(
        Optional.of(new Answer.Failed(Link.Problem.NO_ANSWER)),
        refusal(Map.of("grpc-status", "14", "sharedmap-error", "unavailable")));
  }

  private static Optional<Answer> refusal(Map<String, String> fields) {
    Map<String, List<String>> lists = new java.util.HashMap<>();
    fields.forEach((k, v) -> lists.put(k, List.of(v)));
    return GrpcMapServer.refusal(HttpHeaders.of(lists, (_, _) -> true));
  }
}
