package sharedmap.game;

import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import sharedmap.format.WorldCode;
import sharedmap.testkit.FakeMapServer;
import sharedmap.upload.Link;
import sharedmap.upload.Standing;

/**
 * Joining servers with the map there and away, moving between two, and the switches. The one server
 * here has two addresses, which makes two servers of it for the mod.
 */
final class Servers {
  private static final String ONE = "localhost:" + Player.PORT;
  private static final String OTHER = "127.0.0.1:" + Player.PORT;

  private final Player player;
  private final FakeMapServer map;

  private Servers(Player player, FakeMapServer map) {
    this.player = player;
    this.map = map;
  }

  static void run(Player player, FakeMapServer map) {
    map.goAway();
    player.use(map, FakeMapServer.KEY);
    try (var _ = player.server(true)) {
      new Servers(player, map).run();
    }
  }

  private void run() {
    var one = WorldCode.ofServer("localhost", Player.PORT);
    var other = WorldCode.ofServer("127.0.0.1", Player.PORT);
    map.accept(one);

    join(ONE);
    player.until("the map is away", () -> Player.status().link() instanceof Link.Retrying);
    player.game().waitTicks(200);
    Player.check(
        !Player.isCollecting() && Player.status().waiting() == 0 && !Player.isStoredOnDisk(),
        "nothing is recorded on a first join without an answer");
    Basics.comeBack(map);
    player.untilCollecting();
    player.until("land arrives", () -> map.chunks().size() > 20);
    player.game().takeScreenshot("sharing");
    leave();

    map.goAway();
    join(ONE);
    player.untilCollecting();
    Player.LOG.info("ok: a server that was accepted before is recorded while the map is away");
    Basics.comeBack(map);
    leave();

    join(OTHER);
    player.untilNotAccepted();
    player.game().waitTicks(100);
    Player.check(!Player.isCollecting(), "the other server isn't recorded");
    player.game().takeScreenshot("not-accepted");
    map.accept(one, other);
    Player.mod().courier().askNow();
    player.untilCollecting();
    player.until("its land arrives", () -> from().equals(Set.of(one, other)));

    switches(other);
    leave();
    join(ONE);
    player.untilCollecting();
    Player.LOG.info("ok: the first server is still on");
    leave();
  }

  /** The switch in the settings, and the ones for all servers. */
  private void switches(WorldCode here) {
    player.game().waitTicks(200); // until the game's own message is off the screen
    player.game().setScreen(() -> Player.mod().settingsScreen(null));
    player.game().waitTicks(5);
    player.game().clickScreenButton("sharedmap.server.share");
    player.game().clickScreenButton("gui.done");
    player.until("switched off", () -> Player.status().standing() instanceof Standing.SwitchedOff);
    Player.check(!Player.isCollecting(), "and not recorded");
    Player.check(
        Player.status().settings().switchedOff().equals(Set.of(here)), "only this one is off");
    player.picture("switched-off");

    player.game().setScreen(() -> Player.mod().settingsScreen(null));
    player.game().waitTicks(5);
    player.game().clickScreenButton("sharedmap.servers");
    player.game().waitTicks(5);
    player.game().takeScreenshot("all-servers");
    player.game().clickScreenButton("gui.done");
    player.game().waitTicks(5);
    player.game().clickScreenButton("sharedmap.server.share");
    player.game().clickScreenButton("gui.done");
    player.untilCollecting();
  }

  private Set<WorldCode> from() {
    return map.chunks().stream().map(FakeMapServer.Got::world).collect(Collectors.toSet());
  }

  private void join(String address) {
    player
        .game()
        .runOnClient(c ->
            ConnectScreen.startConnecting(
                new TitleScreen(),
                c,
                ServerAddress.parseString(address),
                new ServerData("Test", address, ServerData.Type.OTHER),
                false,
                null));
    player.until("joined " + address, () -> Player.mod().world().isPresent());
    player.game().waitTicks(20);
  }

  private void leave() {
    player.game().runOnClient(c -> c.disconnectWithProgressScreen());
    player.game().waitTicks(20);
    player.game().runOnClient(c -> c.gui.setScreen(new TitleScreen()));
    player.until("left", () -> Player.mod().world().isEmpty());
  }
}
