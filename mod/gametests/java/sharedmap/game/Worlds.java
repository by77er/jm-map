package sharedmap.game;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Layer;
import sharedmap.format.WorldCode;
import sharedmap.testkit.FakeMapServer;

/** The Nether, the End, dying, and travelling fast. */
final class Worlds {
  private Worlds() {}

  static void run(Player player, FakeMapServer map) {
    var got = new Received(map);
    try (var server = player.server(false);
        var _ = server.connect()) {
      Optional<WorldCode> code = Player.mod().world();
      map.accept(code.orElseThrow());
      player.use(map, FakeMapServer.KEY);
      player.until("the overworld arrives", () -> got.count() > 60);
      server.runCommand("gamemode creative @a"); // the spot in the Nether can be in lava
      player.go(server, Dimension.NETHER, 60);
      player.game().waitTicks(40);
      inNether(server, "fill -5 60 -5 5 64 5 minecraft:air");
      inNether(server, "fill -5 59 -5 5 59 5 minecraft:gold_block");
      player.until("the Nether arrives", () -> got.inCaves(Dimension.NETHER, "gold_block"));
      Player.check(Player.mod().world().equals(code), "the same world code in the Nether");
      player.go(server, Dimension.END, 90);
      player.until("the End arrives", () -> got.in(Dimension.END).findAny().isPresent());
      server.runCommand("kill @a");
      player.game().waitTicks(20);
      player.game().runOnClient(c -> Objects.requireNonNull(c.player).respawn());
      player.game().waitTicks(40);
      Player.check(Player.mod().world().equals(code), "the same world code after dying");
      Player.check(
          got.layers(Dimension.NETHER).noneMatch(Received::isSurface),
          "only cave floors from the Nether");
      Player.check(
          got.layers(Dimension.END).allMatch(Received::isSurface), "only the surface of the End");
      sizes(got);
      travel(player, server, got);
      awayFromTheMap(player, server, map, got);
      memory(got);
    }
  }

  private static void inNether(TestDedicatedServerContext server, String command) {
    server.runCommand("execute in minecraft:the_nether run " + command);
  }

  private static void sizes(Received got) {
    for (Dimension d : Dimension.values()) {
      List<Chunk> chunks = got.in(d).limit(Body.MOST_CHUNKS).toList();
      int bytes = new Body(d, chunks).packed().length;
      Player.LOG.info(
          "MEASURED upload of {} chunks of {}: {} bytes, {} each",
          chunks.size(),
          d,
          bytes,
          bytes / chunks.size());
    }
  }

  /** About three times as fast as an elytra. */
  private static void travel(Player player, TestDedicatedServerContext server, Received got) {
    // Glowstone high up along part of the way, so that its light is in every tile there.
    server.runCommand("forceload add 1000 -7 2000 7");
    player.game().waitTicks(600); // for the server to make them
    server.runCommand("fill 1000 250 -7 2000 250 7 minecraft:glowstone");
    player.game().waitTicks(200); // for the server to spread its light
    int litThere =
        server.computeOnServer(s -> {
          var o = s.overworld();
          int lit = 0;
          for (int x = 1000; x <= 2000; x += 10) {
            if (o.getBrightness(
                    net.minecraft.world.level.LightLayer.BLOCK,
                    new net.minecraft.core.BlockPos(x, 251, 0))
                > 0) {
              lit++;
            }
          }
          return lit;
        });
    Player.check(litThere == 101, "the server lights the glowstone");
    server.runCommand("forceload remove all");
    server.runCommand("gamemode spectator @a");
    player.go(server, Dimension.OVERWORLD, 150);
    player.game().waitTicks(100);
    // Straight into the middle of the glowstone, so that a whole view of chunks comes at once
    server.runCommand("tp @a 1500 150 0");
    player.game().waitTicks(200);
    int before = got.count();
    Meter.GAME_THREAD.reset();
    for (int i = 0; i < 40; i++) {
      server.runCommand("tp @a " + i * 100 + " 150 0");
      player.game().waitTicks(20);
    }
    player.measured("travelling fast");
    player.until("the last place arrives", () -> player.allArrived(got));
    Player.LOG.info("MEASURED {} chunks arrived from the journey", got.count() - before);
    CompareLand.check(server, got);
    glowstoneIsLit(got);
  }

