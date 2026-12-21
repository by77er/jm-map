package sharedmap;

import com.mojang.realmsclient.dto.RealmsServer;
import java.util.Locale;
import java.util.Optional;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import sharedmap.format.WorldCode;

/**
 * Which world the player is in, in a form that every friend's game works out the same way. The game
 * doesn't tell clients anything about the seed, so it is the Realm and its slot, or the server's
 * address.
 */
final class CurrentWorld {
  /** Set on whichever thread connects to a Realm, before the game joins it. */
  private volatile Optional<WorldCode> realm = Optional.empty();

  /** A Realm that is showing a minigame isn't showing its world. */
  void joiningRealm(RealmsServer server) {
    realm =
        server.isMinigameActive()
            ? Optional.empty()
            : Optional.of(WorldCode.ofRealm(server.id, server.activeSlot));
  }

  /** Empty in single-player and in someone's LAN world too: nothing is ever recorded there. */
  Optional<WorldCode> code(Minecraft client) {
    ServerData server = client.getCurrentServer();
    if (client.isLocalServer() || server == null || server.isLan()) {
      return Optional.empty();
    }
    return server.isRealm() ? realm : Optional.of(ofAddress(server.ip));
  }

  private static WorldCode ofAddress(String typed) {
    ServerAddress a = ServerAddress.parseString(typed);
    return WorldCode.ofServer(a.getHost().toLowerCase(Locale.ROOT), a.getPort());
  }
}
