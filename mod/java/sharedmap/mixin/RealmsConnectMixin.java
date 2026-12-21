package sharedmap.mixin;

import com.mojang.realmsclient.dto.RealmsServer;
import net.minecraft.client.multiplayer.resolver.ServerAddress;
import net.minecraft.realms.RealmsConnect;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import sharedmap.SharedMapMod;

/** The only place where the game says which Realm it is joining. Its address changes each time. */
// Mixin calls the method, and needs all of its parameters.
@SuppressWarnings({"UnusedMethod", "UnusedVariable"})
@Mixin(RealmsConnect.class)
abstract class RealmsConnectMixin {
  @Inject(method = "connect", at = @At("HEAD"))
  private void sharedmap$joining(RealmsServer server, ServerAddress address, CallbackInfo info) {
    SharedMapMod.started().ifPresent(mod -> mod.joiningRealm(server));
  }
}
