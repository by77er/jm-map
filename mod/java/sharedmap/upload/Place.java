package sharedmap.upload;

import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;

/** Where a chunk is. */
record Place(WorldCode world, Dimension dimension, int cx, int cz) {
  private static final int REGION_BITS = 5;

  Group group() {
    return new Group(world, dimension, cx >> Group.BITS, cz >> Group.BITS);
  }

  /** The region this chunk is in, within its world and dimension. */
  long region() {
    return (long) (cx >> REGION_BITS) << 32 | ((cz >> REGION_BITS) & 0xffffffffL);
  }

  /** Eight by eight chunks. That is as many as fit in one upload, so they share one file. */
  record Group(WorldCode world, Dimension dimension, int x, int z) {
    static final int BITS = 3;
    static final int CHUNKS = 1 << (BITS * 2);

    /** The region it is in, as {@link Place#region}. */
    long region() {
      return new Place(world, dimension, x << BITS, z << BITS).region();
    }

    static int indexOf(Place p) {
      int side = 1 << BITS;
      return (p.cz & side - 1) * side + (p.cx & side - 1);
    }
  }
}
