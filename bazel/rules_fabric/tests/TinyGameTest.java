package tiny;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;

/** Checks in a real game that the mod's event and mixin both work. */
public final class TinyGameTest implements FabricClientGameTest {
  @Override
  public void runTest(ClientGameTestContext game) {
    game.waitTicks(10);
    if (Tiny.ticks < 5) throw new AssertionError("the tick event didn't arrive");
    if (!"applied".equals(System.getProperty("tiny.mixin"))) throw new AssertionError("the mixin wasn't applied");
  }
}
