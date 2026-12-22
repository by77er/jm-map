package sharedmap.game;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.SharedMapMod;
import sharedmap.format.Dimension;
import sharedmap.testkit.FakeMapServer;
import sharedmap.upload.Link;
import sharedmap.upload.Settings;
import sharedmap.upload.Standing;
import sharedmap.upload.Status;

/** The game with the mod in it, and what a player would do with it. */
record Player(ClientGameTestContext game) {
  static final Logger LOG = LoggerFactory.getLogger("SCENARIO");
  static final int PORT = Integer.getInteger("sharedmap.port", 25605);

  /** Longer than chunks wait in memory before they are sent. */
  private static final long PATIENCE = 90_000_000_000L;

  static SharedMapMod mod() {
    return SharedMapMod.started().orElseThrow();
  }

  /** The test player's Minecraft name, which goes to the map with the code. */
  String name() {
    return game.computeOnClient(c -> c.getUser().getName());
  }

  static Status status() {
    return mod().courier().status();
  }

  static boolean isCollecting() {
    return status().collecting().isPresent();
  }

  static boolean isStoredOnDisk() {
    Path waiting = FabricLoader.getInstance().getGameDir().resolve("sharedmap/waiting");
    if (!Files.exists(waiting)) {
      return false;
    }
    try (Stream<Path> all = Files.walk(waiting)) {
      return all.anyMatch(Files::isRegularFile);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  void use(String address, String key) {
    Settings s = status().settings().withAddress(address).withKey(key);
    mod().courier().configure(s);
    until("the settings are in use", () -> status().settings().equals(s));
  }

  void use(FakeMapServer map, String key) {
    use(map.address(), key);
  }

  static void check(boolean ok, String what) {
    if (!ok) {
      throw new AssertionError("Failed: " + what);
    }
    LOG.info("ok: {}", what);
  }

  void until(String what, BooleanSupplier ok) {
    until(what, ok, PATIENCE);
  }

  void until(String what, BooleanSupplier ok, long patienceNanos) {
    long end = System.nanoTime() + patienceNanos;
    while (!ok.getAsBoolean()) {
      if (System.nanoTime() > end) {
        game.takeScreenshot("failed");
        throw new AssertionError("Never happened: " + what + ". " + status());
      }
      game.waitTicks(5);
    }
    LOG.info("ok: {}", what);
  }

  void untilStopped(Link.Reason why) {
    until("stops for " + why, () -> status().link().equals(new Link.Stopped(why)));
  }

  void untilCollecting() {
    until("this server is recorded", Player::isCollecting);
  }

  void untilNotAccepted() {
    until(
        "the map doesn't accept this server",
        () -> status().standing() instanceof Standing.NotAccepted);
  }

  /** A real server on this computer. The user has accepted Minecraft's EULA for those. */
  TestDedicatedServerContext server(boolean flat) {
    try {
      Path eula = FabricLoader.getInstance().getGameDir().resolve("eula.txt");
      Files.writeString(eula, "eula=true\n");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    var p = new Properties();
    p.setProperty("server-ip", "127.0.0.1");
    p.setProperty("server-port", Integer.toString(PORT));
    p.setProperty("max-players", "5"); // as it can take a while to notice that someone left
    p.setProperty("view-distance", "8");
    p.setProperty("simulation-distance", "4");
    p.setProperty("level-seed", "1");
    p.setProperty("level-type", "minecraft:normal");
    p.setProperty("generate-structures", "true");
    p.setProperty("spawn-protection", "0");
    return game.worldBuilder().setUseConsistentSettings(flat).createServer(p);
  }

  /** Asks until the client is there: a server ignores a teleport too soon after another. */
  void go(TestDedicatedServerContext server, Dimension d, int y) {
    until(
        "the player is in " + d,
        () -> {
          if (dimension().equals(Optional.of(d))) {
            return true;
          }
          server.runCommand("execute in " + d.id() + " run tp @a 0 " + y + " 0");
          game.waitTicks(40);
          return false;
        });
  }

  private Optional<Dimension> dimension() {
    return game.computeOnClient(c ->
        Optional.ofNullable(c.level)
            .flatMap(l -> Dimension.of(l.dimension().identifier().toString())));
  }

  /** Whether the surface of every chunk around the player has arrived. */
  boolean allArrived(Received got) {
    Set<Long> missing =
        game.computeOnClient(c ->
            around(
                Objects.requireNonNull(c.level), Objects.requireNonNull(c.player).blockPosition()));
    got.in(Dimension.OVERWORLD).forEach(c -> missing.remove(key(c.cx(), c.cz())));
    return missing.isEmpty();
  }

  static long key(int cx, int cz) {
    return (long) cx << 32 | (cz & 0xffffffffL);
  }

  private static Set<Long> around(ClientLevel level, BlockPos at) {
    int middleX = at.getX() >> 4;
    int middleZ = at.getZ() >> 4;
    Set<Long> out = new HashSet<>();
    for (int cx = middleX - 6; cx <= middleX + 6; cx++) {
      for (int cz = middleZ - 6; cz <= middleZ + 6; cz++) {
        if (level.getChunkSource().hasChunk(cx, cz)) {
          out.add(key(cx, cz));
        }
      }
    }
    return out;
  }

  void picture(String name) {
    game.setScreen(() -> mod().settingsScreen(null));
    game.waitTicks(5);
    game.takeScreenshot(name);
    game.setScreen(() -> null);
    game.waitTick();
  }

  void measured(String when) {
    LOG.info("MEASURED {}: {}", when, Meter.GAME_THREAD.report());
    Meter.GAME_THREAD.reset();
  }
}
