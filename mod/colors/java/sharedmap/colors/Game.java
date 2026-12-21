package sharedmap.colors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.world.level.block.Block;

/** Files in the game's own jar. */
final class Game {
  private Game() {}

  static InputStream open(String path) {
    InputStream in = Block.class.getResourceAsStream("/" + path);
    if (in == null) {
      throw new IllegalArgumentException("not in the game: " + path);
    }
    return in;
  }

  static JsonObject json(String path) {
    try (var in = new InputStreamReader(open(path), StandardCharsets.UTF_8)) {
      return JsonParser.parseReader(in).getAsJsonObject();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The names of the JSON files in a folder, without their ending, sorted. */
  static List<String> list(String folder) {
    try {
      URI jar = Block.class.getProtectionDomain().getCodeSource().getLocation().toURI();
      try (FileSystem files = FileSystems.newFileSystem(Path.of(jar));
          Stream<Path> all = Files.list(files.getPath(folder))) {
        return all.map(p -> p.getFileName().toString())
            .filter(n -> n.endsWith(".json"))
            .map(n -> n.substring(0, n.length() - ".json".length()))
            .sorted()
            .toList();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } catch (URISyntaxException e) {
      throw new IllegalStateException(e);
    }
  }

  static String withoutNamespace(String id) {
    return id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
  }

  static double[] numbers(JsonArray a) {
    return a.asList().stream().mapToDouble(e -> e.getAsDouble()).toArray();
  }
}
