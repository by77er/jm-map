package sharedmap.capture;

import net.minecraft.world.level.block.state.BlockState;
import sharedmap.format.Columns;
import sharedmap.format.Fluid;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.threads.OffGameThread;

/** Turns a snapshot into the surface layer. */
final class SurfaceScan {
  private final Snapshot chunk;
  private final BlockFacts facts;
  private final Columns.Builder out = new Columns.Builder();

  private SurfaceScan(Snapshot chunk, BlockFacts facts) {
    this.chunk = chunk;
    this.facts = facts;
  }

  static Layer of(Snapshot chunk, BlockFacts facts) {
    OffGameThread.check();
    var scan = new SurfaceScan(chunk, facts);
    for (int i = 0; i < Columns.COUNT; i++) {
      scan.column(i, i & 15, i >> 4);
    }
    return new Layer(new Part.Surface(), scan.out.build());
  }

  private void column(int i, int x, int z) {
    int top = chunk.top(i) - 1;
    while (isPassed(chunk.state(x, top, z))) {
      top--;
    }
    BlockState first = chunk.state(x, top, z);
    if (first == Snapshot.UNKNOWN) {
      return; // nothing here, as over the void
    }
    Fluid fluid = facts.fluid(first);
    int y = fluid == Fluid.NONE ? top : bed(x, top, z);
    BlockState block = chunk.state(x, y, z);
    if (block == Snapshot.UNKNOWN) {
      return;
    }
    out.set(
        i,
        facts.name(block),
        y,
        fluid == Fluid.NONE && facts.isTree(block) ? ground(x, y, z) : y,
        chunk.biome(x, top, z),
        chunk.light(x, top + 1, z),
        fluid,
        top - y);
  }

  private boolean isPassed(BlockState b) {
    return b != Snapshot.UNKNOWN && facts.fluid(b) == Fluid.NONE && facts.isSkipped(b);
  }

  private int bed(int x, int surface, int z) {
    int y = surface;
    BlockState b = chunk.state(x, y, z);
    while (b != Snapshot.UNKNOWN && (facts.fluid(b) != Fluid.NONE || facts.isSkipped(b))) {
      y--;
      b = chunk.state(x, y, z);
    }
    return y;
  }

  /** Under a tree: the first thing that isn't tree or skipped. Water counts, at its surface. */
  private int ground(int x, int top, int z) {
    for (int y = top - 1; ; y--) {
      BlockState b = chunk.state(x, y, z);
      if (b == Snapshot.UNKNOWN) {
        return top;
      }
      if (facts.fluid(b) != Fluid.NONE || (!facts.isSkipped(b) && !facts.isTree(b))) {
        return y;
      }
    }
  }
}
