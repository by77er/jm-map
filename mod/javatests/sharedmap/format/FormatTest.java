package sharedmap.format;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import sharedmap.testkit.Samples;

class FormatTest {
  private static byte[] raw(Layer l) {
    return new Body(Dimension.END, List.of(new Chunk(-1, 2, 5, List.of(l)))).unpacked();
  }

  @Test
  void whatGoesInComesOut() throws IOException {
    var r = new Random(1);
    for (int n = 0; n < 200; n++) {
      var layers =
          List.of(
              Samples.random(r, new Part.Surface(), r.nextDouble()),
              Samples.random(r, new Part.Cave(-4), 0.3),
              Samples.random(r, new Part.Cave(7), 1));
      var body =
          new Body(
              Dimension.NETHER,
              List.of(new Chunk(r.nextInt(), r.nextInt(), r.nextLong(1L << 50), layers)));
      assertEquals(body, Body.unpack(body.packed()));
    }
  }

  @Test
  void exactBytes() {
    var columns = new Columns.Builder();
    columns.set(17, "a:b", -2, -3, "c:d", 15, Fluid.NONE, 0);
    byte[] b = raw(new Layer(new Part.Surface(), columns.build()));
    byte[] end = "minecraft:the_end".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    assertArrayEquals(new byte[] {'S', 'M', 'C', '1', 0, 17}, Arrays.copyOf(b, 6));
    assertArrayEquals(end, Arrays.copyOfRange(b, 6, 23));
    byte[] chunk = {0, 1, -1, -1, -1, -1, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 5, 1, 0, 0};
    assertArrayEquals(chunk, Arrays.copyOfRange(b, 23, 44));
    byte[] present = new byte[32];
    present[2] = 2;
    assertArrayEquals(present, Arrays.copyOfRange(b, 44, 76));
    byte[] names = {0, 1, 0, 3, 'a', ':', 'b', 1, 0, 3, 'c', ':', 'd'};
    assertArrayEquals(names, Arrays.copyOfRange(b, 76, 89));
    byte[] column = {0, 0, -1, -2, -1, -3, 0, 15, 0, 0};
    assertArrayEquals(column, Arrays.copyOfRange(b, 89 + 170, 89 + 180));
    assertEquals(89 + 2560, b.length);
  }

  @Test
  void refusesDamage() {
    byte[] good = raw(Samples.random(new Random(2), new Part.Cave(3), 1));
    assertThrows(DamagedBodyException.class, () -> read(Arrays.copyOf(good, good.length + 1)));
    for (int n = 0; n < good.length; n += 7) {
      byte[] cut = Arrays.copyOf(good, n);
      assertThrows(DamagedBodyException.class, () -> read(cut), "cut to " + n);
    }
    int end = good.length;
    int[][] changes = {
      {0, 0},
      {end - 10, 127},
      {end - 8, 100},
      {end - 6, 1},
      {end - 4, 9},
      {end - 3, 16},
      {end - 2, 3}
    };
    for (int[] change : changes) {
      byte[] bad = good.clone();
      bad[change[0]] = (byte) change[1];
      assertThrows(DamagedBodyException.class, () -> read(bad), "byte " + change[0]);
    }
  }

  private static Body read(byte[] raw) throws IOException {
    return new BodyReader(raw).body();
  }

  @Test
  void newerSurfacesReplaceAndNewerCavesAdd() {
    var r = new Random(3);
    Layer cave = Samples.random(r, new Part.Cave(0), 0.5);
    Layer more = Samples.random(r, new Part.Cave(0), 0.5);
    var old = new Chunk(0, 0, 1, List.of(Samples.surface(1), cave));
    Chunk both = old.with(new Chunk(0, 0, 2, List.of(Samples.surface(2), more)));
    assertEquals(2, both.seenAt());
    assertEquals(Samples.surface(2), both.layers().getFirst());
    Columns joined = both.layers().getLast().columns();
    for (int i = 0; i < Columns.COUNT; i++) {
      Columns from = more.columns().present(i) ? more.columns() : cave.columns();
      assertEquals(from.hash(i), joined.hash(i));
    }
  }

  @Test
  void fingerprintsTellLayersApart() {
    assertEquals(Samples.surface(1).fingerprint(), Samples.surface(1).fingerprint());
    assertNotEquals(Samples.surface(1).fingerprint(), Samples.surface(2).fingerprint());
  }

  @Test
  void worldCodes() {
    // printf 'server:example.org:25565' | sha256sum
    assertEquals(
        "68f0064807d69626e631357d6b622a6d6248b9c374ebd18032c86f8bfc058867",
        WorldCode.ofServer("example.org", 25565).hex());
    assertEquals(
        "6ba80097f43d96e627689e6d1bef05a6fb14772a8dca93339718fa498d4405d2",
        WorldCode.ofRealm(123, 2).hex());
    assertThrows(IllegalArgumentException.class, () -> new WorldCode("abc"));
  }
}
