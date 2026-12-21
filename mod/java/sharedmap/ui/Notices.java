package sharedmap.ui;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import sharedmap.upload.Notice;

/** Lines in the chat that only this player sees. */
public final class Notices {
  private Notices() {}

  /** May be called on any thread. */
  public static void show(Notice notice) {
    Component line =
        Component.literal("Shared Map: ").append(text(notice)).withStyle(ChatFormatting.GRAY);
    Minecraft client = Minecraft.getInstance();
    client.execute(() -> {
      if (client.player != null) {
        client.gui.hud.getChat().addClientSystemMessage(line);
      }
    });
  }

  private static Component text(Notice notice) {
    return Component.translatable(
        switch (notice) {
          case BAD_KEY -> "sharedmap.told.bad_key";
          case OLD_MOD -> "sharedmap.told.old";
          case FULL -> "sharedmap.told.full";
          case WORLD_NOT_ACCEPTED -> "sharedmap.told.world";
        });
  }
}
