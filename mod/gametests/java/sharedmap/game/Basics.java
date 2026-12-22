package sharedmap.game;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import java.util.stream.IntStream;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.testkit.FakeMapServer;
import sharedmap.upload.Link;

/** No key, a wrong key, an unknown world, edits, and a server that goes away and comes back. */
final class Basics {
  private Basics() {}

  static void run(Player player, FakeMapServer map) {
    System.setProperty("sharedmap.releases", map.address() + "/releases");
    var got = new Received(map);
    player.use(map, "");
    try (var server = player.server(false);
        var me = server.connect()) {
      me.waitForChunksDownload();
      player.until(
          "a newer version is found",
          () -> Player.mod().newer().map(n -> n.version().equals("99.0.0")).orElse(false));
      player.game().waitTicks(20);
      player.game().takeScreenshot("newer-version");
      player.game().waitTicks(60);
      Player.check(map.requests() == 0 && !Player.isCollecting(), "nothing happens without a key");
      player.picture("no-key");

      player.use(map, FakeMapServer.KEY.replace('A', 'B'));
      player.untilStopped(Link.Reason.BAD_KEY);
      player.picture("wrong-key");

      player.use(map, FakeMapServer.KEY);
      player.untilNotAccepted();
      player.game().waitTicks(100);
      Player.check(
          !Player.isCollecting() && Player.status().waiting() == 0 && got.count() == 0,
          "a server the map does not accept is not recorded");
      player.game().takeScreenshot("told-in-chat");

      map.accept(Player.mod().world().orElseThrow());
      Player.mod().courier().askNow();
      Meter.GAME_THREAD.reset();
      player.until("the surface arrives", () -> got.count() > 60 && player.allArrived(got));
      player.measured("while the first chunks are recorded");
      CompareLand.check(server, got);
      Player.check(!Player.isStoredOnDisk(), "nothing was written to disk");
      edits(player, server, map, got);
      death(player, server, map);
    }
    player.game().waitTicks(20);
    Player.check(!Player.isCollecting(), "nothing is recorded after leaving");
  }

  private static void edits(
      Player player, TestDedicatedServerContext server, FakeMapServer map, Received got) {
    server.runCommand("gamemode creative @a");
    server.runCommand("tp @a 0 202 0");
    player.until("the player's own chunk arrives", () -> !got.surfacesOf(0, 0).isEmpty());
    player.picture("connected");

    server.runCommand("setblock 3 200 3 minecraft:diamond_block");
    player.until("a new block arrives", () -> got.onTop(3, 200, 3, "diamond_block"));
    server.runCommand("fill 3 40 3 3 41 3 minecraft:gold_block");
    player.game().waitTicks(800);
    CompareLand.checkAllChanged(got.surfacesOf(0, 0));

    map.goAway();
    server.runCommand("setblock 3 201 3 minecraft:emerald_block");
    player.until("it is kept while the map is away", Player::isStoredOnDisk);
    player.picture("server-away");
    comeBack(map);
    player.until("it arrives later", () -> got.onTop(3, 201, 3, "emerald_block"));
    player.until("the disk is empty again", () -> !Player.isStoredOnDisk());

    // A block that a piston is moving looks like nothing, so the tile shows what is under it
    server.runCommand("setblock 5 201 5 minecraft:lapis_block");
    server.runCommand("setblock 5 202 5 minecraft:moving_piston");
    player.until("a moving block is seen through", () -> got.onTop(5, 201, 5, "lapis_block"));
    Player.check(
        got.in(Dimension.OVERWORLD)
            .flatMap(c -> c.layers().stream())
            .noneMatch(l ->
                IntStream.range(0, Columns.COUNT)
                    .anyMatch(i ->
                        l.columns().present(i)
                            && l.columns().block(i).equals("minecraft:moving_piston"))),
        "no moving block is sent");
  }

  /** The first position after a respawn says that the player died, and only that one. */
  private static void death(Player player, TestDedicatedServerContext server, FakeMapServer map) {
    player.until("the marker is on the map", () -> !map.positions().isEmpty());
    Player.check(map.positions().stream().noneMatch(p -> p.contains("died")), "nobody died yet");
    server.runCommand("kill @a");
    player.until(
        "the player is dead",
        () -> player.game().computeOnClient(c -> c.player != null && c.player.isDeadOrDying()));
    player.game().waitTicks(60);
    player.game().runOnClient(c -> Objects.requireNonNull(c.player).respawn());
    player.until(
        "the map hears of it",
        () -> map.positions().stream().anyMatch(p -> p.contains("\"died\":true")));
    player.game().waitTicks(300);
    Player.check(
        map.positions().stream().filter(p -> p.contains("died")).count() == 1, "only once");
  }

  static void comeBack(FakeMapServer map) {
    try {
      map.comeBack();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
