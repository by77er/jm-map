package sharedmap.capture;

import java.util.Arrays;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.AttachedStemBlock;
import net.minecraft.world.level.block.BaseCoralPlantTypeBlock;
import net.minecraft.world.level.block.BaseTorchBlock;
import net.minecraft.world.level.block.BigDripleafStemBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ButtonBlock;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.GrowingPlantBlock;
import net.minecraft.world.level.block.HangingMossBlock;
import net.minecraft.world.level.block.HangingRootsBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.MultifaceBlock;
import net.minecraft.world.level.block.NetherWartBlock;
import net.minecraft.world.level.block.PitcherCropBlock;
import net.minecraft.world.level.block.SignBlock;
import net.minecraft.world.level.block.SporeBlossomBlock;
import net.minecraft.world.level.block.StemBlock;
import net.minecraft.world.level.block.SugarCaneBlock;
import net.minecraft.world.level.block.TripWireBlock;
import net.minecraft.world.level.block.VegetationBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jspecify.annotations.Nullable;
import sharedmap.format.Fluid;

/** What the map needs to know of each block state, worked out once. Belongs to one thread. */
final class BlockFacts {
  /** One state's facts. The faces are as in {@link Flood.Space#faces}. */
  private record Facts(String name, Fluid fluid, boolean skipped, boolean tree, int faces) {}

  private @Nullable Facts[] known = new @Nullable Facts[1 << 15];

  private Facts of(BlockState s) {
    int id = Block.BLOCK_STATE_REGISTRY.getId(s);
    if (id >= known.length) {
      known = Arrays.copyOf(known, Math.max(id + 1, known.length * 2));
    }
    Facts f = known[id];
    if (f == null) {
      f = workOut(s);
      known[id] = f;
    }
    return f;
  }

  /** The full state, such as {@code minecraft:oak_log[axis=y]}. */
  String name(BlockState s) {
    return of(s).name;
  }

  /** Water or lava you can see down through, with the plants in it. */
  Fluid fluid(BlockState s) {
    return of(s).fluid;
  }

  /** Counts as air. Also true of plants in water, so ask about the fluid first. */
  boolean isSkipped(BlockState s) {
    return of(s).skipped;
  }

  /** Leaves and logs. */
  boolean isTree(BlockState s) {
    return of(s).tree;
  }

  int faces(BlockState s) {
    return of(s).faces;
  }

  private static Facts workOut(BlockState s) {
    boolean liquid = s.getBlock() instanceof LiquidBlock;
    boolean skipped = !liquid && isLikeAir(s);
    return new Facts(
        BlockStateParser.serialize(s),
        liquid || skipped ? fluidIn(s) : Fluid.NONE,
        skipped,
        s.is(BlockTags.LEAVES) || s.is(BlockTags.LOGS),
        facesOf(s));
  }

  private static Fluid fluidIn(BlockState s) {
    if (s.getFluidState().isEmpty()) {
      return Fluid.NONE;
    }
    return s.is(Blocks.LAVA) ? Fluid.LAVA : Fluid.WATER;
  }

  private static int facesOf(BlockState s) {
    if (!s.canOcclude()) {
      return 0;
    }
    int out = 0;
    for (Direction d : Direction.values()) {
      VoxelShape shape = s.getFaceOcclusionShape(d);
      if (shape == Shapes.block()
          || !Shapes.joinIsNotEmpty(Shapes.block(), shape, BooleanOp.ONLY_FIRST)) {
        out |= 1 << d.ordinal();
      } else if (!shape.isEmpty()) {
        out |= 1 << (Flood.PARTLY + d.ordinal());
      }
    }
    return out;
  }

  /** The protocol's list of blocks that count as air. */
  private static boolean isLikeAir(BlockState s) {
    Block b = s.getBlock();
    if (s.isAir()
        || b == Blocks.BARRIER
        || b == Blocks.LIGHT
        || b == Blocks.STRUCTURE_VOID
        || b == Blocks.MOVING_PISTON) {
      return true;
    }
    String name = BuiltInRegistries.BLOCK.getKey(b).getPath();
    if (name.endsWith("glass") || name.endsWith("glass_pane") || isFixture(b)) {
      return true;
    }
    return !isCrop(b)
        && isPlant(b)
        && s.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty();
  }

  private static boolean isFixture(Block b) {
    return b instanceof BaseTorchBlock
        || b instanceof LeverBlock
        || b instanceof ButtonBlock
        || b instanceof TripWireBlock
        || b instanceof SignBlock;
  }

  private static boolean isCrop(Block b) {
    return b instanceof CropBlock
        || b instanceof StemBlock
        || b instanceof AttachedStemBlock
        || b instanceof NetherWartBlock
        || b instanceof PitcherCropBlock;
  }

  private static boolean isPlant(Block b) {
    return b instanceof VegetationBlock
        || b instanceof VineBlock
        || b instanceof SugarCaneBlock
        || b instanceof GrowingPlantBlock
        || b instanceof MultifaceBlock
        || b instanceof HangingMossBlock
        || b instanceof HangingRootsBlock
        || b instanceof SporeBlossomBlock
        || b instanceof BigDripleafStemBlock
        || b instanceof BaseCoralPlantTypeBlock
        || b == Blocks.BUBBLE_COLUMN;
  }
}
