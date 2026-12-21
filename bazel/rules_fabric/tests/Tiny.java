package tiny;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;

/** The smallest mod worth testing: an entry point, a Fabric event, a game class and a mixin. */
public final class Tiny implements ClientModInitializer {
  static volatile int ticks;

  @Override
  public void onInitializeClient() {
    ClientTickEvents.END_CLIENT_TICK.register(Tiny::tick);
  }

  private static void tick(Minecraft game) {
    ticks++;
  }
}
