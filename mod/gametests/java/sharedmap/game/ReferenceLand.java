package sharedmap.game;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.LightBlock;
import net.minecraft.world.level.block.SnowLayerBlock;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Land with one of everything that a map has to draw, on a flat plain of stone:
 *
 * <ul>
 *   <li>x 0 and up, z 0 and up: every block state, one column each, 192 to a row, in the game's
 *       order
 *   <li>x 0 and up, z -64 to -33: hills that slope every way, one for each steepness and block
 *   <li>x 0 and up, z -96 to -65: water, then lava, each column two blocks deeper than the last
 *   <li>x 0 and up, z -128 to -97: glass and leaves of all kinds over blocks, at four heights
 *   <li>x -128 to -1, z 0 and up: a patch of 16 by 8 for each biome
 *   <li>x -128 to -1, z -64 to -1: snow layers, and lights of every level
 *   <li>under x -64 to -33, z -48 to -17: a cave
 * </ul>
 */
final class ReferenceLand {
  static final int WEST = -128;
  static final int EAST = 192;
  static final int NORTH = -128;
  static final int SOUTH = 192;

  private static final int FLOOR = -61;
  private static final int TOP = 0;
  private static final int ROW = 192;
  private static final int SIDE = 32;

  /** Where a player can stand in the cave. */
  static final BlockPos CAVE = new BlockPos(-48, FLOOR + 8, -32);

  private static final int QUIETLY =
      Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SKIP_ALL_SIDEEFFECTS;
  private static final List<Block> GROUNDS =
      List.of(
          Blocks.STONE,
          Blocks.GRASS_BLOCK,
          Blocks.SAND,
          Blocks.SNOW_BLOCK,
          Blocks.DEEPSLATE,
          Blocks.GRAVEL,
          Blocks.DIRT,
          Blocks.CLAY);

  private final ServerLevel level;

  ReferenceLand(ServerLevel level) {
    this.level = level;
  }

  void build() {
    for (int x = WEST; x < EAST; x++) {
      for (int z = NORTH; z < SOUTH; z++) {
        put(x, FLOOR, z, Blocks.STONE.defaultBlockState());
      }
    }
    everyState();
    hills();
    liquids();
    covers();
    biomes();
    snowAndLight();
    cave();
  }

  private void put(int x, int y, int z, BlockState state) {
    level.setBlock(new BlockPos(x, y, z), state, QUIETLY);
  }

  private void column(int x, int z, int from, int to, Block block) {
    for (int y = from; y <= to; y++) {
      put(x, y, z, block.defaultBlockState());
    }
  }

  private void everyState() {
    int i = 0;
    for (BlockState state : Block.BLOCK_STATE_REGISTRY) {
      put(i % ROW, FLOOR + 1, i / ROW, state);
      i++;
    }
  }

  /** Cones, so that every direction is there. */
  private void hills() {
    double[] steepness = {0.25, 0.5, 1, 1.5, 2, 3};
    for (int hill = 0; hill < steepness.length; hill++) {
      Block block = GROUNDS.get(hill % 4);
      for (int i = 0; i < SIDE * SIDE; i++) {
        int x = i % SIDE;
        int z = i / SIDE;
        double middle = Math.hypot(x - 15.5, z - 15.5);
        var height = (int) Math.max(0, (15 - middle) * steepness[hill]);
        column(hill * SIDE + x, z - 2 * SIDE, FLOOR + 1, FLOOR + 1 + height, block);
      }
    }
  }

  /** In four rows, over four grounds: water to 95 deep and lava to 47 deep, in steps of one. */
  private void liquids() {
    for (int x = 0; x < ROW; x++) {
      for (int z = 0; z < SIDE; z++) {
        boolean edge = z % 8 == 7;
        boolean water = x < 128;
        int depth = Math.min(water ? x / 2 : (x - 128) / 2, TOP - FLOOR - 2);
        Block ground = GROUNDS.get(z / 8 + (water ? 0 : 4));
        column(x, z - 3 * SIDE, FLOOR + 1, edge ? TOP : TOP - depth, ground);
        if (!edge) {
          column(x, z - 3 * SIDE, TOP - depth + 1, TOP, water ? Blocks.WATER : Blocks.LAVA);
        }
      }
    }
  }

  /** Each see-through block over eight grounds, from right on the ground to 12 above it. */
  private void covers() {
    int[] gaps = {0, 1, 4, 12};
    List<Block> all =
        BuiltInRegistries.BLOCK.stream()
            .filter(b ->
                b instanceof LeavesBlock || isClear(BuiltInRegistries.BLOCK.getKey(b).getPath()))
            .toList();
    for (int i = 0; i < all.size() * 4; i++) {
      for (int j = 0; j < 32; j++) {
        int x = i;
        int z = j - 4 * SIDE;
        int ground = j / 4;
        put(x, FLOOR + 1, z, GROUNDS.get(ground).defaultBlockState());
        put(x, FLOOR + 2 + gaps[j % 4], z, all.get(i / 4).defaultBlockState());
      }
    }
  }

