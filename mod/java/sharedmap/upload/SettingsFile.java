package sharedmap.upload;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.WorldCode;
import sharedmap.threads.OffGameThread;

/**
 * {@code config/sharedmap.json}. The key is in there as plain text, so its content is never logged.
 */
final class SettingsFile {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");
  private static final Gson GSON =
      new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

  private final Path path;

  SettingsFile(Path path) {
    this.path = path;
  }

  /** The saved settings. A file that can't be read is set aside, and the defaults are used. */
  Settings load() throws IOException {
    OffGameThread.check();
    if (!Files.exists(path)) {
      save(Settings.DEFAULT);
      return Settings.DEFAULT;
    }
    try {
      return read(GSON.fromJson(Files.readString(path), JsonObject.class));
    } catch (JsonParseException
        | ClassCastException
        | IllegalStateException
        | NumberFormatException
        | NullPointerException _) {
      // The parser's message can quote the file, key and all, so it isn't logged either.
      Path aside = path.resolveSibling(path.getFileName() + ".broken");
      LOG.warn("{} couldn't be read, so it is now {}", path.getFileName(), aside.getFileName());
      Files.move(path, aside, StandardCopyOption.REPLACE_EXISTING);
      return Settings.DEFAULT;
    }
  }

  private static Settings read(JsonObject o) {
    Settings s = Settings.DEFAULT;
    if (o.has("server")) {
      s = s.withAddress(o.get("server").getAsString());
    }
    if (o.has("key")) {
      s = s.withKey(o.get("key").getAsString());
    }
    if (o.has("switchedOff")) {
      for (JsonElement code : o.getAsJsonArray("switchedOff")) {
        Optional<WorldCode> server = WorldCode.parse(code.getAsString());
        if (server.isPresent()) {
          s = s.withServer(server.get(), false);
        }
      }
    }
    if (o.has("shareLocation")) {
      s = s.withShareLocation(o.get("shareLocation").getAsBoolean());
    }
    if (o.has("diskLimitMb")) {
      s = s.withDiskLimitMb(o.get("diskLimitMb").getAsInt());
    }
    if (o.has("uploadLimitKbPerSecond")) {
      s = s.withUploadLimitKb(o.get("uploadLimitKbPerSecond").getAsInt());
    }
    return s;
  }

  void save(Settings s) throws IOException {
    var o = new JsonObject();
    o.addProperty("server", s.address());
    o.addProperty("key", s.key());
    var off = new JsonArray();
    s.switchedOff().stream().map(WorldCode::hex).sorted().forEach(off::add);
    o.add("switchedOff", off);
    o.addProperty("shareLocation", s.shareLocation());
    o.addProperty("diskLimitMb", s.diskLimitMb());
    o.addProperty("uploadLimitKbPerSecond", s.uploadLimitKb());
    SafeFiles.write(path, (GSON.toJson(o) + "\n").getBytes(StandardCharsets.UTF_8));
  }
}
