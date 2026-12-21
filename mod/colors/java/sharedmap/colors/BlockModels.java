package sharedmap.colors;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;

/** Reads block models from the game's files and gives the faces of each block state. */
final class BlockModels {
  /** One face of a box in a model, as it's turned in the world. Up is a normal of 1. */
  record Face(Box box, int normalY, String texture, Textures.Area area, int tintIndex) {}

  /** Seen from above, in sixteenths of a block. */
  record Box(double left, double back, double right, double front, double top) {}

  private record Model(Map<String, JsonElement> textures, List<JsonElement> boxes) {
    static final Model EMPTY = new Model(Map.of(), List.of());
  }

  private record Turned(String model, int aroundX, int aroundY) {}

  private enum Side {
    DOWN("down", new Point(0, -1, 0)),
    UP("up", new Point(0, 1, 0)),
    NORTH("north", new Point(0, 0, -1)),
    SOUTH("south", new Point(0, 0, 1)),
    WEST("west", new Point(-1, 0, 0)),
    EAST("east", new Point(1, 0, 0));

    private final String id;
    private final Point normal;

    Side(String id, Point normal) {
      this.id = id;
      this.normal = normal;
    }

    /** What part of the texture a face shows if the model doesn't say. */
    Textures.Area usual(double[] a, double[] b) {
      return switch (this) {
        case DOWN, UP -> Textures.Area.between(a[0], a[2], b[0], b[2]);
        case NORTH, SOUTH -> Textures.Area.between(a[0], 16 - b[1], b[0], 16 - a[1]);
        case WEST, EAST -> Textures.Area.between(a[2], 16 - b[1], b[2], 16 - a[1]);
      };
    }
  }

  private record Point(double x, double y, double z) {
    static Point fromMiddle(double[] p) {
      return new Point(p[0] - 8, p[1] - 8, p[2] - 8);
    }

    Point turn(Turned by) {
      Point p = this;
      for (int i = 0; i < by.aroundX / 90; i++) {
        p = new Point(p.x, p.z, -p.y);
      }
      for (int i = 0; i < by.aroundY / 90; i++) {
        p = new Point(-p.z, p.y, p.x);
      }
      return p;
    }
  }

  private final Map<String, Model> models = new HashMap<>();
  private final Map<String, JsonObject> states = new HashMap<>();

  List<Face> faces(BlockState state) {
    List<Face> out = new ArrayList<>();
    for (Turned part : parts(state)) {
      Model model = model(part.model);
      model.boxes.forEach(box -> addBox(out, model, part, box.getAsJsonObject()));
    }
    return out;
  }

  private static void addBox(List<Face> out, Model model, Turned part, JsonObject box) {
    double[] from = Game.numbers(box.getAsJsonArray("from"));
    double[] to = Game.numbers(box.getAsJsonArray("to"));
    Box seen = box(Point.fromMiddle(from).turn(part), Point.fromMiddle(to).turn(part));
    JsonObject faces = box.getAsJsonObject("faces");
    for (Side side : Side.values()) {
      if (faces.has(side.id)) {
        JsonObject face = faces.getAsJsonObject(side.id);
        var up = (int) Math.round(side.normal.turn(part).y);
        int tint = face.has("tintindex") ? face.get("tintindex").getAsInt() : -1;
        texture(model, face.get("texture").getAsString())
            .map(t -> new Face(seen, up, t, area(side, face, from, to), tint))
            .ifPresent(out::add);
      }
    }
  }

  private static Box box(Point a, Point b) {
    return new Box(
        Math.min(a.x, b.x) + 8,
        Math.min(a.z, b.z) + 8,
        Math.max(a.x, b.x) + 8,
        Math.max(a.z, b.z) + 8,
        Math.max(a.y, b.y) + 8);
  }

  private static Textures.Area area(Side side, JsonObject face, double[] from, double[] to) {
    if (!face.has("uv")) {
      return side.usual(from, to);
    }
    double[] uv = Game.numbers(face.getAsJsonArray("uv"));
    return Textures.Area.between(uv[0], uv[1], uv[2], uv[3]);
  }

