package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Fluid;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.testkit.Samples;

class OutboxTest {
  private static final long NOW = 1_000_000;

  @TempDir private Path folder;

  private static Captured seen(int cx, int cz, int seed) {
    return new Captured(Samples.WORLD, Dimension.OVERWORLD, Samples.chunk(cx, cz, seed));
  }

  private static Batch next(Outbox o) throws IOException {
    return o.next(NOW, 64, _ -> true).orElseThrow();
  }

  private List<Path> files() throws IOException {
    try (Stream<Path> all = Files.walk(folder)) {
      return all.filter(f -> f.toString().endsWith(".smw")).sorted().toList();
    }
  }

  @Test
  void nothingIsWrittenWhileTheServerIsThere() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(seen(1, 1, 1), NOW);
      Batch b = next(o);
      assertEquals(List.of(Samples.chunk(1, 1, 1)), b.chunks());
      o.done(b);
      assertEquals(0, o.chunks());
      assertEquals(List.of(), files());
    }
    assertEquals(List.of(), files());
  }

  @Test
  void survivesARestart() throws IOException {
    try (var o = new Outbox(folder)) {
      for (int i = 0; i < 20; i++) {
        o.add(seen(i, 0, i), NOW);
      }
    }
    assertEquals(3, files().size());
    try (var o = new Outbox(folder)) {
      assertEquals(20, o.chunks());
      while (o.chunks() > 0) {
        for (Chunk c : next(o).chunks()) {
          assertEquals(Samples.chunk(c.cx(), 0, c.cx()), c);
        }
        o.done(next(o));
      }
      assertEquals(List.of(), files());
    }
  }

  private static Captured flat(int light) {
    var out = new Columns.Builder();
    for (int i = 0; i < Columns.COUNT; i++) {
      out.set(i, "minecraft:stone", 64, 64, "minecraft:plains", light, Fluid.NONE, 0);
    }
    var layer = new Layer(new Part.Surface(), out.build());
    return new Captured(Samples.WORLD, Dimension.OVERWORLD, new Chunk(2, 2, NOW, List.of(layer)));
  }

  @Test
  void aChunkSeenAgainWithItsLightIsSentAgain() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(flat(0), NOW);
      o.done(next(o));
      o.add(flat(0), NOW);
      assertEquals(0, o.chunks(), "the same dark one isn't");
      o.add(flat(12), NOW);
      assertEquals(1, o.chunks());
    }
  }

  @Test
  void whatWasKeptOnDiskGoesInFullUploads() throws IOException {
    try (var o = new Outbox(folder)) {
      for (int i = 0; i < 4; i++) {
        o.add(seen(i * 8, 0, i), NOW); // four files in one region
      }
      for (int i = 1; i <= 4; i++) {
        o.add(seen(i * 32, 0, i), NOW); // and four more regions
      }
      o.store();
      assertEquals(8, o.chunks());
      Batch b = next(o);
      assertEquals(7, b.chunks().size(), "from several files, but at most four regions");
      o.done(b);
      assertEquals(1, next(o).chunks().size());
    }
  }

  @Test
  void whatWasSentIsNotSentAgain() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(seen(1, 1, 1), NOW);
      o.done(next(o));
      o.add(seen(1, 1, 1), NOW);
      assertEquals(0, o.chunks());
      o.add(seen(1, 1, 2), NOW);
      o.add(seen(1, 1, 1), NOW);
      assertEquals(
          Samples.surface(1), next(o).chunks().getFirst().layers().getFirst(), "changed back");
      o.done(next(o));
    }
    try (var o = new Outbox(folder)) {
      o.add(seen(1, 1, 1), NOW);
      assertEquals(0, o.chunks(), "remembered after a restart");
      o.forgetSent();
      o.add(seen(1, 1, 1), NOW);
      assertEquals(1, o.chunks());
    }
  }

  @Test
  void theSameSeenAgainWhileSendingIsNotSentTwice() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(seen(1, 1, 1), NOW);
      Batch underWay = next(o);
      Chunk again = Samples.chunk(1, 1, 1);
      o.add(
          new Captured(
              Samples.WORLD,
              Dimension.OVERWORLD,
              new Chunk(1, 1, again.seenAt() + 1000, again.layers())),
          NOW + 1000);
      o.done(underWay);
      assertEquals(0, o.chunks());
    }
  }

  @Test
  void aChangeWhileSendingIsKept() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(seen(1, 1, 1), NOW);
      o.store();
      Batch underWay = next(o);
      o.add(seen(1, 1, 2), NOW);
      o.done(underWay);
      assertEquals(1, o.chunks());
      underWay = next(o);
      o.add(seen(1, 1, 3), NOW);
      o.store();
      o.done(underWay);
      assertEquals(Samples.surface(3), next(o).chunks().getFirst().layers().getFirst());
    }
  }

  @Test
  void damagedAndUnfinishedFilesAreSkipped() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(seen(0, 0, 1), NOW);
      o.add(seen(100, 0, 2), NOW);
      o.add(seen(200, 0, 3), NOW);
    }
    List<Path> files = files();
    byte[] flipped = Files.readAllBytes(files.get(0));
    flipped[flipped.length / 2] ^= 1;
    Files.write(files.get(0), flipped);
    byte[] cut = Files.readAllBytes(files.get(1));
    Files.write(files.get(1), java.util.Arrays.copyOf(cut, cut.length / 2));
    Path unfinished = files.get(2).resolveSibling("0.0.smw.tmp");
    Files.write(unfinished, new byte[10]);
    try (var o = new Outbox(folder)) {
      assertFalse(Files.exists(unfinished));
      assertEquals(1, next(o).chunks().size());
      o.done(next(o));
      assertTrue(o.next(NOW, 64, _ -> true).isEmpty());
      assertEquals(0, o.chunks());
    }
  }

  @Test
  void staysWithinItsLimitAndDropsTheOldest() throws IOException {
    long limit = 1024 * 1024;
    try (var o = new Outbox(folder)) {
      o.limitDisk(limit);
      for (int i = 0; i < 3000; i++) {
        o.add(seen(i, 0, i), NOW);
      }
      o.store();
      assertTrue(o.chunks() > 200 && o.chunks() < 1000, "kept " + o.chunks());
      assertTrue(o.diskBytes() <= limit);
      long real = 0;
      for (Path f : files()) {
        real += Files.size(f);
      }
      assertEquals(o.diskBytes(), real);
      int oldest = next(o).chunks().getFirst().cx();
      assertTrue(oldest >= 3000 - o.chunks() - 8, "the oldest is " + oldest);
    }
  }

  @Test
  void forgetsAfterThirtyDays() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(seen(0, 0, 1), NOW);
      o.add(seen(100, 0, 2), NOW);
    }
    Files.setLastModifiedTime(
        files().getFirst(), FileTime.from(Instant.now().minus(Duration.ofDays(31))));
    try (var o = new Outbox(folder)) {
      assertEquals(1, o.chunks());
    }
  }

  @Test
  void aSecondGameStaysInMemory() throws IOException {
    try (var first = new Outbox(folder);
        var second = new Outbox(folder)) {
      first.add(seen(0, 0, 1), NOW);
      first.store();
      for (int i = 0; i < 600; i++) {
        second.add(seen(i, 5, i), NOW);
      }
      assertEquals(512, second.chunks());
      assertEquals(1, files().size());
    }
  }

  @Test
  void clearLeavesNothing() throws IOException {
    try (var o = new Outbox(folder)) {
      o.add(seen(0, 0, 1), NOW);
      o.done(next(o));
      o.saveSent();
      o.add(seen(0, 0, 2), NOW);
      o.store();
      assertTrue(o.diskBytes() > 0);
      o.clear();
      assertEquals(0, o.diskBytes());
      assertEquals(0, o.chunks());
      assertEquals(List.of(), files());
    }
  }

  @Test
  void aBatchKeepsToOneWorldAndDimensionAndFourRegions() throws IOException {
    try (var o = new Outbox(folder)) {
      for (int i = 0; i < 10; i++) {
        o.add(seen(i * 32, 0, i), NOW);
      }
      Layer l = Samples.surface(1);
      var chunk = new Chunk(0, 0, 1, List.of(l));
      o.add(new Captured(Samples.OTHER_WORLD, Dimension.OVERWORLD, chunk), NOW);
      o.add(new Captured(Samples.WORLD, Dimension.END, chunk), NOW);
      assertEquals(4, next(o).chunks().size());
      Batch other = o.next(NOW, 64, Samples.OTHER_WORLD::equals).orElseThrow();
      assertEquals(new Batch(Samples.OTHER_WORLD, Dimension.OVERWORLD, List.of(chunk)), other);
      assertTrue(o.next(NOW - 1, 64, _ -> true).isEmpty(), "waits a moment first");
    }
  }
}
