package sharedmap.game;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.regex.Pattern;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestDedicatedServerContext;
import sharedmap.format.Dimension;
import sharedmap.upload.Link;
import sharedmap.upload.SignIn;

/** The mod with the real map server: land from everywhere, and every way it can say no. */
final class EveryRefusal {
  private static final String WORLD = "Test_World";

  private final Player player;
  private final RealServer map;
  private final TestDedicatedServerContext server;

  /** Goes up, so that each edit is a new top block. */
  private int height = 200;

  private String lastPlayers = "";

  private EveryRefusal(Player player, RealServer map, TestDedicatedServerContext server) {
    this.player = player;
    this.map = map;
    this.server = server;
  }

  static void run(Player player) {
    try (var map = new RealServer();
        var server = player.server(false);
        var _ = server.connect()) {
      map.run("friends", "add", "Tester");
      map.start();
      new EveryRefusal(player, map, server).run();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void run() throws IOException {
    player.use(map.address(), map.key("Tester"));
    player.untilStopped(Link.Reason.NOT_OPEN);
    player.picture("not-open");
    map.run("uploads", "on");
    askAgain();
    player.untilNotAccepted();
    String code = Player.mod().world().orElseThrow().hex();
    map.run("servers", "add", code, WORLD);
    askAgain();
    player.untilCollecting();

    land();
    markers();
    alreadyThere();
    signIn();
    switchedOff();
    worldRemoved(code);
    asksTooMuch();
    goesAway();
    friendRemoved();
    Player.LOG.info("{}", Player.status());
  }

  private void land() {
    long before = map.kept();
    allSent("the overworld is sent");
    Player.check(map.kept() > before + 5000, "and the map server keeps it");
    server.runCommand("gamemode creative @a");
    server.runCommand("tp @a 0 202 0");
    player.game().waitTicks(100);
    edit();
    allSent("an edit is sent");
    player.go(server, Dimension.NETHER, 60);
    player.game().waitTicks(40);
    server.runCommand("execute in minecraft:the_nether run fill -5 60 -5 5 64 5 minecraft:air");
    server.runCommand("execute in minecraft:the_nether run fill -5 59 -5 5 59 5 minecraft:stone");
    player.game().waitTicks(100);
    allSent("the Nether is sent");
    player.go(server, Dimension.OVERWORLD, 202);
    player.game().waitTicks(200);
    allSent("and what's left of the overworld");
  }

  /** A sign-in link from the real map server: only its form is checked, and it is never logged. */
  private void signIn() {
    SignIn answer = Player.mod().courier().signIn().join();
    Player.check(
        answer instanceof SignIn.Ready(var link)
            && link.toString().matches(Pattern.quote(map.address()) + "/sign-in#[A-Za-z0-9_-]{43}"),
        "a sign-in link on the map's own address");
  }

  /** Land the map has already is asked about, not sent again. */
  private void alreadyThere() {
    long sentBefore = Player.status().sentChunks();
    long bytesBefore = Player.status().sentBytes();
    Player.mod().courier().clear(); // the mod forgets what it sent
    player.go(server, Dimension.NETHER, 60);
    player.game().waitTicks(100);
    player.go(server, Dimension.OVERWORLD, 202);
    player.until("the map says what it has", () -> Player.status().skippedLayers() > 50);
    allSent("and the rest is sent");
    Player.LOG.info(
        "seen again: {} layers skipped, {} chunks and {} bytes sent",
        Player.status().skippedLayers(),
        Player.status().sentChunks() - sentBefore,
        Player.status().sentBytes() - bytesBefore);
  }

  /** The player's marker, as the map server itself holds it. */
  private void markers() throws IOException {
    player.until("my marker is on the map", () -> players().contains("\"Tester\""));
    String held = players();
    Player.check(held.contains("\"minecraft:overworld\""), "where I am: " + held);
    server.runCommand("tp @a 40 202 40");
    player.until("it follows me", () -> players().contains("\"x\":40"));
    var on = Player.status().settings();
    Player.mod().courier().configure(on.withShareLocation(false));
    player.until("it goes when I switch it off", () -> players().equals("[]"));
    Player.mod().courier().configure(on);
    player.until("and comes back", () -> players().contains("\"Tester\""));
    Player.LOG.info("the map holds {}", players());
  }

  private String players() {
    try {
      String now = map.run("players", "list").replaceAll("\\s+", "");
      String shown = now.replaceAll("\"age\":\\d+", "");
      if (!shown.equals(lastPlayers)) {
        Player.LOG.info("players list: {}", now);
        lastPlayers = shown;
      }
      return now;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void switchedOff() throws IOException {
    map.run("uploads", "off");
    edit();
    player.untilStopped(Link.Reason.NOT_OPEN);
    Player.check(Player.status().waiting() > 0, "the edit isn't lost");
    map.run("uploads", "on");
    askAgain();
    allSent("it is sent once uploads are back on");
  }

  private void worldRemoved(String code) throws IOException {
    edit();
    player.until("an edit waits", () -> Player.status().waiting() > 0);
    map.run("servers", "remove", WORLD);
    player.untilNotAccepted();
    long sent = Player.status().sentChunks();
    edit();
    player.game().waitTicks(200);
    Player.check(
        !Player.isCollecting() && Player.status().sentChunks() == sent,
        "nothing is recorded or sent of a world that was taken off the list");
    map.run("servers", "add", code, WORLD);
    askAgain();
    player.untilCollecting();
    allSent("what waited is sent once the world is back");
  }

  private void asksTooMuch() {
    for (int i = 0; i < 1000 && !isBusy(); i++) {
      Player.mod().courier().askNow();
      player.game().waitTick();
    }
    Player.check(isBusy(), "asking too often gets a wait");
    player.picture("slow-down");
    edit();
    allSent("and then it goes on by itself");
  }

  private static boolean isBusy() {
    return Player.status().link() instanceof Link.Retrying(Link.Problem why, _)
        && why == Link.Problem.BUSY;
  }

  private void goesAway() throws IOException {
    map.stop();
    edit();
    player.until("an edit is on disk while the map is away", Player::isStoredOnDisk);
    map.start();
    allSent("it is sent once the map is back");
    player.until("and is off the disk", () -> !Player.isStoredOnDisk());
  }

  private void friendRemoved() throws IOException {
    map.run("friends", "remove", "Tester");
    edit();
    player.untilStopped(Link.Reason.BAD_KEY);
    player.game().waitTicks(20);
    player.game().takeScreenshot("friend-removed");
    Player.check(Player.status().waiting() > 0, "the edit isn't lost");
    map.run("friends", "add", "Again");
    player.use(map.address(), map.key("Again"));
    allSent("it is sent with a new key");
  }

  private void edit() {
    height++;
    server.runCommand("setblock 3 " + height + " 3 minecraft:diamond_block");
  }

  private static void askAgain() {
    Player.mod().courier().askNow();
  }

  /** Chunks sent, or not sent because the map had them. */
  private static long done() {
    return Player.status().sentChunks() + Player.status().skippedChunks();
  }

  /** What waits now has arrived. There is always something new, as plants keep growing. */
  private void allSent(String what) {
    player.game().waitTicks(100);
    long sent = done() + Player.status().waiting();
    player.until(what, () -> done() >= sent && Player.status().link() instanceof Link.Connected);
  }
}
