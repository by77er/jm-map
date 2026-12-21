package sharedmap.game;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Fluid;
import sharedmap.format.Layer;

/**
 * Checks what arrived against the server's own world, by a simpler rule than the mod's: columns
 * whose top is a full block or water.
 */
final class CompareLand {
  private int solid;
  private int water;
  private int wrongBiomes;
  private final Set<String> wrong = new HashSet<>();

  private CompareLand() {}

  static void check(TestDedicatedServerContext server, Received got) {
    Map<Long, Chunk> newest = new HashMap<>();
    got.in(Dimension.OVERWORLD)
        .filter(c -> c.layers().stream().anyMatch(Received::isSurface))
        .forEach(c -> newest.put(Player.key(c.cx(), c.cz()), c));
    var compare = new CompareLand();
    server.runOnServer(s -> newest.values().forEach(c -> compare.chunk(s.overworld(), c)));
    int all = compare.solid + compare.water;
    Player.LOG.info(
        "compared {} solid and {} water columns: {} differ, {} biomes differ {}",
        compare.solid,
        compare.water,
        compare.wrong.size(),
        compare.wrongBiomes,
        compare.wrong.stream().limit(5).toList());
    // Real land keeps changing a little: leaves fall, kelp grows, water flows.
    Player.check(
        all > 1000 && compare.wrong.size() <= all / 500 && compare.wrongBiomes == 0,
        "what arrived matches the server's world");
  }

  /** Checks that a surface is only sent again when something in it is different. */
  static void checkAllChanged(List<Layer> layers) {
    for (int n = 1; n < layers.size(); n++) {
      Player.check(
          !layers.get(n - 1).columns().equals(layers.get(n).columns()),
          "upload " + n + " of the same chunk brings something new");
    }
  }

  private void chunk(ServerLevel level, Chunk c) {
    LevelChunk real = level.getChunkSource().getChunkNow(c.cx(), c.cz());
    if (real == null) {
      return;
    }
    Layer surface = c.layers().stream().filter(Received::isSurface).findFirst().orElseThrow();
    for (int i = 0; i < Columns.COUNT; i++) {
      int x = c.cx() * 16 + (i & 15);
      int z = c.cz() * 16 + (i >> 4);
      int y = real.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
      column(level, real, new BlockPos(x, y, z), surface.columns(), i);
    }
  }

  private void column(ServerLevel level, LevelChunk real, BlockPos pos, Columns got, int i) {
    BlockState top = real.getBlockState(pos);
    String name = BlockStateParser.serialize(top);
    String found = pos.toShortString() + " " + name + ", got " + got.block(i) + " " + got.height(i);
    if (top.getBlock() instanceof LiquidBlock) {
      water++;
      if (got.fluid(i) == Fluid.NONE || got.height(i) + got.depth(i) != pos.getY()) {
        wrong.add(found);
      }
    } else if (top.isCollisionShapeFullBlock(level, pos)
        && !name.contains("glass")
        && top.getFluidState().isEmpty()) {
      solid++;
      if (!name.equals(got.block(i)) || got.height(i) != pos.getY()) {
        wrong.add(found);
      }
      String biome = level.getBiome(pos).unwrapKey().orElseThrow().identifier().toString();
      if (!biome.equals(got.biome(i))) {
        wrongBiomes++;
      }
    }
  }
}
