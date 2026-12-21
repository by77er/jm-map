package sharedmap.colors;

import com.google.gson.JsonObject;
import java.util.HexFormat;

/** What the table says about one block state. */
record Look(int color, double opacity, Tint tint) {
  static final Look INVISIBLE = new Look(0, 0, new Tint.None());

  /** What the game multiplies a texture with. */
  sealed interface Tint {
    record None() implements Tint {}

    /** Depends on the biome. */
    record ByBiome(Kind kind) implements Tint {}

    /** The same everywhere. */
    record Fixed(int color) implements Tint {}
  }

  enum Kind {
    GRASS("grass"),
    FOLIAGE("foliage"),
    DRY_FOLIAGE("dry_foliage"),
    WATER("water");

    private final String id;

    Kind(String id) {
      this.id = id;
    }
  }

  static String hex(int rgb) {
    return HexFormat.of().toHexDigits(rgb & 0xffffff, 6);
  }

  JsonObject json() {
    var o = new JsonObject();
    o.addProperty("color", hex(color));
    o.addProperty("opacity", Math.round(opacity * 100) / 100.0);
    switch (tint) {
      case Tint.None() -> {}
      case Tint.ByBiome(Kind kind) -> o.addProperty("tint", kind.id);
      case Tint.Fixed(int fixed) -> o.addProperty("fixed", hex(fixed));
    }
    return o;
  }
}
