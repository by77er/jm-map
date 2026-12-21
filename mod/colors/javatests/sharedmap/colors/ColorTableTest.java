package sharedmap.colors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class ColorTableTest {
  private JsonObject table = new JsonObject();

  @BeforeEach
  void read() throws IOException {
    var file = Path.of(System.getProperty("colors", ""));
    table = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
  }

  private JsonObject block(String name) {
    return table.getAsJsonObject("blocks").getAsJsonObject("minecraft:" + name);
  }

  private String text(String block, String field) {
    return block(block).get(field).getAsString();
  }

  /** Worked out by the map's side from the game's textures, with a program of its own. */
  @ParameterizedTest
  @CsvSource({
    "dirt, 134, 96, 67",
    "gravel, 131, 127, 126",
    "obsidian, 15, 10, 24",
    "grass_block, 147, 147, 147",
    "acacia_leaves, 149, 148, 148"
  })
  void plainAverages(String block, int red, int green, int blue) {
    assertEquals(Look.hex(red << 16 | green << 8 | blue), text(block, "color"));
  }

  @Test
  void tintsAreKeptApart() {
    assertEquals("grass", text("grass_block", "tint"));
    assertEquals("foliage", text("oak_leaves", "tint"));
    assertEquals("water", text("water", "tint"));
    assertFalse(block("stone").has("tint"));
    assertEquals("80a755", text("birch_leaves", "fixed"));
    assertEquals("619961", text("spruce_leaves", "fixed"));
    assertFalse(block("birch_leaves").has("tint"));
    assertFalse(block("oak_leaves").has("fixed"));
  }

  @Test
  void clearThingsSaySo() {
    assertEquals(0, block("air").get("opacity").getAsDouble());
    assertTrue(block("glass").get("opacity").getAsDouble() < 0.5);
    assertEquals(1, block("stone").get("opacity").getAsDouble());
  }

  @Test
  void biomes() {
    JsonObject swamp = table.getAsJsonObject("biomes").getAsJsonObject("minecraft:swamp");
    assertEquals("6a7039", swamp.get("grass").getAsString());
    JsonObject plains = table.getAsJsonObject("biomes").getAsJsonObject("minecraft:plains");
    assertEquals("91bd59", plains.get("grass").getAsString());
    assertEquals("77ab2f", plains.get("foliage").getAsString());
  }
}
