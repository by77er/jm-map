package sharedmap.game;

import com.mojang.blaze3d.platform.InputConstants;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.events.ContainerEventHandler;
import net.minecraft.client.gui.screens.ConnectScreen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.contents.TranslatableContents;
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
    player.until("my marker is on the map", () -> !map.positions().isEmpty());
    Player.check(
        map.positions().getLast().contains("\"dimension\":\"minecraft:overworld\""), "where I am");
    player.picture("settings");
    player.game().takeScreenshot("sharing");
    leave();
    player.until("and it goes when I leave", () -> map.positions().getLast().equals("DELETE"));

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

  /** The switch in the settings. */
  private void switches(WorldCode here) {
    player.game().waitTicks(200); // until the game's own message is off the screen
    player.game().setScreen(() -> Player.mod().settingsScreen(null));
    player.game().waitTicks(5);
    press("sharedmap.server.share");
    player.game().clickScreenButton("gui.done");
    player.until("switched off", () -> Player.status().standing() instanceof Standing.SwitchedOff);
    Player.check(!Player.isCollecting(), "and not recorded");
    Player.check(
        Player.status().settings().switchedOff().equals(Set.of(here)), "only this one is off");
    player.picture("switched-off");

    player.game().setScreen(() -> Player.mod().settingsScreen(null));
    player.game().waitTicks(5);
    press("sharedmap.server.share");
    player.game().clickScreenButton("gui.done");
    player.untilCollecting();
  }

  /** Presses a button anywhere on the screen, also in its scrolling list. */
  private void press(String key) {
    player
        .game()
        .runOnClient(c -> {
          var screen = Objects.requireNonNull(c.gui.screen());
          var button =
              buttons(screen)
                  .filter(b ->
                      (b.getMessage().getContents() instanceof TranslatableContents t
                              && t.getKey().equals(key))
                          || b.getMessage().getString().startsWith(I18n.get(key)))
                  .findFirst()
                  .orElseThrow(() -> new AssertionError("no button " + key));
          button.onPress(new KeyEvent(InputConstants.KEY_RETURN, 0, 0, false));
        });
    player.game().waitTick();
  }

  private static Stream<AbstractButton> buttons(ContainerEventHandler parent) {
    return parent.children().stream()
        .flatMap(child -> {
          if (child instanceof AbstractButton b) {
            return Stream.of(b);
          }
          return child instanceof ContainerEventHandler inner ? buttons(inner) : Stream.empty();
        });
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
