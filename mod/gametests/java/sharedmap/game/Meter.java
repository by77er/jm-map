package sharedmap.game;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** What the mod costs: time and garbage on the game thread, and the work of its own threads. */
public final class Meter {
  private static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();
  public static final Meter GAME_THREAD = new Meter();

  /** One tick: how long it took, and how much of that the thread was really running. */
  private record Tick(int number, long nanos, long cpuNanos) {
    @Override
    public String toString() {
      return "#" + number + " " + nanos / 1000 + " us (cpu " + cpuNanos / 1000 + ")";
    }
  }

  private final List<Tick> ticks = new ArrayList<>();
  private long nanosAtStart;
  private long bytesAtStart;
  private long cpuAtStart;
  private long thisTick;
  private long thisTickCpu;
  private long garbage;
  private long started = System.nanoTime();
  private Others othersBefore = Others.now();

  /** The mod's own threads. */
  private record Others(long cpuNanos, long bytes) {
    static Others now() {
      List<Long> ours =
          Thread.getAllStackTraces().keySet().stream()
              .filter(t -> t.getName().startsWith("Shared Map"))
              .map(Thread::threadId)
              .toList();
      return new Others(
          ours.stream().mapToLong(THREADS::getThreadCpuTime).sum(),
          ours.stream().mapToLong(THREADS::getThreadAllocatedBytes).sum());
    }
  }

  private Meter() {}

  public synchronized void start() {
    bytesAtStart = THREADS.getCurrentThreadAllocatedBytes();
    cpuAtStart = THREADS.getCurrentThreadCpuTime();
    nanosAtStart = System.nanoTime();
  }

  public synchronized void stop() {
    thisTick += System.nanoTime() - nanosAtStart;
    thisTickCpu += THREADS.getCurrentThreadCpuTime() - cpuAtStart;
    garbage += THREADS.getCurrentThreadAllocatedBytes() - bytesAtStart;
  }

  public synchronized void endTick() {
    ticks.add(new Tick(ticks.size(), thisTick, thisTickCpu));
    thisTick = 0;
    thisTickCpu = 0;
  }

  synchronized void reset() {
    ticks.clear();
    garbage = 0;
    started = System.nanoTime();
    othersBefore = Others.now();
  }

  synchronized String report() {
    List<Tick> sorted =
        ticks.stream().sorted(Comparator.comparingLong(Tick::nanos).reversed()).toList();
    int n = sorted.size();
    double seconds = (System.nanoTime() - started) / 1e9;
    Others others = Others.now();
    return String.format(
        Locale.ROOT,
        "game thread a tick: average %.0f us, 99%% under %.0f us, worst %s, %d ticks;"
            + " garbage a second: %.2f MB there, %.2f MB on our threads;"
            + " our threads use %.1f%% of one core",
        sorted.stream().mapToLong(Tick::nanos).average().orElse(0) / 1e3,
        sorted.get(n / 100).nanos / 1e3,
        sorted.stream().limit(4).toList(),
        n,
        garbage / seconds / 1e6,
        (others.bytes - othersBefore.bytes) / seconds / 1e6,
        (others.cpuNanos - othersBefore.cpuNanos) / seconds / 1e7);
  }
}