  /** Follows names such as "#side" until a file is found. Some models name one that isn't there. */
  private static Optional<String> texture(Model model, String name) {
    String at = name.startsWith("#") ? name : "#" + name;
    while (at.startsWith("#")) {
      JsonElement next = model.textures.get(at.substring(1));
      if (next == null) {
        return Optional.empty();
      }
      at = (next.isJsonObject() ? next.getAsJsonObject().get("sprite") : next).getAsString();
    }
    return Optional.of(Game.withoutNamespace(at));
  }

  /** With everything it takes from its parents. */
  private Model model(String id) {
    String name = Game.withoutNamespace(id);
    Model known = models.get(name);
    if (known != null) {
      return known;
    }
    Model made = name.startsWith("builtin/") ? Model.EMPTY : read(name);
    models.put(name, made);
    return made;
  }

  private Model read(String name) {
    JsonObject json = Game.json("assets/minecraft/models/" + name + ".json");
    Model parent = json.has("parent") ? model(json.get("parent").getAsString()) : Model.EMPTY;
    Map<String, JsonElement> textures = new HashMap<>(parent.textures);
    if (json.has("textures")) {
      textures.putAll(json.getAsJsonObject("textures").asMap());
    }
    return new Model(
        Map.copyOf(textures),
        json.has("elements") ? json.getAsJsonArray("elements").asList() : parent.boxes);
  }

  private List<Turned> parts(BlockState state) {
    String block = BuiltInRegistries.BLOCK.getKey(state.getBlock()).getPath();
    JsonObject json =
        states.computeIfAbsent(
            block, b -> Game.json("assets/minecraft/blockstates/" + b + ".json"));
    Map<String, String> properties = properties(state);
    if (json.has("variants")) {
      return json.getAsJsonObject("variants").entrySet().stream()
          .filter(v -> matches(v.getKey(), properties))
          .limit(1)
          .map(v -> turned(v.getValue()))
          .toList();
    }
    return json.getAsJsonArray("multipart").asList().stream()
        .map(JsonElement::getAsJsonObject)
        .filter(p -> !p.has("when") || applies(p.getAsJsonObject("when"), properties))
        .map(p -> turned(p.get("apply")))
        .toList();
  }

  /** Where the game picks one of several at random, the first. */
  private static Turned turned(JsonElement e) {
    JsonObject o = (e.isJsonArray() ? e.getAsJsonArray().get(0) : e).getAsJsonObject();
    return new Turned(
        o.get("model").getAsString(),
        o.has("x") ? o.get("x").getAsInt() : 0,
        o.has("y") ? o.get("y").getAsInt() : 0);
  }

  private static Map<String, String> properties(BlockState state) {
    String text = BlockStateParser.serialize(state);
    int start = text.indexOf('[');
    return start < 0 ? Map.of() : pairs(text.substring(start + 1, text.length() - 1));
  }

  private static Map<String, String> pairs(String text) {
    Map<String, String> out = new HashMap<>();
    for (String pair : text.split(",", -1)) {
      int equals = pair.indexOf('=');
      out.put(pair.substring(0, equals), pair.substring(equals + 1));
    }
    return out;
  }

  private static boolean matches(String variant, Map<String, String> properties) {
    return variant.isEmpty() || properties.entrySet().containsAll(pairs(variant).entrySet());
  }

  private static boolean applies(JsonObject when, Map<String, String> properties) {
    if (when.has("OR")) {
      return when.getAsJsonArray("OR").asList().stream()
          .anyMatch(w -> applies(w.getAsJsonObject(), properties));
    }
    if (when.has("AND")) {
      return when.getAsJsonArray("AND").asList().stream()
          .allMatch(w -> applies(w.getAsJsonObject(), properties));
    }
    return when.entrySet().stream()
        .allMatch(w -> isOneOf(properties.get(w.getKey()), w.getValue().getAsString()));
  }

  private static boolean isOneOf(@Nullable String value, String wanted) {
    boolean not = wanted.startsWith("!");
    List<String> any = Arrays.asList((not ? wanted.substring(1) : wanted).split("\\|", -1));
    return any.contains(value) != not;
  }
}
