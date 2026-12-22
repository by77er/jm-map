package sharedmap;

import com.mojang.realmsclient.dto.RealmsServer;
import java.net.URI;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import org.jspecify.annotations.Nullable;
import sharedmap.capture.Capture;
import sharedmap.capture.Scanner;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;
import sharedmap.ui.Commands;
import sharedmap.ui.Notices;
import sharedmap.ui.SettingsScreen;
import sharedmap.upload.Courier;
import sharedmap.upload.Releases;
import sharedmap.upload.Spot;

/** Starts the mod and connects its parts to the game. */
public final class SharedMapMod implements ClientModInitializer {
  // The game creates the mixins and Mod Menu's hook itself, so they need one place to look.
  private static final AtomicReference<@Nullable SharedMapMod> STARTED = new AtomicReference<>();

  private static final int POSITION_EVERY = 20;

  private final CurrentWorld currentWorld = new CurrentWorld();
  private final Courier courier;
  private final Scanner scanner;
  private final Capture capture;

  // Used on the game thread only.
  private Optional<ClientPacketListener> connection = Optional.empty();
  private Optional<WorldCode> world = Optional.empty();
  private int ticks;

  /** The player was seen dead, and hasn't come back yet. */
  private boolean dead;

  /** The player came back after dying, and no position has said so yet. */
  private boolean respawned;

  /** Whether GitHub was asked for a newer version yet, which happens once, at the first join. */
  private boolean askedForNewer;

  /** A newer version of the mod, once GitHub has said so. */
  private volatile Optional<Releases.Newer> newer = Optional.empty();

  public SharedMapMod() {
    Path game = FabricLoader.getInstance().getGameDir();
    Path settings = FabricLoader.getInstance().getConfigDir().resolve("sharedmap.json");
    courier =
        new Courier(
            game.resolve("sharedmap"),
            settings,
            Notices::show,
            () -> Minecraft.getInstance().getUser().getName());
    scanner = new Scanner(courier);
    capture = new Capture(scanner);
  }

  /** Empty until the mod has started. */
  public static Optional<SharedMapMod> started() {
    return Optional.ofNullable(STARTED.get());
  }

  @Override
  public void onInitializeClient() {
    STARTED.set(this);
    courier.start();
    scanner.start();
    ClientChunkEvents.CHUNK_LOAD.register(capture::chunkLoaded);
    ClientChunkEvents.CHUNK_UNLOAD.register(capture::chunkUnloaded);
    ClientTickEvents.END_CLIENT_TICK.register(this::tick);
    ClientLifecycleEvents.CLIENT_STOPPING.register(_ -> capture.leave());
    ClientCommandRegistrationCallback.EVENT.register(
        (dispatcher, _) -> Commands.register(dispatcher, this));
    // Whichever way the game ends, short of a crash, this saves what isn't sent yet.
    Runtime.getRuntime().addShutdownHook(new Thread(this::stop, "Shared Map goodbye"));
  }

  private void stop() {
    scanner.close();
    courier.close();
  }

  private void tick(Minecraft client) {
    noticeConnection(client);
    if (client.level != null && client.player != null) {
      Optional<WorldCode> recording = recording();
      capture.tick(client.level, client.player, recording);
      noticeDeath(client.player);
      if (recording.isPresent() && ++ticks % POSITION_EVERY == 0) {
        position(client.level, client.player);
      }
    }
  }

  private void noticeDeath(LocalPlayer player) {
    if (player.isDeadOrDying()) {
      dead = true;
    } else if (dead) {
      dead = false;
      respawned = true;
    }
  }

  /**
   * Only when the player wants their marker on the map. A record a second costs next to nothing.
   */
  private void position(ClientLevel level, LocalPlayer player) {
    boolean died = respawned;
    respawned = false;
    if (!courier.status().settings().shareLocation()) {
      return;
    }
    Optional<Dimension> d = Dimension.of(level.dimension().identifier().toString());
    if (d.isPresent()) {
      courier.position(
          new Spot(
              d.get(),
              player.getBlockX(),
              player.getBlockY(),
              player.getBlockZ(),
              Math.round(player.getYRot()),
              died));
    }
  }

  /**
   * The world to record now. The courier decides, but it runs a little behind, and in that moment
   * land from the next world must not get the last one's name.
   */
  private Optional<WorldCode> recording() {
    Optional<WorldCode> collecting = courier.status().collecting();
    return collecting.equals(world) ? collecting : Optional.empty();
  }

  /** Looked at every tick, as there is no event that comes both on time and always. */
  private void noticeConnection(Minecraft client) {
    Optional<ClientPacketListener> now =
        client.player == null ? Optional.empty() : Optional.ofNullable(client.getConnection());
    if (!now.equals(connection)) {
      if (connection.isPresent()) {
        capture.leave();
      }
      connection = now;
      if (now.isPresent() && !askedForNewer) {
        askedForNewer = true;
        lookForNewer();
      }
      dead = false;
      respawned = false;
      world = now.isPresent() ? currentWorld.code(client) : Optional.empty();
      courier.enter(world);
    }
  }

  /**
   * Asks GitHub once. A test may name another list with {@code -Dsharedmap.releases=…}, or switch
   * it off with {@code off}.
   */
  private void lookForNewer() {
    String list = System.getProperty("sharedmap.releases", Releases.GITHUB.toString());
    Optional<String> version =
        FabricLoader.getInstance()
            .getModContainer("sharedmap")
            .map(c -> c.getMetadata().getVersion().getFriendlyString());
    if (list.equals("off") || version.isEmpty()) {
      return;
    }
    var unused =
        Releases.check(URI.create(list), version.get())
            .thenAccept(found -> {
              newer = found;
              found.ifPresent(Notices::newer);
            });
  }

  /** A newer version of the mod, if GitHub has said that there is one. */
  public Optional<Releases.Newer> newer() {
    return newer;
  }

  public Courier courier() {
    return courier;
  }

  public Capture capture() {
    return capture;
  }

  public void joiningRealm(RealmsServer server) {
    currentWorld.joiningRealm(server);
  }

  /** The code of the world the player is in, or empty where nothing is ever recorded. */
  public Optional<WorldCode> world() {
    return world;
  }

  public Screen settingsScreen(@Nullable Screen parent) {
    return new SettingsScreen(parent, courier, world, newer);
  }
}
