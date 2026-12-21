package sharedmap.game;

import sharedmap.format.WorldCode;
import sharedmap.testkit.FakeMapServer;

/**
 * Quitting the game with land that is only in memory, and starting it again. That takes two runs in
 * the same game folder, so it is for running by hand: first {@code quitting}, then {@code
 * started_again}.
 */
final class Quitting {
  private Quitting() {}

  static void quit(Player player, FakeMapServer map) {
    try (var server = player.server(false);
        var _ = server.connect()) {
      map.accept(Player.mod().world().orElseThrow());
      player.use(map, FakeMapServer.KEY);
      player.until("chunks wait", () -> Player.status().waiting() > 50);
      map.goAway();
      Player.check(!Player.isStoredOnDisk(), "they are only in memory");
    }
    Player.LOG.info("ok: quit with {} waiting", Player.status().waiting());
  }

  static void startAgain(Player player, FakeMapServer map) {
    int waiting = Player.status().waiting();
    Player.check(waiting > 50, waiting + " chunks were kept from before");
    map.accept(WorldCode.ofServer("localhost", Player.PORT));
    player.use(map, FakeMapServer.KEY);
    player.until("they are sent", () -> map.chunks().size() == waiting);
    player.until("the disk is empty", () -> !Player.isStoredOnDisk());
  }
}
