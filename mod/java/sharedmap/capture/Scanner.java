package sharedmap.capture;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.upload.Captured;
import sharedmap.upload.Courier;

/** One low-priority thread that turns copies of chunks into what the map needs. */
public final class Scanner implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");

  /** Copies that wait take memory, so there are never many. The game makes more later. */
  private static final int MOST_WAITING = 8;

  private static final Duration LAST_WORDS = Duration.ofSeconds(2);

  private final BlockingQueue<Job> jobs = new ArrayBlockingQueue<>(MOST_WAITING);
  private final Thread thread = new Thread(this::run, "Shared Map scanner");
  private final Courier courier;
  private final BlockFacts facts = new BlockFacts();
  private final CaveMemory caves = new CaveMemory();
  private boolean failedBefore;

  public Scanner(Courier courier) {
    this.courier = courier;
    thread.setPriority(Thread.MIN_PRIORITY);
    thread.setDaemon(true);
  }

  public void start() {
    thread.start();
  }

  boolean hasRoom() {
    return jobs.remainingCapacity() > 0;
  }

  /** Never waits. Ask {@link #hasRoom} before making the copies. */
  void offer(Job job) {
    if (!jobs.offer(job)) {
      LOG.debug("The scanner is busy, so a chunk was skipped");
    }
  }

  /** Finishes what is waiting and stops. Waits for that, so never call it on the game thread. */
  @Override
  public void close() {
    try {
      jobs.put(new Job.Quit());
      if (!thread.join(LAST_WORDS)) {
        LOG.warn("The last chunks weren't recorded in time");
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private void run() {
    try {
      loadClasses();
      while (true) {
        Job job = jobs.take();
        if (job instanceof Job.Quit) {
          return;
        }
        attempt(job);
      }
    } catch (InterruptedException _) {
      LOG.debug("Interrupted");
    }
  }

  /**
   * Has the classes that the game thread uses ready. Fabric takes a millisecond or so to load each,
   * and the first copy would otherwise wait for all of them in the middle of a frame.
   */
  private static void loadClasses() {
    for (Class<?> c :
        List.of(Snapshot.class, CaveCopies.class, Job.Surface.class, Job.Caves.class)) {
      try {
        Class.forName(c.getName());
      } catch (ClassNotFoundException e) {
        throw new IllegalStateException("it is right here", e);
      }
    }
    Capture.loadCollections();
  }

  /** One chunk that can't be recorded never stops the rest. */
  private void attempt(Job job) throws InterruptedException {
    try {
      scan(job);
    } catch (RuntimeException e) {
      if (failedBefore) {
        LOG.debug("Skipped a chunk that couldn't be recorded", e);
      } else {
        failedBefore = true;
        LOG.warn("Skipped a chunk that couldn't be recorded", e);
      }
    }
  }

  private void scan(Job job) throws InterruptedException {
    switch (job) {
      case Job.Surface(Job.Scene scene, Snapshot chunk) -> {
        // The map refuses a Nether surface: from above it is only bedrock.
        if (scene.dimension() == Dimension.NETHER) {
          return;
        }
        Layer surface = SurfaceScan.of(chunk, facts);
        if (!surface.columns().isEmpty()) {
          pass(scene, chunk.cx(), chunk.cz(), List.of(surface));
        }
      }
      case Job.Caves(Job.Scene scene, List<Snapshot> chunks, var from) -> {
        boolean underSky = scene.dimension() != Dimension.NETHER;
        for (CaveScan.Found f : CaveScan.of(chunks, facts, from, underSky)) {
          List<Layer> fresh = fresh(scene, f);
          if (!fresh.isEmpty()) {
            pass(scene, f.cx(), f.cz(), fresh);
          }
        }
      }
      case Job.Quit() -> throw new IllegalStateException("handled by the loop");
    }
  }

  private void pass(Job.Scene scene, int cx, int cz, List<Layer> layers)
      throws InterruptedException {
    var chunk = new Chunk(cx, cz, scene.seenAt(), layers);
    courier.take(new Captured(scene.world(), scene.dimension(), chunk));
  }

  private List<Layer> fresh(Job.Scene scene, CaveScan.Found found) {
    List<Layer> out = new ArrayList<>();
    for (Layer l : found.layers()) {
      switch (l.part()) {
        case Part.Cave(int slice) -> {
          var place =
              new CaveMemory.Place(scene.world(), scene.dimension(), found.cx(), found.cz(), slice);
          Columns fresh = caves.fresh(place, l.columns(), System.nanoTime());
          if (!fresh.isEmpty()) {
            out.add(new Layer(l.part(), fresh));
          }
        }
        case Part.Surface _ -> throw new IllegalStateException("a surface in a cave");
      }
    }
    return out;
  }
}
