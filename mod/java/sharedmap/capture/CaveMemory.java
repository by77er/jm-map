package sharedmap.capture;

import java.time.Duration;
import java.util.LinkedHashMap;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;

/**
 * Remembers the cave floors found lately, so that walking around in a cave only passes on what is
 * new. Belongs to one thread.
 */
final class CaveMemory {
  /** A kilobyte each. */
  private static final int MOST_LAYERS = 4096;

  /** After this they are passed on again, in case they were lost on the way. */
  private static final long KEPT = Duration.ofHours(1).toNanos();

  /** Which layer of which chunk. */
  record Place(WorldCode world, Dimension dimension, int cx, int cz, int slice) {}

  private record Known(int[] hashes, long since) {}

  private final LinkedHashMap<Place, Known> layers = new LinkedHashMap<>(16, 0.75f, true);

  /** The columns that are new or have changed. Remembers them. */
  Columns fresh(Place place, Columns found, long now) {
    Known known = layers.get(place);
    if (known == null || now - known.since > KEPT) {
      known = new Known(new int[Columns.COUNT], now);
      layers.put(place, known);
      if (layers.size() > MOST_LAYERS) {
        layers.pollFirstEntry();
      }
    }
    int[] hashes = known.hashes;
    Columns fresh = found.only(i -> found.present(i) && found.hash(i) != hashes[i]);
    for (int i = 0; i < Columns.COUNT; i++) {
      if (fresh.present(i)) {
        hashes[i] = fresh.hash(i);
      }
    }
    return fresh;
  }
}
