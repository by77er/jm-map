package sharedmap.capture;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.Shapes;
import org.jspecify.annotations.Nullable;
import sharedmap.format.Columns;
import sharedmap.format.Fluid;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.threads.OffGameThread;

/** Finds the floors of the caves the player could have explored, and nothing else. */
final class CaveScan implements Flood.Space {
  private static final int SLICE = 16;
  private static final Direction[] DIRECTIONS = Direction.values();

  /** The cave floors of one chunk. */
  record Found(int cx, int cz, List<Layer> layers) {}

  private final Map<Long, Snapshot> chunks = new HashMap<>();
  private final BlockFacts facts;
  private final BlockPos from;
  private final boolean underSky;
  private @Nullable Snapshot last;

  private CaveScan(Collection<Snapshot> chunks, BlockFacts facts, BlockPos from, boolean underSky) {
    chunks.forEach(c -> this.chunks.put(key(c.cx(), c.cz()), c));
    this.facts = facts;
    this.from = from;
    this.underSky = underSky;
  }

  private static long key(int cx, int cz) {
    return (long) cx << 32 | (cz & 0xffffffffL);
  }

  /**
   * @param from where the player's eyes are
   * @param underSky whether the surface layer already shows what can be seen from above
   */
  static List<Found> of(
      Collection<Snapshot> chunks, BlockFacts facts, BlockPos from, boolean underSky) {
    OffGameThread.check();
    var scan = new CaveScan(chunks, facts, from, underSky);
    Flood flood = Flood.from(scan, from.getX(), from.getY(), from.getZ());
    return chunks.stream()
        .map(c -> new Found(c.cx(), c.cz(), scan.new InChunk(flood, c).layers()))
        .filter(f -> !f.layers.isEmpty())
        .toList();
  }

  /** Looks for the floors in one chunk. */
  private final class InChunk {
    private final Flood flood;
    private final Snapshot chunk;
    private final Map<Integer, Columns.Builder> slices = new TreeMap<>();

    InChunk(Flood flood, Snapshot chunk) {
      this.flood = flood;
      this.chunk = chunk;
    }

    List<Layer> layers() {
      for (int i = 0; i < Columns.COUNT; i++) {
        column(i, chunk.cx() * 16 + (i & 15), chunk.cz() * 16 + (i >> 4));
      }
      return slices.entrySet().stream()
          .map(e -> new Layer(new Part.Cave(e.getKey()), e.getValue().build()))
          .toList();
    }

    /** In each slice, goes down from the highest space the player could reach. */
    private void column(int i, int x, int z) {
      int reach = Flood.RADIUS - Math.abs(x - from.getX()) - Math.abs(z - from.getZ());
      int top = from.getY() + reach;
      if (underSky) {
        top = Math.min(top, roof(i, x, z) - 1);
      }
      int done = Integer.MAX_VALUE;
      for (int y = top; y >= from.getY() - reach; y--) {
        int slice = Math.floorDiv(y, SLICE);
        if (slice != done && flood.reached(x, y, z)) {
          done = slice;
          floor(i, slice, x, y, z);
        }
      }
    }

    /** The highest block that isn't leaves or see-through water. Only what is below is a cave. */
    private int roof(int i, int x, int z) {
      int y = chunk.topWithoutLeaves(i) - 1;
      while (isOpen(chunk.state(x, y, z))) {
        y--;
      }
      return y;
    }

    private void floor(int i, int slice, int x, int start, int z) {
      int y = start;
      Optional<Integer> surface = Optional.empty();
      Fluid fluid = Fluid.NONE;
      while (isOpen(chunk.state(x, y, z))) {
        Fluid here = facts.fluid(chunk.state(x, y, z));
        if (here != Fluid.NONE && surface.isEmpty()) {
          fluid = here;
          surface = Optional.of(y);
        }
        boolean mayFall = flood.isOpenBelow(x, y, z);
        y--;
        if (!mayFall) {
          break;
        }
        if (!flood.reached(x, y, z)) {
          return; // further than the search went
        }
      }
      BlockState block = chunk.state(x, y, z);
      if (block != Snapshot.UNKNOWN && !isOpen(block)) {
        add(i, slice, new Floor(x, y, z, facts.name(block), fluid, surface.orElse(y)));
      }
    }

    private void add(int i, int slice, Floor f) {
      int lowest = slice * SLICE - SLICE;
      if (f.surface < lowest || (f.y < lowest && f.surface == lowest)) {
        return;
      }
      int height = Math.max(f.y, lowest); // only a deep bed can be lower
      slices
          .computeIfAbsent(slice, _ -> new Columns.Builder())
          .set(
              i,
              f.block,
              height,
              height,
              chunk.biome(f.x, f.surface, f.z),
              chunk.light(f.x, f.surface + 1, f.z),
              f.fluid,
              f.surface - height);
    }
  }

  /**
   * @param surface the height of the fluid's surface, or y itself where there's none
   */
  private record Floor(int x, int y, int z, String block, Fluid fluid, int surface) {}

  private boolean isOpen(BlockState b) {
    return b != Snapshot.UNKNOWN && (facts.fluid(b) != Fluid.NONE || facts.isSkipped(b));
  }

  private BlockState state(int x, int y, int z) {
    int cx = x >> 4;
    int cz = z >> 4;
    Snapshot s = last;
    if (s == null || s.cx() != cx || s.cz() != cz) {
      s = chunks.get(key(cx, cz));
      last = s;
    }
    return s == null ? Snapshot.UNKNOWN : s.state(x, y, z);
  }

  @Override
  public int faces(int x, int y, int z) {
    BlockState b = state(x, y, z);
    return b == Snapshot.UNKNOWN ? Flood.SOLID : facts.faces(b);
  }

  @Override
  public boolean closedTogether(int x, int y, int z, int face) {
    Direction d = DIRECTIONS[face];
    BlockState here = state(x, y, z);
    BlockState there = state(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
    return Shapes.faceShapeOccludes(
        here.getFaceOcclusionShape(d), there.getFaceOcclusionShape(d.getOpposite()));
  }
}
