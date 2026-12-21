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
import sharedmap.format.Dimension;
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
    server.runCommand("gamemode spectator @a");
    player.go(server, Dimension.OVERWORLD, 150);
    player.game().waitTicks(100);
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
    Basics.comeBack(map);
    Player.mod().courier().askNow();
    player.until("the last place arrives", () -> player.allArrived(got));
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
