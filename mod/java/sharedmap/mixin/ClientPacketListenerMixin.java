package sharedmap.mixin;

import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import sharedmap.SharedMapMod;

/**
 * Fabric has no event for light arriving on the client. It comes after its chunk, and again when
 * the server changes it; either way the chunk is worth looking at once more.
 */
// Mixin calls the method, and needs all of its parameters.
@SuppressWarnings({"UnusedMethod", "UnusedVariable"})
@Mixin(ClientPacketListener.class)
abstract class ClientPacketListenerMixin {
  @Inject(method = "applyLightData", at = @At("TAIL"))
  private void sharedmap$lit(
      int x, int z, ClientboundLightUpdatePacketData data, boolean update, CallbackInfo info) {
    var level = ((ClientPacketListener) (Object) this).getLevel();
    SharedMapMod.started().ifPresent(mod -> mod.capture().lightArrived(level, x, z));
  }
}
