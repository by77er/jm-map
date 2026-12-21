package sharedmap.capture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class FloodTest {
  private static final int DOWN = 0;
  private static final int WEST = 4;
  private static final int EAST = 5;

  private record Place(int x, int y, int z) {}

  /** Solid stone except where it was dug. */
  private static final class Rock implements Flood.Space {
    private final Map<Place, Integer> dug = new HashMap<>();
    private final boolean halvesClose;

    Rock(boolean halvesClose) {
      this.halvesClose = halvesClose;
    }

    Rock() {
      this(true);
    }

    void put(int x, int y, int z, int faces) {
      dug.put(new Place(x, y, z), faces);
    }

    void dig(int x0, int y0, int z0, int x1, int y1, int z1) {
      for (int x = x0; x <= x1; x++) {
        for (int y = y0; y <= y1; y++) {
          for (int z = z0; z <= z1; z++) {
            put(x, y, z, 0);
          }
        }
      }
    }

    @Override
    public int faces(int x, int y, int z) {
      return dug.getOrDefault(new Place(x, y, z), Flood.SOLID);
    }

    @Override
    public boolean closedTogether(int x, int y, int z, int face) {
      return halvesClose;
    }
  }

  private final Rock rock = new Rock();

  @Test
  void neverReachesASealedCaveNextDoor() {
    rock.dig(0, 0, 0, 3, 3, 3);
    rock.dig(5, 0, 0, 9, 3, 3); // one block of rock between
    rock.dig(4, 4, 4, 4, 4, 4); // touches only at a corner
    Flood f = Flood.from(rock, 1, 1, 1);
    assertEquals(64, f.size());
    assertFalse(f.reached(5, 1, 1));
    assertFalse(f.reached(4, 4, 4));
    rock.put(4, 1, 1, 0);
    assertTrue(Flood.from(rock, 1, 1, 1).reached(5, 1, 1));
  }

  @Test
  void stopsAfterSoManySteps() {
    rock.dig(0, 0, 0, 100, 0, 0);
    Flood f = Flood.from(rock, 0, 0, 0);
    assertTrue(f.reached(Flood.RADIUS, 0, 0));
    assertFalse(f.reached(Flood.RADIUS + 1, 0, 0));
  }

  @Test
  void countsStepsAlongThePath() {
    // There and back again two blocks lower: near in a straight line, far on foot.
    rock.dig(0, 0, 0, 40, 0, 0);
    rock.put(40, -1, 0, 0);
    rock.dig(0, -2, 0, 40, -2, 0);
    Flood f = Flood.from(rock, 0, 0, 0);
    assertTrue(f.reached(36, -2, 0));
    assertFalse(f.reached(0, -2, 0));
  }

  @Test
  void farmlandAndSlabsSealWhatIsUnderThem() {
    rock.dig(0, 2, 0, 0, 4, 0);
    rock.put(0, 1, 0, 1 << DOWN);
    rock.dig(0, -2, 0, 0, 0, 0);
    Flood f = Flood.from(rock, 0, 3, 0);
    assertTrue(f.reached(0, 1, 0));
    assertFalse(f.reached(0, 0, 0));
    assertFalse(f.isOpenBelow(0, 1, 0));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void halvesCanCloseAGapTogether(boolean close) {
    var halves = new Rock(close);
    halves.put(0, 0, 0, 1 << (Flood.PARTLY + EAST));
    halves.put(1, 0, 0, 1 << (Flood.PARTLY + WEST));
    assertEquals(!close, Flood.from(halves, 0, 0, 0).reached(1, 0, 0));
  }

  @Test
  void findsNothingFromInsideRock() {
    assertEquals(0, Flood.from(rock, 0, 0, 0).size());
  }
}
