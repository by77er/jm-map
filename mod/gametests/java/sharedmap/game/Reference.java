package sharedmap.game;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.testkit.FakeMapServer;

/**
 * Has JourneyMap and this mod record the same made-up land, so that the map's own drawing can be
 * compared with JourneyMap's. Both results end up in the test's outputs.
 */
public final class Reference implements PreLaunchEntrypoint {
  private static final int VIEW = 96;
  private static final int CAVE_TICKS = 1200;

  /** Before JourneyMap starts: gives it the settings to draw with. */
  @Override
  public void onPreLaunch() {
    String settings = System.getenv("JOURNEYMAP_SETTINGS");
    if (settings != null) {
      copy(Path.of(settings), game("journeymap/config/6.0"));
    }
  }

  static void run(Player player, FakeMapServer map) {
    try (var server = player.server(true)) {
      server.runCommand("tick freeze");
      server.runCommand("time set noon");
      server
          .computeOnServer(s -> {
            var land = new ReferenceLand(s.overworld());
            land.build();
            return land.commands();
          })
          .forEach(server::runCommand);
      player.game().waitTicks(400); // for the server to work out the light
      try (var _ = server.connect()) {
        map.accept(Player.mod().world().orElseThrow());
        player.use(map, FakeMapServer.KEY);
        look(player, server);
      }
    }
    player.game().waitTicks(200);
    var out = Path.of(System.getenv("TEST_UNDECLARED_OUTPUTS_DIR"));
    copy(game("journeymap/data"), out.resolve("journeymap"));
    write(new Received(map).in(Dimension.OVERWORLD).toList(), out.resolve("uploads"));
  }

  private static void look(Player player, TestDedicatedServerContext server) {
    server.runCommand("gamemode creative @a");
    server.runCommand("effect give @a minecraft:night_vision infinite 0 true");
    for (int x = ReferenceLand.WEST + 64; x < ReferenceLand.EAST; x += VIEW) {
      for (int z = ReferenceLand.NORTH + 64; z < ReferenceLand.SOUTH; z += VIEW) {
        stop(player, server, x, z);
      }
    }
    // JourneyMap is still starting up at the first one.
    stop(player, server, ReferenceLand.WEST + 64, ReferenceLand.NORTH + 64);
    server.runCommand(
        "tp @a "
            + ReferenceLand.CAVE.getX()
            + " "
            + ReferenceLand.CAVE.getY()
            + " "
            + ReferenceLand.CAVE.getZ());
    player.game().waitTicks(CAVE_TICKS);
    player.game().takeScreenshot("in-the-cave");
    player.until("all is sent", () -> Player.status().waiting() == 0);
  }

  private static void stop(Player player, TestDedicatedServerContext server, int x, int z) {
    server.runCommand("setblock " + x + " 60 " + z + " minecraft:barrier");
    server.runCommand("tp @a " + x + " 61 " + z);
    player.game().waitTicks(200);
    touch(server, x, z, Blocks.STRUCTURE_VOID);
    player.game().waitTicks(60);
    touch(server, x, z, Blocks.AIR);
    player.game().waitTicks(300);
    server.runCommand("setblock " + x + " 60 " + z + " minecraft:air");
  }

  /**
   * Changes a block above each chunk. JourneyMap draws a chunk as soon as it arrives, which can be
   * before its light does, and this makes it draw it again.
   */
  private static void touch(TestDedicatedServerContext server, int x, int z, Block block) {
    server.runOnServer(s -> {
      for (int i = 0; i < 17 * 17; i++) {
        var at = new BlockPos(x + (i % 17 - 8) * 16, 40, z + (i / 17 - 8) * 16);
        s.overworld().setBlock(at, block.defaultBlockState(), Block.UPDATE_CLIENTS);
      }
    });
  }

  private static Path game(String folder) {
    return FabricLoader.getInstance().getGameDir().resolve(folder);
  }

  /** In the order they came, so that later ones go over earlier ones. */
  private static void write(List<Chunk> chunks, Path to) {
    try {
      Files.createDirectories(to);
      for (int i = 0; i < chunks.size(); i += Body.MOST_CHUNKS) {
        List<Chunk> some = chunks.subList(i, Math.min(chunks.size(), i + Body.MOST_CHUNKS));
        Path file = to.resolve(String.format("%03d.smc.gz", i / Body.MOST_CHUNKS));
        Files.write(file, new Body(Dimension.OVERWORLD, some).packed());
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void copy(Path from, Path to) {
    try (Stream<Path> all = Files.walk(from)) {
      for (Path p : all.toList()) {
        Path there = to.resolve(from.relativize(p).toString());
        if (Files.isDirectory(p)) {
          Files.createDirectories(there);
        } else {
          Files.copy(p, there);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
