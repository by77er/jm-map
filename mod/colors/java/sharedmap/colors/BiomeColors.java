package sharedmap.colors;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** The grass, leaf and water colours of each biome, from its file and the game's colour maps. */
final class BiomeColors {
  private static final String FOLDER = "data/minecraft/worldgen/biome";

  private final Textures textures = new Textures();

  JsonObject all() {
    var out = new JsonObject();
    for (String name : Game.list(FOLDER)) {
      out.add("minecraft:" + name, of(Game.json(FOLDER + "/" + name + ".json")));
    }
    return out;
  }

  private JsonObject of(JsonObject biome) {
    double heat = Math.clamp(biome.get("temperature").getAsDouble(), 0, 1);
    double rain = Math.clamp(biome.get("downfall").getAsDouble(), 0, 1) * heat;
    JsonObject effects = biome.getAsJsonObject("effects");
    var out = new JsonObject();
    int grass = modified(effects, ownOrUsual(effects, "grass", heat, rain));
    out.addProperty("grass", Look.hex(grass));
    out.addProperty("foliage", Look.hex(ownOrUsual(effects, "foliage", heat, rain)));
    out.addProperty("dry_foliage", Look.hex(ownOrUsual(effects, "dry_foliage", heat, rain)));
    out.addProperty("water", Look.hex(color(effects.get("water_color"))));
    return out;
  }

  /** The biome's own colour, or else the one its heat and rain give. */
  private int ownOrUsual(JsonObject effects, String what, double heat, double rain) {
    String own = what + "_color";
    if (effects.has(own)) {
      return color(effects.get(own));
    }
    return textures.pixel("colormap/" + what, (int) ((1 - heat) * 255), (int) ((1 - rain) * 255));
  }

  /** These two are in the game's code and not in its files. */
  private static int modified(JsonObject effects, int grass) {
    if (!effects.has("grass_color_modifier")) {
      return grass;
    }
    return switch (effects.get("grass_color_modifier").getAsString()) {
      case "dark_forest" -> ((grass & 0xfefefe) + 0x28340a) >> 1;
      case "swamp" -> 0x6a7039;
      default -> grass;
    };
  }

  private static int color(JsonElement e) {
    return e.getAsJsonPrimitive().isString()
        ? Integer.parseInt(e.getAsString().substring(1), 16)
        : e.getAsInt() & 0xffffff;
  }
}
