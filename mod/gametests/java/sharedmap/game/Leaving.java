package sharedmap.game;

import com.mojang.realmsclient.dto.RealmsServer;
import java.util.Objects;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.realms.RealmsConnect;
import sharedmap.format.WorldCode;
import sharedmap.testkit.FakeMapServer;

/** Joining a Realm, leaving it with chunks unsent, and playing alone after that. */
final class Leaving {
  private Leaving() {}

  static void run(Player player, FakeMapServer map) {
    var realm = WorldCode.ofRealm(123, 2);
    map.accept(realm);
    player.use(map, FakeMapServer.KEY);
    try (var _ = player.server(true)) {
      joinRealm(player);
      player.until("joined through Realms", () -> Player.mod().world().isPresent());
      Player.check(
          Player.mod().world().orElseThrow().equals(realm), "the Realm and its slot are the code");
      player.untilCollecting();
      map.goAway(); // so that nothing gets sent from here
      player.until("chunks wait", () -> Player.status().waiting() > 20);
      player.game().runOnClient(c -> c.disconnectWithProgressScreen());
      player.game().waitTicks(20);
      player.game().runOnClient(c -> c.gui.setScreen(new TitleScreen()));
    }
    Player.check(Player.mod().world().isEmpty(), "left the Realm");
    player.until("they are on disk", Player::isStoredOnDisk);
    int waiting = Player.status().waiting();
    int sent = map.chunks().size();
    try (var _ = player.game().worldBuilder().create()) {
      player.game().waitTicks(200);
      Player.check(
          Player.mod().world().isEmpty() && !Player.isCollecting(), "playing alone isn't recorded");
      Player.check(Player.status().waiting() == waiting, "and adds nothing to what waits");
      player.picture("playing-alone");
      Basics.comeBack(map);
      player.until("what waited is sent", () -> Player.status().waiting() == 0);
    }
    Player.check(
        map.chunks().size() == sent + waiting
            && map.chunks().stream().allMatch(g -> g.world().equals(realm)),
        "only the Realm's own land was sent");
  }

  /** The game's own Realms connection, with a made-up Realm, pointed at the server here. */
  private static void joinRealm(Player player) {
    player
        .game()
        .runOnClient(c -> {
          var realm = new RealmsServer();
          realm.id = 123;
          realm.activeSlot = 2;
          realm.name = "Test Realm";
          realm.worldType = RealmsServer.WorldType.NORMAL;
          new RealmsConnect(Objects.requireNonNull(c.gui.screen()))
              .connect(realm, ServerAddress.parseString("127.0.0.1:" + Player.PORT));
        });
  }
}