  private static boolean isClear(String name) {
    return name.endsWith("glass")
        || Stream.of("ice", "slime_block", "honey_block", "cobweb", "vine", "iron_bars", "tripwire")
            .anyMatch(name::equals);
  }

  private void biomes() {
    for (int i = 0; i < biomeCount() * 128; i++) {
      int patch = i / 128;
      int x = i % 16;
      biomeColumn(WEST + patch % 8 * 16 + x, patch / 8 * 8 + i % 128 / 16, x);
    }
  }

  private int biomeCount() {
    return biomeRegistry().size();
  }

  private Registry<Biome> biomeRegistry() {
    return level.registryAccess().lookupOrThrow(Registries.BIOME);
  }

  /** To give each patch its biome, which only a command tells the clients about. */
  List<String> commands() {
    List<String> names = biomeRegistry().keySet().stream().map(Object::toString).sorted().toList();
    return IntStream.range(0, names.size())
        .mapToObj(i -> {
          int west = WEST + i % 8 * 16;
          int north = i / 8 * 8;
          String from = west + " " + FLOOR + " " + north;
          String to = (west + 15) + " " + (FLOOR + 11) + " " + (north + 7);
          return "fillbiome " + from + " " + to + " " + names.get(i);
        })
        .toList();
  }

  private void biomeColumn(int x, int z, int which) {
    var plants =
        List.of(Blocks.OAK_LEAVES, Blocks.BIRCH_LEAVES, Blocks.SPRUCE_LEAVES, Blocks.CHERRY_LEAVES);
    if (which < 6) {
      put(x, FLOOR + 1, z, Blocks.GRASS_BLOCK.defaultBlockState());
    } else if (which < 10) {
      put(x, FLOOR + 1, z, plants.get(which - 6).defaultBlockState());
    } else if (which < 15) {
      put(x, FLOOR, z, Blocks.SAND.defaultBlockState());
      put(x, FLOOR + 1, z, Blocks.WATER.defaultBlockState());
    } else {
      put(x, FLOOR + 1, z, Blocks.STONE.defaultBlockState());
    }
  }

  private void snowAndLight() {
    for (int i = 0; i < 128 * 16; i++) {
      int x = i % 128;
      int z = i / 128 - 16;
      Block ground = GROUNDS.get(x / 16);
      put(WEST + x, FLOOR + 1, z, ground.defaultBlockState());
      put(
          WEST + x,
          FLOOR + 2,
          z,
          Blocks.SNOW.defaultBlockState().setValue(SnowLayerBlock.LAYERS, 1 + x % 16 / 2));
    }
    // Walls keep the light of one out of the next.
    for (int light = 0; light < 16; light++) {
      for (int i = 0; i < 64; i++) {
        int x = WEST + light * 8 + i % 8;
        int z = -64 + i / 8;
        boolean wall = i % 8 == 7 || i / 8 == 7;
        column(x, z, FLOOR + 1, FLOOR + (wall ? 5 : 1), GROUNDS.get(light % 8));
        if (!wall) {
          put(x, FLOOR + 2, z, light(light));
        }
      }
    }
  }

  private static BlockState light(int level) {
    return Blocks.LIGHT.defaultBlockState().setValue(LightBlock.LEVEL, level);
  }

  /** A room under stone, with steps, floors of every ground, water, lava, and lights of its own. */
  private void cave() {
    for (int i = 0; i < SIDE * SIDE; i++) {
      int x = i % SIDE;
      int z = i / SIDE;
      boolean wall = x == 0 || z == 0 || x == SIDE - 1 || z == SIDE - 1;
      int worldX = x - 64;
      int worldZ = z - 48;
      column(worldX, worldZ, FLOOR + 1, FLOOR + 24, Blocks.STONE);
      if (!wall) {
        int floor = FLOOR + 1 + (z > 15 ? x / 5 : 0);
        put(worldX, floor, worldZ, GROUNDS.get(x / 4).defaultBlockState());
        column(worldX, worldZ, floor + 1, FLOOR + 16, Blocks.AIR);
        if (z < 4) {
          put(worldX, floor + 1, worldZ, (x < 16 ? Blocks.WATER : Blocks.LAVA).defaultBlockState());
        } else if (z % 9 == 8 && x % 9 == 4) {
          put(worldX, floor + 1, worldZ, light(3 + x / 3));
        }
      }
    }
  }
}
