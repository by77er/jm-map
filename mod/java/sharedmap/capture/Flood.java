package sharedmap.capture;

import java.util.Arrays;
import java.util.BitSet;

/**
 * Finds the space a player could have explored. It starts at the player and spreads one block at a
 * time through faces that aren't solid, for at most {@link #RADIUS} steps. A cave behind solid
 * blocks is never reached, however close it is, so the map can't be used to look through walls.
 */
final class Flood {
  static final int RADIUS = 48;

  /** All six faces closed. */
  static final int SOLID = 0x3f;

  private static final int SIZE = RADIUS * 2 + 1;
  private static final int FACES = 6;

  /** Where the bits for partly closed faces start. */
  static final int PARTLY = 8;

  // Down, up, north, south, west, east, as in the game. Opposites differ in the last bit only.
  private static final int[] DX = {0, 0, 0, 0, -1, 1};
  private static final int[] DY = {-1, 1, 0, 0, 0, 0};
  private static final int[] DZ = {0, 0, -1, 1, 0, 0};
  private static final int DOWN = 0;

  interface Space {
    /**
     * Bit d is set if face d is fully closed, and bit {@code PARTLY + d} if it is partly closed.
     * Places that aren't loaded must answer {@link #SOLID}.
     */
    int faces(int x, int y, int z);

    /** Two partly closed faces meet: do they close the gap together? */
    boolean closedTogether(int x, int y, int z, int face);
  }

  private final Space space;
  private final int lowX;
  private final int lowY;
  private final int lowZ;
  private final BitSet seen = new BitSet(SIZE * SIZE * SIZE);

  private Flood(Space space, int x, int y, int z) {
    this.space = space;
    lowX = x - RADIUS;
    lowY = y - RADIUS;
    lowZ = z - RADIUS;
  }

  static Flood from(Space space, int x, int y, int z) {
    var f = new Flood(space, x, y, z);
    if ((space.faces(x, y, z) & SOLID) != SOLID) {
      f.spread(f.index(x, y, z));
    }
    return f;
  }

  private void spread(int start) {
    int[] edge = {start};
    seen.set(start);
    for (int step = 0; step < RADIUS && edge.length > 0; step++) {
      edge = next(edge);
    }
  }

  /** Marks everything one step further than the edge, and returns it. */
  private int[] next(int[] edge) {
    int[] out = new int[edge.length * 2 + FACES];
    int n = 0;
    for (int at : edge) {
      int x = at % SIZE + lowX;
      int z = at / SIZE % SIZE + lowZ;
      int y = at / (SIZE * SIZE) + lowY;
      int here = space.faces(x, y, z);
      for (int d = 0; d < FACES; d++) {
        if ((here >> d & 1) == 0) {
          int nx = x + DX[d];
          int ny = y + DY[d];
          int nz = z + DZ[d];
          int to = index(nx, ny, nz);
          if (!seen.get(to) && isOpen(here, x, y, z, d, space.faces(nx, ny, nz))) {
            seen.set(to);
            if (n == out.length) {
              out = Arrays.copyOf(out, n * 2);
            }
            out[n++] = to;
          }
        }
      }
    }
    return Arrays.copyOf(out, n);
  }

  private boolean isOpen(int here, int x, int y, int z, int face, int there) {
    int back = face ^ 1;
    if ((here >> face & 1) != 0 || (there >> back & 1) != 0) {
      return false;
    }
    boolean bothPartly = (here >> (PARTLY + face) & there >> (PARTLY + back) & 1) != 0;
    return !bothPartly || !space.closedTogether(x, y, z, face);
  }

  /** Can you fall from this block into the one below? */
  boolean isOpenBelow(int x, int y, int z) {
    return isOpen(space.faces(x, y, z), x, y, z, DOWN, space.faces(x, y - 1, z));
  }

  private int index(int x, int y, int z) {
    return ((y - lowY) * SIZE + (z - lowZ)) * SIZE + (x - lowX);
  }

  boolean reached(int x, int y, int z) {
    int dx = x - lowX;
    int dy = y - lowY;
    int dz = z - lowZ;
    return dx >= 0
        && dy >= 0
        && dz >= 0
        && dx < SIZE
        && dy < SIZE
        && dz < SIZE
        && seen.get(index(x, y, z));
  }

  int size() {
    return seen.cardinality();
  }
}
