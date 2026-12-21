package sharedmap.capture;

import java.util.List;
import net.minecraft.core.BlockPos;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;

/** Copies for the scanner to work through. */
sealed interface Job {
  /** Where and when the copies were made. */
  record Scene(WorldCode world, Dimension dimension, long seenAt) {}

  record Surface(Scene scene, Snapshot chunk) implements Job {}

  /**
   * @param from where the player's eyes were
   */
  record Caves(Scene scene, List<Snapshot> chunks, BlockPos from) implements Job {}

  record Quit() implements Job {}
}