  /**
   * Every copy sent of the tiles under the glowstone has its light. A copy made before the game put
   * a chunk's light in place would be dark.
   */
  private static void glowstoneIsLit(Received got) {
    int lit = 0;
    int dark = 0;
    for (Chunk c : got.in(Dimension.OVERWORLD).toList()) {
      for (Layer l : c.layers()) {
        if (!Received.isSurface(l)) {
          continue;
        }
        for (int i = 0; i < Columns.COUNT; i++) {
          int x = c.cx() * 16 + (i & 15);
          int z = c.cz() * 16 + (i >> 4);
          if (x >= 1000
              && x <= 2000
              && Math.abs(z) <= 7
              && l.columns().block(i).equals("minecraft:glowstone")) {
            if (l.columns().light(i) > 0) {
              lit++;
            } else {
              dark++;
            }
          }
        }
      }
    }
    Player.LOG.info("MEASURED {} glowstone tiles sent lit, {} dark", lit, dark);
    Player.check(lit > 5000 && dark == 0, "lit places are sent lit");
  }

  /** Where the time went while what waited was sent. */
  private static void timeline(List<FakeMapServer.Call> calls) {
    if (calls.isEmpty()) {
      return;
    }
    long first = calls.getFirst().at();
    long last = calls.getLast().at();
    long answering = calls.stream().mapToLong(FakeMapServer.Call::took).sum();
    var kinds =
        calls.stream()
            .collect(
                java.util.stream.Collectors.groupingBy(
                    FakeMapServer.Call::path,
                    java.util.TreeMap::new,
                    java.util.stream.Collectors.counting()));
    Player.LOG.info(
        "MEASURED sending what waited: {} requests {} in {} ms, {} ms of it answering",
        calls.size(),
        kinds,
        last - first,
        answering);
    var line = new StringBuilder();
    long before = first;
    for (var c : calls.subList(0, Math.min(60, calls.size()))) {
      line.append(String.format(" +%d %s/%d/%dms", c.at() - before, c.path(), c.bytes(), c.took()));
      before = c.at();
    }
    Player.LOG.info("MEASURED timeline:{}", line);
  }

  /** As above with the map server away, so that everything goes to disk. */
  private static void awayFromTheMap(
      Player player, TestDedicatedServerContext server, FakeMapServer map, Received got) {
    map.goAway();
    Meter.GAME_THREAD.reset();
    for (int i = 0; i < 40; i++) {
      server.runCommand("tp @a " + i * 100 + " 150 2000");
      player.game().waitTicks(20);
    }
    player.measured("travelling with the map server away");
    player.until("it is on disk", Player::isStoredOnDisk);
    player.game().waitTicks(600);
    Player.LOG.info(
        "MEASURED {} chunks waiting, {} bytes on disk",
        Player.status().waiting(),
        Player.status().diskBytes());
    int from = map.calls().size();
    Basics.comeBack(map);
    Player.mod().courier().askNow();
    try {
      player.until("the last place arrives", () -> player.allArrived(got));
      player.until(
          "everything that waited is sent",
          () -> Player.status().waiting() == 0 && !Player.isStoredOnDisk());
    } finally {
      timeline(map.calls().subList(from, map.calls().size()));
    }
  }

  /**
   * What chunks take in memory: many times the same ones, so that the game's own use is lost in it.
   */
  private static void memory(Received got) {
    List<Chunk> some = got.in(Dimension.OVERWORLD).limit(Body.MOST_CHUNKS).toList();
    byte[] packed = new Body(Dimension.OVERWORLD, some).packed();
    long before = heap();
    List<Body> copies =
        IntStream.range(0, 100)
            .mapToObj(_ -> {
              try {
                return Body.unpack(packed);
              } catch (IOException e) {
                throw new AssertionError(e);
              }
            })
            .toList();
    long after = heap();
    Player.LOG.info(
        "MEASURED a chunk takes {} bytes in memory",
        (after - before) / (copies.size() * (long) some.size()));
  }

  private static long heap() {
    System.gc();
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }
}
