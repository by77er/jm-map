package sharedmap.testkit;

import java.util.List;
import java.util.Random;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Fluid;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.format.WorldCode;

/** Made-up land. */
public final class Samples {
  public static final WorldCode WORLD = WorldCode.ofServer("one.example", 25565);
  public static final WorldCode OTHER_WORLD = WorldCode.ofServer("two.example", 25565);

  private Samples() {}

  /** The share is how many of the columns are there, from 0 to 1. */
  public static Layer random(Random r, Part part, double share) {
    var out = new Columns.Builder();
    for (int i = 0; i < Columns.COUNT; i++) {
      if (r.nextDouble() < share) {
        randomColumn(r, part, out, i);
      }
    }
    return new Layer(part, out.build());
  }

  private static void randomColumn(Random r, Part part, Columns.Builder out, int i) {
    Fluid fluid = Fluid.values()[r.nextInt(3)];
    int height =
        switch (part) {
          case Part.Surface _ -> r.nextInt(-64, 320);
          case Part.Cave(int slice) -> slice * 16 + r.nextInt(16);
        };
    boolean mayHaveTree = part instanceof Part.Surface && fluid == Fluid.NONE;
    out.set(
        i,
        "minecraft:block_" + r.nextInt(40),
        height,
        mayHaveTree ? height - r.nextInt(3) : height,
        "minecraft:biome_" + r.nextInt(5),
        r.nextInt(16),
        fluid,
        fluid == Fluid.NONE ? 0 : r.nextInt(1, 400));
  }

  public static Layer surface(int seed) {
    return random(new Random(seed), new Part.Surface(), 1);
  }

  /** A chunk whose surface depends only on the seed. */
  public static Chunk chunk(int cx, int cz, int seed) {
    return new Chunk(cx, cz, 1_000L + seed, List.of(surface(seed)));
  }
}
