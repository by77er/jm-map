package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;
import sharedmap.testkit.FakeMapServer;
import sharedmap.testkit.Samples;

class CourierTest {
  @TempDir private Path folder;
  private final List<Notice> notices = new CopyOnWriteArrayList<>();
  private final List<Notice> goodNews = new CopyOnWriteArrayList<>();
  private FakeMapServer server;
  private Courier courier;

  @BeforeEach
  void start() throws IOException {
    server = new FakeMapServer();
    courier = courier(QuickTiming.QUICK);
  }

  /** Good news is kept apart, so that most tests can say there was no trouble. */
  private void told(Notice n) {
    if (n instanceof Notice.Sharing) {
      goodNews.add(n);
    } else {
      notices.add(n);
    }
  }

  private Courier courier(Timing timing) {
    var c =
        new Courier(
            folder.resolve("sharedmap"), folder.resolve("settings.json"), this::told, timing);
    c.start();
    return c;
  }

  @AfterEach
  void end() {
    courier.close();
    server.close();
    assertEquals(List.of(), server.problems());
  }

  private static void until(String what, BooleanSupplier ok) throws InterruptedException {
    for (int i = 0; i < 1000 && !ok.getAsBoolean(); i++) {
      Thread.sleep(10);
    }
    assertTrue(ok.getAsBoolean(), what);
  }

  private void configure(String key) {
    courier.configure(Settings.DEFAULT.withAddress(server.address()).withKey(key));
  }

  @Test
  void withTheGroupsCodeThePlayerIsNamed() throws InterruptedException {
    courier.close();
    courier =
        new Courier(
            folder.resolve("sharedmap"),
            folder.resolve("settings.json"),
            this::told,
            QuickTiming.QUICK,
            () -> "Alex");
    courier.start();
    configure(FakeMapServer.KEY);
    courier.enter(Optional.of(Samples.WORLD));
    until("connected", () -> courier.status().link() instanceof Link.Connected);
    assertEquals(new Link.Connected("Test Map", "Alex"), courier.status().link());
    assertEquals(List.of(), notices);
  }

  private void join() throws InterruptedException {
    configure(FakeMapServer.KEY);
    courier.enter(Optional.of(Samples.WORLD));
    until(
        "collecting",
        () ->
            courier.status().collecting().isPresent()
                && courier.status().link() instanceof Link.Connected);
  }

  private void see(int n) throws InterruptedException {
    see(Samples.WORLD, n);
  }

  private void see(WorldCode world, int n) throws InterruptedException {
    for (int i = 0; i < n; i++) {
      courier.take(new Captured(world, Dimension.OVERWORLD, Samples.chunk(i, 0, i)));
    }
  }

  private void untilStopped(Link.Reason why) throws InterruptedException {
    until(why.name(), () -> courier.status().link().equals(new Link.Stopped(why)));
  }

  private boolean onDisk() {
    return Files.exists(folder.resolve("sharedmap/waiting/" + Samples.WORLD.hex()));
  }

  @Test
  void sendsEverythingWithoutTouchingTheDisk() throws InterruptedException {
    join();
    see(100);
    until("all sent", () -> server.chunks().size() == 100 && courier.status().waiting() == 0);
    assertEquals(new Link.Connected("Test Map", "Tester"), courier.status().link());
    assertEquals(new Standing.Accepted("Test World"), courier.status().standing());
    assertEquals(100, courier.status().sentChunks());
    assertTrue(!onDisk());
  }

  @Test
  void nothingLeavesWithoutAKey() throws InterruptedException {
    configure("");
    courier.enter(Optional.of(Samples.WORLD));
    until("no key", () -> courier.status().link() instanceof Link.NoKey);
    see(3);
    Thread.sleep(200);
    assertEquals(0, server.requests());
    assertEquals(0, courier.status().waiting());
    assertTrue(courier.status().collecting().isEmpty());
  }

  @Test
  void aWrongKeyStopsOnceAndKeepsTheChunks() throws InterruptedException {
    join();
    server.refuse(401, "bad_key");
    see(5);
    until("all here", () -> courier.status().waiting() == 5);
    untilStopped(Link.Reason.BAD_KEY);
    int asked = server.requests();
    Thread.sleep(300);
    assertEquals(asked, server.requests(), "no more tries");
    assertEquals(List.of(Notice.Trouble.BAD_KEY), notices);
    assertEquals(5, courier.status().waiting());
    server.stopRefusing();
    courier.askNow();
    until("sent once it works again", () -> server.chunks().size() == 5);
  }

