package sharedmap.game;

import java.util.List;
import java.util.Locale;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.testkit.FakeMapServer;

/** Only caves the player is connected to are ever sent. */
final class CavesOnly {
  private static final Dimension HERE = Dimension.OVERWORLD;

  private CavesOnly() {}

  static void run(Player player, FakeMapServer map) {
    var got = new Received(map);
    try (var server = player.server(true);
        var _ = server.connect()) {
      map.accept(Player.mod().world().orElseThrow());
      build(server);
      player.game().waitTicks(20);
      server.runCommand("tp @a 0 -30 0");
      player.use(map, FakeMapServer.KEY);
      player.until(
          "the room arrives, and the one behind the window",
          () -> got.inCaves(HERE, "gold_block") && got.inCaves(HERE, "iron_block"));
      for (int i = -3; i <= 3; i++) { // walk about, right up to the walls
        server.runCommand("tp @a " + i + ".5 -30 " + -i + ".5");
        player.game().waitTicks(45);
      }
      player.game().waitTicks(700);
      for (String hidden : List.of("emerald_block", "diamond_ore", "redstone_ore")) {
        Player.check(!got.anywhere(hidden), "a sealed cave with " + hidden + " was never sent");
      }
      checkFloor(got);

      server.runCommand("gamemode spectator @a");
      server.runCommand("tp @a 9 -29 0");
      player.game().waitTicks(800);
      Player.check(
          !got.anywhere("emerald_block"), "a spectator in a sealed cave sends nothing of it");
      server.runCommand("tp @a 0 -30 0");
      server.runCommand("gamemode survival @a");
      server.runCommand("setblock 5 -29 0 minecraft:air");
      player.until("it arrives once it's open", () -> got.inCaves(HERE, "emerald_block"));
      Player.check(
          !got.anywhere("diamond_ore") && !got.anywhere("redstone_ore"), "the others stay hidden");
      player.measured("in caves");
    }
  }

  /**
   * Rooms in solid stone. Only the gold one holds the player, and only a window leads out of it.
   */
  private static void build(TestDedicatedServerContext server) {
    server.runCommand("gamemode survival @a");
    server.runCommand("effect give @a minecraft:resistance infinite 4 true");
    server.runCommand("forceload add -48 -48 48 48");
    for (int y = -60; y < 0; y += 10) {
      server.runCommand("fill -28 " + y + " -28 28 " + (y + 9) + " 28 minecraft:stone");
    }
    room(server, "-4 %d -4 4 %d 4", -30, "gold_block");
    room(server, "6 %d -4 12 %d 4", -30, "emerald_block"); // one block of stone between
    room(server, "5 %d 5 9 %d 9", -26, "diamond_ore"); // touches only the first room's corner
    room(server, "-4 %d -4 4 %d 4", -36, "redstone_ore"); // under its floor
    server.runCommand("setblock -3 -31 0 minecraft:farmland"); // with a sealed hole below
    server.runCommand("setblock -3 -32 0 minecraft:air");
    room(server, "-12 %d -4 -6 %d 4", -30, "iron_block"); // behind a window
    server.runCommand("setblock -5 -29 0 minecraft:glass");
    server.runCommand("setblock 2 -30 2 minecraft:torch");
  }

  private static void room(TestDedicatedServerContext server, String area, int y, String floor) {
    server.runCommand("fill " + String.format(Locale.ROOT, area, y, y + 3) + " minecraft:air");
    server.runCommand(
        "fill " + String.format(Locale.ROOT, area, y - 1, y - 1) + " minecraft:" + floor);
  }

  private static void checkFloor(Received got) {
    int i = 2 * 16 + 2;
    Columns floor =
        got.in(HERE)
            .filter(c -> c.cx() == 0 && c.cz() == 0)
            .flatMap(c -> c.layers().stream())
            .filter(l -> l.part().equals(new Part.Cave(-2)))
            .map(Layer::columns)
            .filter(c -> c.present(i) && c.light(i) > 0)
            .findFirst()
            .orElseThrow();
    Player.check(floor.height(i) == -31 && floor.light(i) == 14, "floor height and torch light");
  }
}
