package sharedmap.game;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import sharedmap.testkit.FakeMapServer;

/** The mod in the real game, joined to a real server. {@code -Dsharedmap.scenario} picks one. */
public final class GameTests implements FabricClientGameTest {
  private static final Map<String, BiConsumer<Player, FakeMapServer>> SCENARIOS =
      Map.of(
          "quitting", Quitting::quit,
          "started_again", Quitting::startAgain,
          "basics", Basics::run,
          "caves", CavesOnly::run,
          "worlds", Worlds::run,
          "leaving", Leaving::run,
          "together", Together::run,
          "reference", Reference::run,
          "refusals", (player, _) -> EveryRefusal.run(player),
          "live", (player, _) -> Live.run(player));

  @Override
  public void runTest(ClientGameTestContext context) {
    String name = System.getProperty("sharedmap.scenario", "basics");
    try (var map = new FakeMapServer()) {
      map.accept();
      Objects.requireNonNull(SCENARIOS.get(name), name).accept(new Player(context), map);
      Player.check(map.problems().equals(List.of()), "every upload was valid " + map.problems());
      Player.LOG.info("PASSED {}", name);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
