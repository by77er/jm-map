package sharedmap.upload;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import sharedmap.format.WorldCode;
import sharedmap.threads.OffGameThread;

/**
 * What the map server last said about itself, kept so that recording works while it is away.
 *
 * @param server the address this is about, as typed
 */
record KnownMap(String server, Map<WorldCode, String> worlds) {
  static final KnownMap NONE = new KnownMap("", Map.of());

  KnownMap {
    worlds = Map.copyOf(worlds);
  }

  static KnownMap load(Path file) throws IOException {
    OffGameThread.check();
    if (!Files.exists(file)) {
      return NONE;
    }
    return JsonMapServer.json(new String(Files.readAllBytes(file), StandardCharsets.UTF_8))
        .map(KnownMap::read)
        .orElse(NONE);
  }

  private static KnownMap read(JsonObject o) {
    return new KnownMap(
        JsonMapServer.text(o, "server").orElse(""),
        JsonMapServer.worlds(o.get("worlds") instanceof JsonArray list ? list : List.of()));
  }

  void save(Path file) throws IOException {
    var list = new JsonArray();
    worlds.forEach((code, name) -> {
      var w = new JsonObject();
      w.addProperty("code", code.hex());
      w.addProperty("name", name);
      list.add(w);
    });
    var o = new JsonObject();
    o.addProperty("server", server);
    o.add("worlds", list);
    SafeFiles.write(file, o.toString().getBytes(StandardCharsets.UTF_8));
  }
}
