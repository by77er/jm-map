package sharedmap.game;

import sharedmap.format.Dimension;

/**
 * Against a real map server: its address in {@code -Dsharedmap.server}, and a key in the {@code
 * SHAREDMAP_TEST_KEY} variable, so that the key is on no command line.
 */
final class Live {
  private Live() {}

  static void run(Player player) {
    String key = System.getenv("SHAREDMAP_TEST_KEY");
    if (key == null) {
      throw new AssertionError("SHAREDMAP_TEST_KEY isn't set");
    }
    try (var server = player.server(false);
        var _ = server.connect()) {
      Player.LOG.info("world code {}", Player.mod().world().orElseThrow().hex());
      player.use(System.getProperty("sharedmap.server", ""), key);
      player.untilCollecting();
      player.until("the first chunks are sent", () -> Player.status().sentChunks() >= 100);
      server.runCommand("gamemode creative @a");
      server.runCommand("tp @a 0 202 0");
      player.game().waitTicks(100);
      server.runCommand("setblock 3 200 3 minecraft:diamond_block");
      untilSent(player, "the edit is sent");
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

  private static void untilSent(Player player, String what) {
    player.game().waitTicks(200);
    long before = Player.status().sentChunks();
    player.until(what, () -> Player.status().sentChunks() > before + 3);
  }
}
