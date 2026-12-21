package rules_fabric.tools;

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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/** Puts a mod's classes and files in one jar, after checking that fabric.mod.json only names what is there. */
public final class PackMod {
  private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

  /** One time for every file, so that the same input always gives the same jar. */
  private static final LocalDateTime TIME = LocalDateTime.of(1980, 2, 1, 0, 0);

  /** Something in the mod that its author has to fix. */
  private static final class Mistake extends Exception {
    private static final long serialVersionUID = 1L;

    Mistake(String message) {
      super(message);
    }
  }

  private final TreeMap<String, byte[]> files = new TreeMap<>();

  private PackMod() {}

  public static void main(String[] args) throws IOException {
    try {
      new PackMod().run(Files.readAllLines(Path.of(args[0])));
    } catch (Mistake e) {
      System.err.println("error: " + e.getMessage());
      System.exit(1);
    }
  }

  private void run(List<String> args) throws IOException, Mistake {
    Path out = null;
    Path manifest = null;
    String version = "";
    List<Path> nested = new ArrayList<>();
    for (int i = 0; i < args.size(); i += 2) {
      String value = args.get(i + 1);
      switch (args.get(i)) {
        case "--out" -> out = Path.of(value);
        case "--version" -> version = value;
        case "--manifest" -> manifest = Path.of(value);
        case "--jar" -> addClasses(Path.of(value));
        case "--nested" -> nested.add(Path.of(value));
        case "--resource" -> {
          int at = value.indexOf('=');
          add(value.substring(0, at), Files.readAllBytes(Path.of(value.substring(at + 1))));
        }
        default -> throw new IllegalArgumentException(args.get(i));
      }
    }
    JsonObject mod = parse("fabric.mod.json", Files.readString(manifest).replace("${version}", version));
    check(mod, version);
    for (Path jar : nested) nest(mod, jar);
    add("fabric.mod.json", (GSON.toJson(mod) + "\n").getBytes(StandardCharsets.UTF_8));
    try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(out))) {
      put(zip, "META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\n\r\n".getBytes(StandardCharsets.UTF_8));
      for (var e : files.entrySet()) put(zip, e.getKey(), e.getValue());
    }
  }

  private void add(String name, byte[] content) throws Mistake {
    if (files.putIfAbsent(name, content) != null) throw new Mistake("two files would be " + name + " in the jar");
  }

  private void addClasses(Path jar) throws IOException, Mistake {
    try (ZipFile zip = new ZipFile(jar.toFile())) {
      for (ZipEntry e : zip.stream().toList()) {
        if (e.isDirectory() || e.getName().equals("META-INF/MANIFEST.MF")) continue;
        add(e.getName(), zip.getInputStream(e).readAllBytes());
      }
    }
  }

  private static JsonObject parse(String name, String text) throws Mistake {
    try {
      JsonObject o = GSON.fromJson(text, JsonObject.class);
      if (o == null) throw new Mistake(name + " is empty");
      return o;
    } catch (JsonParseException e) {
      throw new Mistake(name + " isn't valid JSON: " + e.getMessage());
    }
  }

  private static String text(JsonObject o, String field) {
    return o.has(field) && o.get(field).isJsonPrimitive() ? o.get(field).getAsString() : "";
  }

  private void check(JsonObject mod, String version) throws Mistake {
    if (!text(mod, "schemaVersion").equals("1")) throw new Mistake("fabric.mod.json needs \"schemaVersion\": 1");
    if (!text(mod, "id").matches("[a-z][a-z0-9_-]{1,63}")) throw new Mistake("fabric.mod.json has no valid \"id\"");
    if (!text(mod, "version").equals(version)) {
      throw new Mistake("fabric.mod.json needs \"version\": \"${version}\", so that the version is set in one place");
    }
    if (!mod.has("depends") || !mod.getAsJsonObject("depends").has("minecraft")) {
      throw new Mistake("fabric.mod.json doesn't say which Minecraft it needs, under \"depends\"");
    }
    if (mod.has("jars")) throw new Mistake("leave \"jars\" out of fabric.mod.json: `nested` fills it in");
    if (mod.has("entrypoints")) {
      for (var kind : mod.getAsJsonObject("entrypoints").entrySet()) {
        for (JsonElement e : kind.getValue().getAsJsonArray()) {
          String name = e.isJsonObject() ? text(e.getAsJsonObject(), "value") : e.getAsString();
          needClass(name.split("::")[0], "fabric.mod.json", "a \"" + kind.getKey() + "\" entry point");
        }
      }
    }
    if (mod.has("mixins")) {
      for (JsonElement e : mod.getAsJsonArray("mixins")) {
        checkMixins(e.isJsonObject() ? text(e.getAsJsonObject(), "config") : e.getAsString());
      }
    }
    if (!text(mod, "icon").isEmpty()) needFile(text(mod, "icon"), "the icon");
    if (mod.has("accessWidener")) needFile(text(mod, "accessWidener"), "the access widener");
  }

  private void checkMixins(String config) throws Mistake {
    needFile(config, "a mixin config");
    JsonObject mixins = parse(config, new String(files.get(config), StandardCharsets.UTF_8));
    for (String side : List.of("mixins", "client", "server")) {
      if (!mixins.has(side)) continue;
      for (JsonElement name : mixins.getAsJsonArray(side)) needClass(text(mixins, "package") + "." + name.getAsString(), config, "a mixin");
    }
  }

  private void needClass(String name, String where, String what) throws Mistake {
    if (!files.containsKey(name.replace('.', '/') + ".class")) {
      throw new Mistake(where + " names " + name + " as " + what + ", but the mod has no such class");
    }
  }

  private void needFile(String name, String what) throws Mistake {
    if (!files.containsKey(name)) throw new Mistake("fabric.mod.json names " + name + " as " + what + ", but the mod has no such file");
  }

  private void nest(JsonObject mod, Path jar) throws IOException, Mistake {
    try (ZipFile zip = new ZipFile(jar.toFile())) {
      if (zip.getEntry("fabric.mod.json") == null) throw new Mistake("nested jar " + jar.getFileName() + " has no fabric.mod.json, so Fabric wouldn't load it");
    }
    String name = "META-INF/jars/" + jar.getFileName();
    add(name, Files.readAllBytes(jar));
    if (!mod.has("jars")) mod.add("jars", new JsonArray());
    JsonObject entry = new JsonObject();
    entry.addProperty("file", name);
    mod.getAsJsonArray("jars").add(entry);
  }

  private static void put(ZipOutputStream zip, String name, byte[] content) throws IOException {
    ZipEntry entry = new ZipEntry(name);
    entry.setTimeLocal(TIME);
    if (name.endsWith(".jar")) { // already packed, and the loader reads it faster this way
      CRC32 crc = new CRC32();
      crc.update(content);
      entry.setMethod(ZipEntry.STORED);
      entry.setSize(content.length);
      entry.setCrc(crc.getValue());
    }
    zip.putNextEntry(entry);
    zip.write(content);
    zip.closeEntry();
  }
}
