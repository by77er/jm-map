package sharedmap.ui;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import sharedmap.upload.Notice;
import sharedmap.upload.Releases;

/** Lines in the chat that only this player sees. */
public final class Notices {
  private Notices() {}

  /** That a newer version is out, with a link to its page. May be called on any thread. */
  public static void newer(Releases.Newer newer) {
    Component link =
        Component.translatable("sharedmap.newer.get")
            .withStyle(
                Style.EMPTY
                    .withUnderlined(true)
                    .withColor(ChatFormatting.AQUA)
                    .withClickEvent(new ClickEvent.OpenUrl(newer.page())));
    say(
        Component.literal("Shared Map: ")
            .append(Component.translatable("sharedmap.newer", newer.version()))
            .withStyle(ChatFormatting.GRAY)
            .append(" ")
            .append(link));
  }

  /** May be called on any thread. */
  public static void show(Notice notice) {
    say(Component.literal("Shared Map: ").append(text(notice)).withStyle(ChatFormatting.GRAY));
  }

  private static void say(Component line) {
    Minecraft client = Minecraft.getInstance();
    client.execute(() -> {
      if (client.player != null) {
        client.gui.hud.getChat().addClientSystemMessage(line);
      }
    });
  }

  private static Component text(Notice notice) {
    return switch (notice) {
      case Notice.Sharing(String map) ->
          map.isEmpty()
              ? Component.translatable("sharedmap.told.sharing_unnamed")
              : Component.translatable("sharedmap.told.sharing", map);
      case Notice.Trouble.BAD_KEY -> Component.translatable("sharedmap.told.bad_key");
      case Notice.Trouble.OLD_MOD -> Component.translatable("sharedmap.told.old");
      case Notice.Trouble.FULL -> Component.translatable("sharedmap.told.full");
      case Notice.Trouble.SERVER_NOT_ACCEPTED ->
          Component.translatable("sharedmap.told.not_accepted");
    };
  }
}
