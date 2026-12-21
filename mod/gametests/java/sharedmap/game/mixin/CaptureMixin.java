package sharedmap.game.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import sharedmap.capture.Capture;
import sharedmap.game.Meter;

/** Times everything the mod does on the game thread. */
// Mixin calls the methods.
@SuppressWarnings({"UnusedMethod", "UnusedVariable"})
@Mixin(Capture.class)
abstract class CaptureMixin {
  @Inject(
      method = {"tick", "chunkLoaded", "chunkUnloaded", "blockChanged", "leave"},
      at = @At("HEAD"))
  private void start(CallbackInfo info) {
    Meter.GAME_THREAD.start();
  }

  @Inject(
      method = {"tick", "chunkLoaded", "chunkUnloaded", "blockChanged", "leave"},
      at = @At("RETURN"))
  private void stop(CallbackInfo info) {
    Meter.GAME_THREAD.stop();
  }

  @Inject(method = "tick", at = @At("RETURN"))
  private void endTick(CallbackInfo info) {
    Meter.GAME_THREAD.endTick();
  }
}
