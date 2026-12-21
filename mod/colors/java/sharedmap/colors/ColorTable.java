package sharedmap.colors;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.SharedConstants;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Makes the map's colour table from the game itself: the average colour of each block state from
 * above, and the tints of each biome. No picture from the game ends up in it.
 */
public final class ColorTable {
  private ColorTable() {}

  /** Writes it to the file named by the only argument. */
  public static void main(String[] args) throws IOException {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    var root = new JsonObject();
    root.addProperty("game", SharedConstants.getCurrentVersion().name());
    root.addProperty("states", Block.BLOCK_STATE_REGISTRY.size());
    root.add("blocks", blocks());
    root.add("biomes", new BiomeColors().all());
    // A line for each entry, so that the difference between two versions can be read.
    String text = root.toString().replace("},\"minecraft", "},\n\"minecraft");
    Files.writeString(Path.of(args[0]), text + "\n");
  }

  /** Each block once, for its usual state, and again for each state that looks different. */
  private static JsonObject blocks() {
    var looks = new BlockLooks();
    var out = new JsonObject();
    for (Block block : BuiltInRegistries.BLOCK) {
      Look usual = looks.of(block.defaultBlockState());
      out.add(BuiltInRegistries.BLOCK.getKey(block).toString(), usual.json());
      for (BlockState state : block.getStateDefinition().getPossibleStates()) {
        Look look = looks.of(state);
        if (!look.equals(usual)) {
          out.add(BlockStateParser.serialize(state), look.json());
        }
      }
    }
    return out;
  }
}
