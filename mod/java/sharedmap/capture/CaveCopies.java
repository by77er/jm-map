package sharedmap.capture;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

/** The chunks around the player, copied one after another over a few ticks. */
final class CaveCopies {
  /** The player has moved this far since the last search. */
  static final int MOVED = 6;

  /** A change this near may open or close a cave. */
  static final int NOTICED = Flood.RADIUS + MOVED;

  /** In ticks. */
  static final int AT_LEAST_BETWEEN = 40;

  /** In ticks. */
  static final int AT_MOST_BETWEEN = 1200;

  /** Where to get them. */
  interface Chunks {
    /** Null if it isn't loaded. */
    @Nullable LevelChunk chunk(long key);
  }

  private final BlockPos from;
  private final Deque<Long> left = new ArrayDeque<>();
  private final List<Snapshot> copies = new ArrayList<>();

  CaveCopies(BlockPos from) {
    this.from = from;
    int r = Flood.RADIUS;
    for (int cz = (from.getZ() - r) >> 4; cz <= (from.getZ() + r) >> 4; cz++) {
      for (int cx = (from.getX() - r) >> 4; cx <= (from.getX() + r) >> 4; cx++) {
        if (distance(cx * 16, from.getX()) + distance(cz * 16, from.getZ()) <= r) {
          left.add(Capture.key(cx, cz));
        }
      }
    }
  }

  /** From a position to the nearest block of a chunk, along one axis. */
  private static int distance(int chunkStart, int at) {
    return Math.max(0, Math.max(chunkStart - at, at - chunkStart - 15));
  }

  BlockPos from() {
    return from;
  }

  boolean isComplete() {
    return left.isEmpty();
  }

  void next(Chunks chunks) {
    LevelChunk chunk = chunks.chunk(left.remove());
    if (chunk != null) {
      int r = Flood.RADIUS + 1;
      copies.add(Snapshot.between(chunk, from.getY() - r, from.getY() + r));
    }
  }

  List<Snapshot> copies() {
    return List.copyOf(copies);
  }
}
