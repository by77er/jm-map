package sharedmap.format;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * The 256 columns of one layer. A column's index is {@code z * 16 + x}.
 *
 * <p>This is the one place that holds data in plain arrays, because it is filled for every column a
 * player sees. The arrays belong to it alone and never change once it is built.
 */
public final class Columns {
  public static final int COUNT = 256;
  private static final int DEEPEST = 255;

  private final boolean[] present;
  private final String[] block;
  private final short[] height;
  private final short[] ground;
  private final String[] biome;
  private final byte[] light;
  private final Fluid[] fluid;
  private final short[] depth;

  private Columns(Builder from) {
    present = from.present;
    block = from.block;
    height = from.height;
    ground = from.ground;
    biome = from.biome;
    light = from.light;
    fluid = from.fluid;
    depth = from.depth;
  }

  public boolean present(int i) {
    return present[i];
  }

  /** The block's full state, such as {@code minecraft:oak_log[axis=y]}. */
  public String block(int i) {
    return block[i];
  }

  public int height(int i) {
    return height[i];
  }

  /** The height without trees; the same as {@link #height} where no tree stands. */
  public int ground(int i) {
    return ground[i];
  }

  public String biome(int i) {
    return biome[i];
  }

  public int light(int i) {
    return light[i];
  }

  public Fluid fluid(int i) {
    return fluid[i];
  }

  public int depth(int i) {
    return depth[i];
  }

  public int count() {
    int n = 0;
    for (boolean p : present) {
      if (p) {
        n++;
      }
    }
    return n;
  }

  public boolean isEmpty() {
    return count() == 0;
  }

  /** These columns, with those of {@code newer} on top. */
  public Columns with(Columns newer) {
    var out = new Builder();
    for (int i = 0; i < COUNT; i++) {
      out.copy(newer.present[i] ? newer : this, i);
    }
    return out.build();
  }

  /** Only the columns whose index passes. */
  public Columns only(IntPredicate wanted) {
    var out = new Builder();
    for (int i = 0; i < COUNT; i++) {
      if (wanted.test(i)) {
        out.copy(this, i);
      }
    }
    return out.build();
  }

  /** A number that changes with anything in the column. Never 0 for one that is present. */
  public int hash(int i) {
    if (!present[i]) {
      return 0;
    }
    int h = block[i].hashCode();
    h = h * 31 + height[i];
    h = h * 31 + ground[i];
    h = h * 31 + biome[i].hashCode();
    h = h * 31 + light[i];
    h = h * 31 + fluid[i].ordinal();
    h = h * 31 + depth[i];
    return h == 0 ? 1 : h;
  }

  /** Each block in use with its place in the layer's list, in the order they first appear. */
  Map<String, Integer> blocks() {
    return numbered(block);
  }

  /** Each biome in use with its place in the layer's list, in the order they first appear. */
  Map<String, Integer> biomes() {
    return numbered(biome);
  }

  private Map<String, Integer> numbered(String[] names) {
    Map<String, Integer> out = new LinkedHashMap<>();
    for (int i = 0; i < COUNT; i++) {
      if (present[i]) {
        out.putIfAbsent(names[i], out.size());
      }
    }
    return out;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof Columns o
        && Arrays.equals(present, o.present)
        && Arrays.equals(block, o.block)
        && Arrays.equals(height, o.height)
        && Arrays.equals(ground, o.ground)
        && Arrays.equals(biome, o.biome)
        && Arrays.equals(light, o.light)
        && Arrays.equals(fluid, o.fluid)
        && Arrays.equals(depth, o.depth);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(block) * 31 + Arrays.hashCode(height);
  }

  /** Fills in columns, then hands its arrays over. Used by one thread, and once. */
  public static final class Builder {
    private final boolean[] present = new boolean[COUNT];
    private final String[] block = new String[COUNT];
    private final short[] height = new short[COUNT];
    private final short[] ground = new short[COUNT];
    private final String[] biome = new String[COUNT];
    private final byte[] light = new byte[COUNT];
    private final Fluid[] fluid = new Fluid[COUNT];
    private final short[] depth = new short[COUNT];
    private boolean built;

    public Builder() {
      Arrays.fill(block, "");
      Arrays.fill(biome, "");
      Arrays.fill(fluid, Fluid.NONE);
    }

    public void set(
        int i,
        String block,
        int height,
        int ground,
        String biome,
        int light,
        Fluid fluid,
        int depth) {
      if (built) {
        throw new IllegalStateException("already built");
      }
      present[i] = true;
      this.block[i] = block;
      this.height[i] = (short) height;
      this.ground[i] = (short) ground;
      this.biome[i] = biome;
      this.light[i] = (byte) light;
      this.fluid[i] = fluid;
      this.depth[i] = (short) Math.min(depth, DEEPEST);
    }

    private void copy(Columns from, int i) {
      if (from.present[i]) {
        set(
            i,
            from.block[i],
            from.height[i],
            from.ground[i],
            from.biome[i],
            from.light[i],
            from.fluid[i],
            from.depth[i]);
      }
    }

    public Columns build() {
      built = true;
      return new Columns(this);
    }
  }
}
