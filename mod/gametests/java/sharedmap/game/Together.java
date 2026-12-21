package sharedmap.game;

import com.terraformersmc.modmenu.api.ModMenuApi;
import java.util.List;
import net.fabricmc.loader.api.FabricLoader;
import sharedmap.testkit.FakeMapServer;

/** Beside JourneyMap, Sodium, Iris and Mod Menu. */
final class Together {
  private Together() {}

  static void run(Player player, FakeMapServer map) {
    for (String mod : List.of("journeymap", "sodium", "iris", "modmenu")) {
      Player.check(FabricLoader.getInstance().isModLoaded(mod), mod + " is here");
    }
    var got = new Received(map);
    try (var server = player.server(false);
        var _ = server.connect()) {
      map.accept(Player.mod().world().orElseThrow());
      player.use(map, FakeMapServer.KEY);
      player.until("the surface arrives", () -> got.count() > 60 && player.allArrived(got));
      CompareLand.check(server, got);
      server.runCommand("gamemode spectator @a");
      Meter.GAME_THREAD.reset();
      for (int i = 0; i < 20; i++) {
        server.runCommand("tp @a " + i * 100 + " 150 0");
        player.game().waitTicks(20);
      }
      player.measured("travelling with the other mods");
      player.game().takeScreenshot("together");
      player.game().setScreen(() -> hook().getModConfigScreenFactory().create(null));
      player.game().waitTicks(5);
      player.game().clickScreenButton("sharedmap.test");
      player.game().waitTicks(40);
      player.game().takeScreenshot("from-mod-menu");
    }
  }

  private static ModMenuApi hook() {
    return FabricLoader.getInstance().getEntrypoints("modmenu", ModMenuApi.class).stream()
        .filter(h -> h.getClass().getName().startsWith("sharedmap"))
        .findFirst()
        .orElseThrow();
  }
}
