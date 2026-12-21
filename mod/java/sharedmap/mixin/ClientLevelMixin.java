package sharedmap.mixin;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import sharedmap.SharedMapMod;

/** Fabric has no event for a changed block on the client. */
// Mixin calls the method, and needs all of its parameters.
@SuppressWarnings({"UnusedMethod", "UnusedVariable"})
@Mixin(ClientLevel.class)
abstract class ClientLevelMixin {
  @Inject(method = "sendBlockUpdated", at = @At("HEAD"))
  private void sharedmap$changed(
      BlockPos pos, BlockState before, BlockState after, int flags, CallbackInfo info) {
    if (before != after) {
      var level = (ClientLevel) (Object) this;
      SharedMapMod.started().ifPresent(mod -> mod.capture().blockChanged(level, pos));
    }
  }
}
