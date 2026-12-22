package sharedmap.ui;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import org.jspecify.annotations.Nullable;
import sharedmap.upload.Courier;
import sharedmap.upload.SignIn;

/**
 * Asks the map for a sign-in link, then shows the game's "open this link?" screen. The link is
 * shown there only, never in chat, since the game writes chat to its log.
 */
final class SignInFlow {
  private SignInFlow() {}

  /**
   * @param back the screen to go back to, or null for the game
   * @param say where to tell the player why there is no link
   */
  static void start(
      Minecraft client,
      @Nullable Screen back,
      Courier courier,
      java.util.function.Consumer<Component> say) {
    var _ =
        courier
            .signIn()
            .thenAccept(answer ->
                client.execute(() -> {
                  switch (answer) {
                    case SignIn.Ready(var link) ->
                        client.gui.setScreen(
                            new ConfirmLinkScreen(
                                yes -> {
                                  if (yes && !Browser.open(link)) {
                                    say.accept(Component.translatable("sharedmap.browser_failed"));
                                  }
                                  client.gui.setScreen(back);
                                },
                                link,
                                true));
                    case SignIn.Unavailable(var why) ->
                        say.accept(
                            Component.translatable(
                                "sharedmap.sign_in."
                                    + why.name().toLowerCase(java.util.Locale.ROOT)));
                  }
                }));
  }
}