  @Test
  void aWorldThatIsNotOnTheMap() throws InterruptedException {
    configure(FakeMapServer.KEY);
    courier.enter(Optional.of(Samples.OTHER_WORLD));
    until("told", () -> notices.equals(List.of(Notice.Trouble.SERVER_NOT_ACCEPTED)));
    until("not accepted", () -> courier.status().standing() instanceof Standing.NotAccepted);
    assertTrue(courier.status().collecting().isEmpty());
    see(Samples.OTHER_WORLD, 3);
    Thread.sleep(300);
    assertEquals(0, courier.status().waiting());
    server.accept(Samples.WORLD, Samples.OTHER_WORLD);
    until("noticed when it is added", () -> courier.status().collecting().isPresent());
    assertEquals(1, notices.size(), "told only once");
  }

  @Test
  void aWorldThatIsRemovedKeepsItsChunksUntilItIsBack() throws InterruptedException {
    join();
    server.refuse(500, "");
    see(3);
    until("waiting", () -> courier.status().waiting() == 3);
    server.accept();
    server.stopRefusing();
    until("told", () -> notices.equals(List.of(Notice.Trouble.SERVER_NOT_ACCEPTED)));
    until("not collecting", () -> courier.status().collecting().isEmpty());
    assertEquals(3, courier.status().waiting());
    server.accept(Samples.WORLD);
    until("sent once it's back", () -> server.chunks().size() == 3);
  }

  @Test
  void chunksKeepTheirWorldWhenThePlayerMovesOn() throws InterruptedException {
    join();
    server.goAway();
    see(4);
    courier.enter(Optional.empty()); // into single-player
    until("on disk", this::onDisk);
    until("not collecting", () -> courier.status().collecting().isEmpty());
    courier.enter(Optional.of(Samples.OTHER_WORLD));
    comeBack();
    until("sent from elsewhere", () -> server.chunks().size() == 4);
    assertTrue(server.chunks().stream().allMatch(g -> g.world().equals(Samples.WORLD)));
  }

