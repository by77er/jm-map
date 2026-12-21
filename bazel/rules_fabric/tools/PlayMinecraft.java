package rules_fabric.tools;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/** Starts the game with some mods, offline, in a folder of its own. Exits with the game's exit code. */
public final class PlayMinecraft {
  private static final String ASSETS = "https://resources.download.minecraft.net/";
  private static final int DOWNLOADS_AT_ONCE = 16;

  /** A new game first asks about accessibility, and waits for an answer. */
  private static final String TEST_SETTINGS =
      """
      onboardAccessibility:false
      skipMultiplayerWarning:true
      joinedFirstServer:true
      tutorialStep:none
      pauseOnLostFocus:false
      enableVsync:false
      """;

  /** Each option with the values that follow it. */
  private final Map<String, List<String>> options = new HashMap<>();

  private PlayMinecraft() {}

  public static void main(String[] args) throws Exception {
    PlayMinecraft p = new PlayMinecraft();
    List<String> values = new ArrayList<>();
    for (String a : args) {
      if (a.startsWith("--")) p.options.put(a, values = new ArrayList<>());
      else values.add(a);
    }
    System.exit(p.play());
  }

  private Path path(String option) {
    return Path.of(options.get(option).getFirst());
  }

  private int play() throws Exception {
    Properties about = new Properties();
    try (var in = Files.newBufferedReader(path("--game"))) {
      about.load(in);
    }
    Path cache = Path.of(System.getProperty("user.home"), ".cache", "rules_fabric");
    Path assets = cache.resolve("assets");
    fetchAssets(assets, about.getProperty("assets"));

    String testFolder = System.getenv("TEST_TMPDIR");
    Path run = testFolder == null ? cache.resolve("run").resolve(options.get("--folder").getFirst()) : Path.of(testFolder, "game");
    Path mods = Files.createDirectories(run.resolve("mods"));
    try (var old = Files.list(mods)) {
      for (Path p : old.toList()) Files.delete(p);
    }
    for (String m : options.get("--mods")) Files.copy(Path.of(m), mods.resolve(Path.of(m).getFileName()));

    Path settings = run.resolve("options.txt");
    if (testFolder != null && !Files.exists(settings)) Files.writeString(settings, TEST_SETTINGS);

    List<String> classpath = new ArrayList<>();
    for (String jar : options.get("--classpath")) classpath.add(Path.of(jar).toRealPath().toString());
    classpath.add(path("--client").toRealPath().toString());

    List<String> command = new ArrayList<>();
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("mac")) command.add("-XstartOnFirstThread");
    command.addAll(List.of("-XX:StackShadowPages=32", "--enable-native-access=ALL-UNNAMED", "--add-exports", "java.base/jdk.internal.misc=ALL-UNNAMED"));
    command.addAll(options.get("--jvm"));
    command.addAll(List.of("-cp", String.join(File.pathSeparator, classpath), about.getProperty("main")));
    command.addAll(List.of("--version", about.getProperty("minecraft"), "--gameDir", run.toString()));
    command.addAll(List.of("--assetsDir", assets.toString(), "--assetIndex", about.getProperty("assets")));
    command.addAll(List.of("--username", "Player0", "--accessToken", "0"));
    Process game = new ProcessBuilder(command).directory(run.toFile()).inheritIO().start();
    Runtime.getRuntime().addShutdownHook(new Thread(game::destroyForcibly));
    int code = game.waitFor();
    String outputs = System.getenv("TEST_UNDECLARED_OUTPUTS_DIR");
    if (outputs != null) {
      for (String kept : List.of("logs", "screenshots", "crash-reports")) copyFolder(run.resolve(kept), Path.of(outputs, kept));
    }
    return code;
  }

  private static void copyFolder(Path from, Path to) throws IOException {
    if (!Files.isDirectory(from)) return;
    Files.createDirectories(to);
    try (var files = Files.list(from)) {
      for (Path f : files.filter(Files::isRegularFile).toList()) Files.copy(f, to.resolve(f.getFileName()));
    }
  }

  /** Language files, fonts and so on, and sounds if asked for. Each is named by its SHA-1, which is checked. */
  private void fetchAssets(Path to, String index) throws Exception {
    Files.createDirectories(to.resolve("indexes"));
    String list = Files.readString(path("--assets"));
    Files.writeString(to.resolve("indexes").resolve(index + ".json"), list);
    JsonObject objects = new Gson().fromJson(list, JsonObject.class).getAsJsonObject("objects");
    Semaphore atOnce = new Semaphore(DOWNLOADS_AT_ONCE);
    try (HttpClient http = HttpClient.newHttpClient();
        var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<?>> all = new ArrayList<>();
      for (var e : objects.entrySet()) {
        String sha1 = e.getValue().getAsJsonObject().get("hash").getAsString();
        Path file = to.resolve("objects").resolve(sha1.substring(0, 2)).resolve(sha1);
        if (Files.exists(file) || e.getKey().endsWith(".ogg") && !options.containsKey("--sounds")) continue;
        all.add(
            threads.submit(
                () -> {
                  atOnce.acquire();
                  try {
                    fetch(http, sha1, file);
                  } finally {
                    atOnce.release();
                  }
                  return null;
                }));
      }
      if (!all.isEmpty()) System.err.println("Downloading " + all.size() + " game assets from Mojang, this once");
      for (Future<?> f : all) {
        try {
          f.get();
        } catch (ExecutionException e) {
          throw new IOException("A game asset couldn't be downloaded", e.getCause());
        }
      }
    }
  }

  private static void fetch(HttpClient http, String sha1, Path file) throws IOException, InterruptedException, NoSuchAlgorithmException {
    HttpRequest ask = HttpRequest.newBuilder(URI.create(ASSETS + sha1.substring(0, 2) + "/" + sha1)).build();
    HttpResponse<byte[]> answer = http.send(ask, HttpResponse.BodyHandlers.ofByteArray());
    String got = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(answer.body()));
    if (answer.statusCode() != 200 || !got.equals(sha1)) throw new IOException("asset " + sha1 + ": status " + answer.statusCode() + ", SHA-1 " + got);
    Files.createDirectories(file.getParent());
    Path part = Files.createTempFile(file.getParent(), "part", "");
    Files.write(part, answer.body());
    Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
  }
}
