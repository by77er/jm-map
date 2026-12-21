package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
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
  private FakeMapServer server;
  private Courier courier;

  @BeforeEach
  void start() throws IOException {
    server = new FakeMapServer();
    courier = courier(QuickTiming.QUICK);
  }

  private Courier courier(Timing timing) {
    var c =
        new Courier(
            folder.resolve("sharedmap"), folder.resolve("settings.json"), notices::add, timing);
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
    assertEquals(List.of(Notice.BAD_KEY), notices);
    assertEquals(5, courier.status().waiting());
    server.stopRefusing();
    courier.askNow();
    until("sent once it works again", () -> server.chunks().size() == 5);
  }

  @Test
  void aWorldThatIsNotOnTheMap() throws InterruptedException {
    configure(FakeMapServer.KEY);
    courier.enter(Optional.of(Samples.OTHER_WORLD));
    until("told", () -> notices.equals(List.of(Notice.WORLD_NOT_ACCEPTED)));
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
    until("told", () -> notices.equals(List.of(Notice.WORLD_NOT_ACCEPTED)));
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
    assertEquals(List.of(Notice.FULL, Notice.OLD_MOD), notices);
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
}
