package sharedmap.ui;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import sharedmap.SharedMapMod;

/** {@code /sharedmap}: the settings, for players without Mod Menu, and what's going on. */
public final class Commands {
  private static final int DONE = 1;
  private static final int NOTHING_DONE = 0;

  private Commands() {}

  public static void register(
      CommandDispatcher<FabricClientCommandSource> dispatcher, SharedMapMod mod) {
    dispatcher.register(
        ClientCommands.literal("sharedmap")
            .executes(c -> openSettings(c, mod))
            .then(ClientCommands.literal("status").executes(c -> showStatus(c, mod)))
            .then(ClientCommands.literal("world").executes(c -> copyWorld(c, mod))));
  }

  private static int openSettings(CommandContext<FabricClientCommandSource> c, SharedMapMod mod) {
    Minecraft client = c.getSource().getClient();
    // Later, because the chat closes itself after a command.
    client.execute(() -> client.gui.setScreen(mod.settingsScreen(null)));
    return DONE;
  }

  private static int showStatus(CommandContext<FabricClientCommandSource> c, SharedMapMod mod) {
    c.getSource().sendFeedback(StatusText.of(mod.courier().status()));
    return DONE;
  }

  private static int copyWorld(CommandContext<FabricClientCommandSource> c, SharedMapMod mod) {
    if (mod.world().isEmpty()) {
      c.getSource().sendError(Component.translatable("sharedmap.world.none"));
      return NOTHING_DONE;
    }
    c.getSource().getClient().keyboardHandler.setClipboard(mod.world().get().hex());
    c.getSource().sendFeedback(Component.translatable("sharedmap.world.copied"));
    return DONE;
  }
}
