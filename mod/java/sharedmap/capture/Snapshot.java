package sharedmap.capture;

import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

/**
 * A copy of the needed parts of one chunk. Made on the game thread, which takes a few hundredths of
 * a millisecond, and never changed after that. Everything that reads it runs elsewhere.
 */
final class Snapshot {
  /** Stands for places that weren't copied, as it does in the game for places outside the world. */
  static final BlockState UNKNOWN = Blocks.VOID_AIR.defaultBlockState();

  private static final BlockState AIR = Blocks.AIR.defaultBlockState();
  private static final String NO_BIOME = "minecraft:the_void";

  /** To find the ground under trees. */
  private static final int BELOW_THE_LOWEST_TOP = 32;

  /** Sixteen blocks of height. No blocks means that it's all air. */
  private record Section(
      Optional<PalettedContainerRO<BlockState>> blocks,
      PalettedContainerRO<Holder<Biome>> biomes,
      Optional<DataLayer> light) {}

  private final int cx;
  private final int cz;
  private final int lowestSection;
  private final @Nullable Section[] sections;
  private final short[] top;
  private final short[] topWithoutLeaves;

  private Snapshot(LevelChunk chunk, @Nullable Section[] sections) {
    this.sections = sections;
    cx = chunk.getPos().x();
    cz = chunk.getPos().z();
    lowestSection = chunk.getMinSectionY();
    top = heights(chunk, Heightmap.Types.WORLD_SURFACE);
    topWithoutLeaves = heights(chunk, Heightmap.Types.MOTION_BLOCKING_NO_LEAVES);
  }

  private static short[] heights(LevelChunk chunk, Heightmap.Types type) {
    Heightmap map = chunk.getOrCreateHeightmapUnprimed(type);
    short[] out = new short[256];
    for (int i = 0; i < out.length; i++) {
      out[i] = (short) map.getFirstAvailable(i & 15, i >> 4);
    }
    return out;
  }

  /** From the highest block down to the lowest top, and on down through water. */
  static Snapshot surface(LevelChunk chunk) {
    var sections = new @Nullable Section[chunk.getSections().length];
    var out = new Snapshot(chunk, sections);
    int lowest = Integer.MAX_VALUE;
    int highest = Integer.MIN_VALUE;
    for (short t : out.top) {
      lowest = Math.min(lowest, t - 1);
      highest = Math.max(highest, t);
    }
    int last = out.section(lowest - BELOW_THE_LOWEST_TOP);
    boolean fluidAbove = false;
    for (int i = Math.min(out.section(highest), sections.length - 1);
        i >= 0 && (i >= last || fluidAbove);
        i--) {
      sections[i] = copy(chunk, i);
      fluidAbove = chunk.getSections()[i].hasFluid();
    }
    return out;
  }

  /** Everything between two heights. */
  static Snapshot between(LevelChunk chunk, int lowest, int highest) {
    var sections = new @Nullable Section[chunk.getSections().length];
    var out = new Snapshot(chunk, sections);
    int last = Math.min(out.section(highest), sections.length - 1);
    for (int i = Math.max(out.section(lowest), 0); i <= last; i++) {
      sections[i] = copy(chunk, i);
    }
    return out;
  }

  private static Section copy(LevelChunk chunk, int i) {
    LevelChunkSection section = chunk.getSections()[i];
    var at = SectionPos.of(chunk.getPos(), chunk.getMinSectionY() + i);
    DataLayer light =
        chunk.getLevel().getLightEngine().getLayerListener(LightLayer.BLOCK).getDataLayerData(at);
    return new Section(
        section.hasOnlyAir() ? Optional.empty() : Optional.of(section.getStates().copy()),
        section.getBiomes().copy(),
        light == null || light.isEmpty() ? Optional.empty() : Optional.of(light.copy()));
  }

  private int section(int y) {
    return (y >> 4) - lowestSection;
  }

  int cx() {
    return cx;
  }

  int cz() {
    return cz;
  }

  /** The first free height above the top block of a column. */
  int top(int column) {
    return top[column];
  }

  /** The same, but looking through leaves. */
  int topWithoutLeaves(int column) {
    return topWithoutLeaves[column];
  }

  /** {@link #UNKNOWN} where nothing was copied. */
  BlockState state(int x, int y, int z) {
    int i = section(y);
    if (i < 0 || i >= sections.length) {
      return UNKNOWN;
    }
    Section s = sections[i];
    if (s == null) {
      return UNKNOWN;
    }
    return s.blocks.isEmpty() ? AIR : s.blocks.get().get(x & 15, y & 15, z & 15);
  }

  int light(int x, int y, int z) {
    int i = section(y);
    if (i < 0 || i >= sections.length) {
      return 0;
    }
    Section s = sections[i];
    return s == null || s.light.isEmpty() ? 0 : s.light.get().get(x & 15, y & 15, z & 15);
  }

  String biome(int x, int y, int z) {
    Section s = sections[Math.clamp(section(y), 0, sections.length - 1)];
    if (s == null) {
      return NO_BIOME;
    }
    return s.biomes
        .get(x & 15, y & 15, z & 15)
        .unwrapKey()
        .map(k -> k.identifier().toString())
        .orElse(NO_BIOME);
  }
}
