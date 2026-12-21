package sharedmap.capture;

/**
 * How long the mod may still work in this tick. All its slower steps on the game thread ask first.
 */
final class Budget {
  private static final long NANOS_A_TICK = 300_000;

  private long spent;
  private long started;

  void startTick() {
    spent = 0;
  }

  boolean isLeft() {
    return spent < NANOS_A_TICK;
  }

  void startStep() {
    started = System.nanoTime();
  }

  void endStep() {
    spent += System.nanoTime() - started;
  }
}