  private void comeBack() {
    try {
      server.comeBack();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  @Test
  void aServerThatGoesAwayAndComesBack() throws InterruptedException {
    join();
    server.goAway();
    see(30);
    until("on disk", this::onDisk);
    until("all here", () -> courier.status().waiting() == 30);
    courier.close();
    courier = courier(QuickTiming.QUICK);
    courier.enter(Optional.of(Samples.WORLD));
    until("collecting without the server", () -> courier.status().collecting().isPresent());
    awaitTrouble();
    comeBack();
    until("all sent", () -> server.chunks().size() == 30 && courier.status().waiting() == 0);
    until("files gone", () -> !onDisk());
  }

  private Link.Retrying awaitTrouble() throws InterruptedException {
    while (true) {
      if (courier.status().link() instanceof Link.Retrying r) {
        return r;
      }
      Thread.sleep(5);
    }
  }

  @Test
  void quittingSavesWhatWaits() throws InterruptedException {
    courier.close();
    courier = courier(Timing.NORMAL);
    join();
    see(7);
    until("waits in memory", () -> courier.status().waiting() == 7);
    assertTrue(!onDisk());
    courier.close();
    assertTrue(onDisk());
    courier = courier(QuickTiming.QUICK);
    until("sent the next time", () -> server.chunks().size() == 7);
  }

  @Test
  void somethingInBetweenSaysNo() throws InterruptedException {
    join();
    server.refuse(403, "from a proxy");
    see(3);
    awaitTrouble();
    until("all here", () -> courier.status().waiting() == 3);
    assertEquals(List.of(), notices);
  }

  @Test
  void tooBigIsSplit() throws InterruptedException {
    join();
    server.acceptAtMost(5);
    see(40);
    until("all sent", () -> server.chunks().size() == 40);
    assertTrue(server.batches().stream().allMatch(n -> n <= 5));
  }

  @Test
  void aBadBodyIsDropped() throws InterruptedException {
    join();
    server.refuse(400, "bad_body");
    see(3);
    until("dropped", () -> courier.status().waiting() == 0 && server.requests() > 1);
  }

  @Test
  void slowsDownWhenAsked() throws InterruptedException {
    join();
    server.refuse(429, "slow_down");
    see(3);
    awaitTrouble();
    int asked = server.requests();
    server.stopRefusing();
    courier.enter(Optional.of(Samples.WORLD)); // joining again is no way around it
    Thread.sleep(500);
    assertEquals(asked, server.requests());
    until("sent afterwards", () -> server.chunks().size() == 3);
  }

  @Test
  void fullAndTooOldAreToldOnce() throws InterruptedException {
    join();
    server.refuse(507, "full");
    see(2);
    untilStopped(Link.Reason.FULL);
    until("both here", () -> courier.status().waiting() == 2);
    server.refuse(426, "old_protocol");
    courier.askNow();
    untilStopped(Link.Reason.OLD_MOD);
    courier.askNow();
    Thread.sleep(100);
    assertEquals(List.of(Notice.Trouble.FULL, Notice.Trouble.OLD_MOD), notices);
    assertEquals(2, courier.status().waiting());
  }

  @Test
  void notOpenUntilTheNextJoin() throws InterruptedException {
    server.refuse(404, "not_open");
    configure(FakeMapServer.KEY);
    untilStopped(Link.Reason.NOT_OPEN);
    server.stopRefusing();
    Thread.sleep(300);
    assertEquals(1, server.requests());
    join();
    assertEquals(List.of(), notices);
  }

  @Test
  void neverFollowsARedirect() throws InterruptedException {
    server.refuse(302, "");
    configure(FakeMapServer.KEY);
    until("asked", () -> courier.status().link() instanceof Link.Retrying);
    assertEquals(Link.Problem.MOVED, awaitTrouble().why());
  }

  @Test
  void keepsToTheUploadLimit() throws InterruptedException {
    join();
    courier.configure(courier.status().settings().withUploadLimitKb(100));
    see(200);
    long start = System.nanoTime();
    until("all sent", () -> server.chunks().size() == 200);
    double seconds = (System.nanoTime() - start) / 1e9;
    double kb = courier.status().sentBytes() / 1024.0;
    double lastBatch = kb / courier.status().requests();
    assertTrue((kb - 1.5 * lastBatch) / seconds < 100, kb + " KB in " + seconds + " s");
  }

  @Test
  void clearDeletesEverything() throws InterruptedException {
    join();
    server.goAway();
    see(20);
    until("on disk", this::onDisk);
    courier.clear();
    until("gone", () -> courier.status().waiting() == 0 && courier.status().diskBytes() == 0);
    assertTrue(!onDisk());
  }

  @Test
  void brokenSettingsAreSetAside() throws IOException, InterruptedException {
    courier.close();
    Files.writeString(
        folder.resolve("settings.json"), "{\"key\": \"" + FakeMapServer.KEY + "\", oops");
    courier = courier(QuickTiming.QUICK);
    until("started", () -> courier.status().link() instanceof Link.NoKey);
    assertTrue(Files.exists(folder.resolve("settings.json.broken")));
    configure(FakeMapServer.KEY);
    until("saved", () -> courier.status().link() instanceof Link.Connected);
    courier.close();
    courier = courier(QuickTiming.QUICK);
    until("read again", () -> courier.status().settings().key().equals(FakeMapServer.KEY));
  }

  @Test
  void saysOnceThatLandIsShared() throws InterruptedException {
    join();
    until("told", () -> goodNews.equals(List.of(new Notice.Sharing("Test Map"))));
    courier.askNow();
    see(3);
    until("sent", () -> server.chunks().size() == 3);
    assertEquals(1, goodNews.size());
    courier.enter(Optional.of(Samples.OTHER_WORLD));
    until("the next one isn't", () -> !notices.isEmpty());
    assertEquals(1, goodNews.size());
    courier.enter(Optional.of(Samples.WORLD));
    until("told on every join", () -> goodNews.size() == 2);
  }

  @Test
  void asksNothingWhilePlayingAlone() throws InterruptedException {
    join();
    courier.close();
    int asked = server.requests();
    courier = courier(QuickTiming.QUICK);
    until("ready", () -> courier.status().link() instanceof Link.Idle);
    courier.enter(Optional.empty());
    Thread.sleep(300);
    assertEquals(asked, server.requests());
    courier.enter(Optional.of(Samples.WORLD));
    until("asks on joining", () -> courier.status().link() instanceof Link.Connected);
  }

  @Test
  void aServerThatIsSwitchedOff() throws InterruptedException {
    join();
    Settings on = courier.status().settings();
    courier.configure(on.withServer(Samples.WORLD, false));
    until("not collecting", () -> courier.status().collecting().isEmpty());
    until("off", () -> courier.status().standing().equals(new Standing.SwitchedOff("Test World")));
    see(3);
    Thread.sleep(300);
    assertEquals(0, courier.status().waiting());
    assertEquals(0, server.chunks().size());
    courier.close();
    courier = courier(QuickTiming.QUICK);
    courier.enter(Optional.of(Samples.WORLD));
    until(
        "still off after a restart",
        () -> courier.status().standing() instanceof Standing.SwitchedOff);
    courier.configure(on);
    until("collecting again", () -> courier.status().collecting().isPresent());
    see(3);
    until("sent", () -> server.chunks().size() == 3);
  }

  @Test
  void whatWaitsIsNotSentAfterSwitchingOff() throws InterruptedException {
    join();
    server.goAway();
    see(4);
    until("on disk", this::onDisk);
    Settings on = courier.status().settings();
    courier.configure(on.withServer(Samples.WORLD, false));
    comeBack();
    until("connected", () -> courier.status().link() instanceof Link.Connected);
    Thread.sleep(300);
    assertEquals(0, server.chunks().size());
    courier.configure(on);
    until("sent once it's on again", () -> server.chunks().size() == 4);
  }

  @Test
  void offlineOnTheFirstJoin() throws InterruptedException {
    server.goAway();
    configure(FakeMapServer.KEY);
    courier.enter(Optional.of(Samples.WORLD));
    awaitTrouble();
    see(3);
    Thread.sleep(200);
    assertTrue(courier.status().collecting().isEmpty());
    assertEquals(0, courier.status().waiting());
    assertTrue(!onDisk());
    comeBack();
    until("asked again by itself", () -> courier.status().collecting().isPresent());
  }

  @Test
  void movingBetweenTwoServers() throws InterruptedException {
    server.accept(Samples.WORLD, Samples.OTHER_WORLD);
    join();
    see(2);
    courier.enter(Optional.of(Samples.OTHER_WORLD));
    until(
        "the other one",
        () -> courier.status().collecting().equals(Optional.of(Samples.OTHER_WORLD)));
    see(Samples.OTHER_WORLD, 3);
    until("all sent", () -> server.chunks().size() == 5);
    assertEquals(2, server.chunks().stream().filter(g -> g.world().equals(Samples.WORLD)).count());
  }

  private static final Spot HERE = new Spot(Dimension.OVERWORLD, -316, 71, 42, 135);

  @Test
  void theMarkerFollowsThePlayerAndStaysWhileTheyStandStill() throws InterruptedException {
    join();
    courier.position(HERE);
    until("shown", () -> server.positions().size() == 1);
    assertEquals(
        "{\"dimension\":\"minecraft:overworld\",\"x\":-316,\"y\":71,\"z\":42,\"yaw\":135,"
            + "\"everybody\":true}",
        server.positions().getFirst());
    courier.position(new Spot(Dimension.NETHER, 1, 2, 3, -90));
    until("moved", () -> server.positions().size() == 2);
    assertTrue(server.positions().get(1).contains("\"yaw\":270"));
    until("again while standing still", () -> server.positions().size() == 3);
    assertTrue(courier.status().markers());
  }

  @Test
  void theFirstPositionAfterARespawnSaysThePlayerDied() throws InterruptedException {
    join();
    courier.position(HERE);
    until("shown", () -> server.positions().size() == 1);
    courier.position(new Spot(Dimension.OVERWORLD, 0, 64, 0, 0, true));
    courier.position(new Spot(Dimension.OVERWORLD, 1, 64, 0, 0)); // before that one went
    until("back after dying", () -> server.positions().size() == 2);
    assertTrue(
        server
            .positions()
            .get(1)
            .endsWith("\"x\":1,\"y\":64,\"z\":0,\"yaw\":0,\"everybody\":true,\"died\":true}"));
    until("again while standing still", () -> server.positions().size() == 3);
    assertFalse(server.positions().get(2).contains("died"), "only once");
  }

  @Test
  void theMarkerGoesWhenSwitchedOffOrLeaving() throws InterruptedException {
    join();
    courier.position(HERE);
    until("shown", () -> server.positions().size() == 1);
    Settings on = courier.status().settings();
    courier.configure(on.withShareLocation(false));
    until("taken away", () -> server.positions().getLast().equals("DELETE"));
    courier.configure(on);
    courier.position(HERE);
    until("back", () -> !server.positions().getLast().equals("DELETE"));
    courier.enter(Optional.empty());
    until("taken away on leaving", () -> server.positions().getLast().equals("DELETE"));
    int calls = server.positions().size();
    courier.position(HERE);
    Thread.sleep(300);
    assertEquals(calls, server.positions().size(), "nothing while playing alone");
  }

  @Test
  void theMarkerGoesWhenTheGameCloses() throws InterruptedException {
    join();
    courier.position(HERE);
    until("shown", () -> server.positions().size() == 1);
    courier.close();
    assertEquals("DELETE", server.positions().getLast());
  }

  @Test
  void noMarkerWhereTheMapCantShowOne() throws InterruptedException {
    server.offer();
    join();
    courier.position(HERE);
    Thread.sleep(300);
    assertEquals(List.of(), server.positions());
    assertTrue(!courier.status().markers());
  }

  @Test
  void noMarkerOfAServerThatIsSwitchedOff() throws InterruptedException {
    join();
    courier.configure(courier.status().settings().withServer(Samples.WORLD, false));
    until("off", () -> courier.status().standing() instanceof Standing.SwitchedOff);
    courier.position(HERE);
    Thread.sleep(300);
    assertEquals(List.of(), server.positions());
  }

  @Test
  void aGoodbyeThatHasToWaitIsSaidLater() throws InterruptedException {
    join();
    courier.position(HERE);
    until("shown", () -> server.positions().size() == 1);
    server.busyDeletes(1);
    courier.configure(courier.status().settings().withShareLocation(false));
    until("taken away after all", () -> server.positions().getLast().equals("DELETE"));
  }

  @Test
  void landTheMapAlreadyHasIsNotSentAgain() throws InterruptedException {
    server.offer("position", "have");
    join();
    see(100);
    until("all sent", () -> server.chunks().size() == 100 && courier.status().waiting() == 0);
    courier.clear(); // forgets what was sent
    until("forgotten", () -> courier.status().diskBytes() == 0);
    see(100);
    until("asked", () -> courier.status().skippedLayers() == 100);
    until("done", () -> courier.status().waiting() == 0);
    assertEquals(100, server.chunks().size(), "none of it again");
    for (int i = 0; i < 100; i++) {
      courier.take(
          new Captured(
              Samples.WORLD, Dimension.OVERWORLD, Samples.chunk(i, 0, i < 10 ? i + 1000 : i)));
    }
    until("what changed is sent", () -> server.chunks().size() == 110);
    Thread.sleep(300);
    assertEquals(110, server.chunks().size());
  }

  @Test
  void aMapThatCantSayIsNotAsked() throws InterruptedException {
    join();
    see(100);
    until("all sent", () -> server.chunks().size() == 100 && courier.status().waiting() == 0);
    assertEquals(0, server.haveQuestions());
  }

  @Test
  void aSignInLinkOnlyOnTheMapsOwnAddress()
      throws InterruptedException, ExecutionException, TimeoutException {
    server.offer("position", "sign-in");
    join();
    assertEquals(
        new SignIn.Ready(URI.create(server.address() + "/sign-in#" + "B".repeat(43))),
        courier.signIn().get(5, TimeUnit.SECONDS));
    for (String odd :
        List.of(
            "//elsewhere.example/sign-in#" + "B".repeat(43),
            "/sign-in#" + "B".repeat(42),
            "/sign-in#" + "B".repeat(42) + "/",
            "/sign-in?" + "B".repeat(43))) {
      server.signInPath(odd);
      assertEquals(
          new SignIn.Unavailable(SignIn.Why.FAILED),
          courier.signIn().get(5, TimeUnit.SECONDS),
          odd);
    }
  }

  @Test
  void noSignInWhereTheMapHasNone()
      throws InterruptedException, ExecutionException, TimeoutException {
    assertEquals(
        new SignIn.Unavailable(SignIn.Why.NOT_CONNECTED),
        courier.signIn().get(5, TimeUnit.SECONDS));
    join();
    assertEquals(
        new SignIn.Unavailable(SignIn.Why.NOT_OFFERED), courier.signIn().get(5, TimeUnit.SECONDS));
  }
}
