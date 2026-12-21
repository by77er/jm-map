package sharedmap.game;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import sharedmap.format.Dimension;

/**
 * A little of everything to a map server that is already running. It is the address in {@code
 * SHAREDMAP_SERVER}, and {@code SHAREDMAP_KEY_FILE} names a file with a key, so that the key itself
 * is nowhere else.
 */
final class Live {
  private Live() {}

  static void run(Player player) {
    String key = key(System.getenv("SHAREDMAP_KEY_FILE"));
    try (var server = player.server(false);
        var _ = server.connect()) {
      Player.LOG.info("world code {}", Player.mod().world().orElseThrow().hex());
      player.use(System.getenv("SHAREDMAP_SERVER"), key);
      player.untilCollecting();
      player.until("the first chunks are sent", () -> Player.status().sentChunks() >= 100);
      server.runCommand("gamemode creative @a");
      server.runCommand("tp @a 0 202 0");
      player.game().waitTicks(100);
      server.runCommand("setblock 3 200 3 minecraft:diamond_block");
      untilSent(player, "the edit is sent");
      server.runCommand("fill -5 20 -5 5 24 5 minecraft:air");
      server.runCommand("fill -5 19 -5 5 19 5 minecraft:gold_block");
      server.runCommand("tp @a 0 21 0");
      untilSent(player, "a cave is sent");
      player.go(server, Dimension.NETHER, 60);
      player.game().waitTicks(40);
      server.runCommand("execute in minecraft:the_nether run fill -5 60 -5 5 64 5 minecraft:air");
      server.runCommand(
          "execute in minecraft:the_nether run fill -5 59 -5 5 59 5 minecraft:gold_block");
      untilSent(player, "the Nether is sent");
      player.picture("live");
      Player.LOG.info("{}", Player.status());
    }
  }

  private static String key(String file) {
    try {
      return Files.readString(Path.of(file)).strip();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void untilSent(Player player, String what) {
    player.game().waitTicks(200);
    long before = Player.status().sentChunks();
    player.until(what, () -> Player.status().sentChunks() > before + 3);
  }
}
