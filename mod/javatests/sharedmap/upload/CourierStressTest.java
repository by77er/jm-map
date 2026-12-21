package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.testkit.FakeMapServer;
import sharedmap.testkit.Samples;

/**
 * Many threads, random delays, a server that comes and goes, and sudden deaths. Whatever happens,
 * the map ends up with exactly what a plain loop would have given it.
 */
class CourierStressTest {
  private static final int THREADS = 4;
  private static final int PLACES_EACH = 60;
  private static final int VERSIONS = 6;

  @TempDir private Path folder;

  private static Courier courier(Path folder, String address) {
    var c =
        new Courier(
            folder.resolve("sharedmap"),
            folder.resolve("settings.json"),
            _ -> {},
            QuickTiming.QUICK);
    c.start();
    c.configure(Settings.DEFAULT.withAddress(address).withKey(FakeMapServer.KEY));
    c.enter(Optional.of(Samples.WORLD));
    return c;
  }

  private static void nap(int most) {
    try {
      Thread.sleep(ThreadLocalRandom.current().nextInt(most));
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static void awaitCollecting(Courier c) {
    while (c.status().collecting().isEmpty()) {
      nap(5);
    }
  }

  /** The state a place has in one version. Older versions are seen earlier. */
  private static Chunk version(int thread, int place, int version) {
    return Samples.chunk(place, thread * 20, version * 1000 + place);
  }

  /** What each place must look like in the end, worked out the simple way. */
  private static Map<String, Chunk> expected() {
    Map<String, Chunk> out = new TreeMap<>();
    for (int t = 0; t < THREADS; t++) {
      for (int p = 0; p < PLACES_EACH; p++) {
        out.put(p + " " + t * 20, version(t, p, VERSIONS - 1));
      }
    }
    return out;
  }

  /** What the server has: the newest of each place, as the real one merges them. */
  private static Map<String, Chunk> onTheMap(FakeMapServer server) {
    Map<String, Chunk> out = new TreeMap<>();
    for (FakeMapServer.Got g : server.chunks()) {
      out.merge(
          g.chunk().cx() + " " + g.chunk().cz(),
          g.chunk(),
          (a, b) -> b.seenAt() >= a.seenAt() ? b : a);
    }
    return out;
  }

  /** Sends one version of everything, from several threads at once. */
  private static void feed(Courier c, int version, int longestNap) {
    List<Thread> threads = new ArrayList<>();
    for (int t = 0; t < THREADS; t++) {
      int thread = t;
      threads.add(
          Thread.ofPlatform()
              .start(() -> {
                var r = new Random(thread * 100L + version);
                for (int p : r.ints(0, PLACES_EACH).distinct().limit(PLACES_EACH).toArray()) {
                  give(c, version(thread, p, version));
                  nap(longestNap);
                }
              }));
    }
    for (Thread t : threads) {
      join(t);
    }
  }

  private static void give(Courier c, Chunk chunk) {
    try {
      c.take(new Captured(Samples.WORLD, Dimension.OVERWORLD, chunk));
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static void join(Thread t) {
    try {
      t.join();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  /** Makes the server refuse, dawdle and vanish at random, until it is closed. */
  private static final class Trouble implements AutoCloseable {
    private final FakeMapServer server;
    private final Thread thread = new Thread(this::run);
    private volatile boolean over;

    Trouble(FakeMapServer server) {
      this.server = server;
      server.beforeAnswer(() -> nap(8));
      thread.start();
    }

    private void run() {
      while (!over) {
        server.refuse(500, "");
        nap(60);
        server.stopRefusing();
        nap(150);
        server.goAway();
        nap(100);
        try {
          server.comeBack();
        } catch (IOException e) {
          throw new java.io.UncheckedIOException(e);
        }
        nap(300);
      }
    }

    @Override
    public void close() {
      over = true;
      join(thread);
    }
  }

  private static void awaitEmpty(Courier c, FakeMapServer server) {
    for (int i = 0; i < 6000 && !onTheMap(server).equals(expected()); i++) {
      nap(10);
    }
    for (int i = 0; i < 1000 && c.status().waiting() > 0; i++) {
      nap(10);
    }
  }

  @Test
  void nothingIsLostThroughTroubleAndRestarts() throws IOException {
    try (var server = new FakeMapServer()) {
      courierOnce(server); // so that later runs know the world without the server
      try (var _ = new Trouble(server)) {
        for (int v = 0; v < VERSIONS; v++) {
          Courier c = courier(folder, server.address());
          awaitCollecting(c);
          feed(c, v, 6);
          c.close();
        }
      }
      Courier last = courier(folder, server.address());
      awaitEmpty(last, server);
      assertEquals(expected(), onTheMap(server));
      assertEquals(0, last.status().waiting());
      last.close();
      assertEquals(List.of(), server.problems());
    }
  }

  private void courierOnce(FakeMapServer server) {
    Courier c = courier(folder, server.address());
    awaitCollecting(c);
    c.close();
  }

  @Test
  void suddenDeathsLeaveNothingBroken() throws IOException, InterruptedException {
    try (var server = new FakeMapServer()) {
      var r = new Random();
      try (var _ = new Trouble(server)) {
        for (int death = 0; death < 12; death++) {
          Process game =
              new ProcessBuilder(
                      ProcessHandle.current().info().command().orElseThrow(),
                      "-cp",
                      System.getProperty("java.class.path"),
                      Victim.class.getName(),
                      folder.toString(),
                      server.address(),
                      Integer.toString(r.nextInt(20, 900)),
                      Integer.toString(death % VERSIONS),
                      Boolean.toString(death % 2 == 0))
                  .inheritIO()
                  .start();
          assertEquals(Victim.KILLED, game.waitFor());
        }
      }
      assertTrue(server.requests() > 10, "the games got somewhere: " + server.requests());
      Courier last = courier(folder, server.address());
      awaitCollecting(last);
      feed(last, VERSIONS - 1, 1);
      awaitEmpty(last, server);
      assertEquals(expected(), onTheMap(server));
      assertEquals(0, last.status().waiting());
      last.close();
      assertEquals(List.of(), server.problems());
    }
  }

  /**
   * A game that dies without warning, wherever it happens to be. Some do so only after something
   * was sent: on a slow computer the others may not get that far.
   */
  static final class Victim {
    static final int KILLED = 3;

    private Victim() {}

    public static void main(String[] args) {
      Courier c = courier(Path.of(args[0]), args[1]);
      Thread.ofPlatform()
          .daemon()
          .start(() -> {
            awaitCollecting(c);
            feed(c, Integer.parseInt(args[3]), 4);
          });
      while (Boolean.parseBoolean(args[4]) && c.status().sentChunks() == 0) {
        nap(5);
      }
      try {
        Thread.sleep(Integer.parseInt(args[2]));
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
      Runtime.getRuntime().halt(KILLED);
    }
  }
}
