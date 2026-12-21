package sharedmap.colors;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;

/** What a block state looks like from straight above, on average. */
final class BlockLooks {
  private static final Set<String> GRASS =
      Set.of(
          "bush",
          "fern",
          "grass_block",
          "large_fern",
          "pink_petals",
          "potted_fern",
          "short_grass",
          "sugar_cane",
          "tall_grass",
          "wildflowers");
  private static final Set<String> FOLIAGE =
      Set.of(
          "acacia_leaves",
          "dark_oak_leaves",
          "jungle_leaves",
          "mangrove_leaves",
          "oak_leaves",
          "vine");

  /** Only the stems of these are tinted. */
  private static final Set<String> FLOWERBEDS = Set.of("pink_petals", "wildflowers");

  private final Textures textures = new Textures();
  private final BlockModels models = new BlockModels();
  private final BlockColors colors = BlockColors.createDefault();

  Look of(BlockState state) {
    if (state.isAir()) {
      return Look.INVISIBLE;
    }
    String name = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    return switch (name) {
      case "lava" -> {
        Shade s = textures.mean("block/lava_still", Textures.Area.ALL);
        yield new Look(s.rgb(), 1, new Look.Tint.None());
      }
      case "water", "bubble_column" -> {
        Shade s = textures.mean("block/water_still", Textures.Area.ALL);
        yield new Look(s.rgb(), s.opacity(), new Look.Tint.ByBiome(Look.Kind.WATER));
      }
      default -> {
        List<BlockModels.Face> faces = models.faces(state);
        yield fromAbove(name, state, faces)
            .or(() -> fromTheSide(name, state, faces))
            .orElseGet(() -> onTheGamesOwnMap(state));
      }
    };
  }

  /** Chests, signs, heads and the like have no model file. */
  private static Look onTheGamesOwnMap(BlockState state) {
    int color = state.getMapColor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
    return color == 0 ? Look.INVISIBLE : new Look(color, 1, new Look.Tint.None());
  }

  /** Looks straight down on the faces that point up, at 16 by 16 points. */
  private Optional<Look> fromAbove(String name, BlockState state, List<BlockModels.Face> all) {
    List<BlockModels.Face> highestFirst =
        all.stream()
            .filter(f -> f.normalY() == 1)
            .sorted(Comparator.comparingDouble((BlockModels.Face f) -> f.box().top()).reversed())
            .toList();
    Map<Look.Tint, Shade.Sum> sums = new HashMap<>();
    double covered = 0;
    for (int z = 0; z < 16; z++) {
      for (int x = 0; x < 16; x++) {
        double left = 1;
        for (BlockModels.Face f : highestFirst) {
          if (left > 0 && isUnder(x + 0.5, z + 0.5, f.box())) {
            Shade s = textures.mean(f.texture(), f.area());
            sum(sums, tint(name, state, f.tintIndex())).add(s, left);
            left *= 1 - s.opacity();
          }
        }
        covered += 1 - left;
      }
    }
    return most(sums, covered / 256);
  }

  private static boolean isUnder(double x, double z, BlockModels.Box b) {
    return x >= b.left() && x <= b.right() && z >= b.back() && z <= b.front();
  }

  /** Plants and other things with only upright faces: the average of those. */
  private Optional<Look> fromTheSide(String name, BlockState state, List<BlockModels.Face> all) {
    List<BlockModels.Face> sides = all.stream().filter(f -> f.normalY() == 0).toList();
    Map<Look.Tint, Shade.Sum> sums = new HashMap<>();
    double covered = 0;
    for (BlockModels.Face f : sides) {
      Shade s = textures.mean(f.texture(), f.area());
      sum(sums, tint(name, state, f.tintIndex())).add(s, 1);
      covered += s.opacity();
    }
    return most(sums, covered / Math.max(1, sides.size()));
  }

  private static Shade.Sum sum(Map<Look.Tint, Shade.Sum> sums, Look.Tint tint) {
    return sums.computeIfAbsent(tint, _ -> new Shade.Sum());
  }

  /** The table has room for one tint, so of parts with different ones, those that show most. */
  private static Optional<Look> most(Map<Look.Tint, Shade.Sum> sums, double opacity) {
    Comparator<Map.Entry<Look.Tint, Shade.Sum>> byWeight =
        Comparator.comparingDouble(e -> e.getValue().weight());
    return sums.entrySet().stream()
        .filter(e -> e.getValue().weight() > 0)
        .max(byWeight.thenComparing(e -> e.getKey().toString()))
        .map(e -> {
          Shade s = e.getValue().average(opacity);
          return new Look(s.rgb(), s.opacity(), e.getKey());
        });
  }

  private Look.Tint tint(String name, BlockState state, int index) {
    if (index < 0) {
      return new Look.Tint.None();
    }
    if (!FLOWERBEDS.contains(name) || index == 1) {
      if (GRASS.contains(name)) {
        return new Look.Tint.ByBiome(Look.Kind.GRASS);
      } else if (FOLIAGE.contains(name)) {
        return new Look.Tint.ByBiome(Look.Kind.FOLIAGE);
      } else if (name.equals("leaf_litter")) {
        return new Look.Tint.ByBiome(Look.Kind.DRY_FOLIAGE);
      } else if (name.equals("water_cauldron")) {
        return new Look.Tint.ByBiome(Look.Kind.WATER);
      }
    }
    BlockTintSource source = colors.getTintSource(state, index);
    return source == null
        ? new Look.Tint.None()
        : new Look.Tint.Fixed(source.color(state) & 0xffffff);
  }
}
