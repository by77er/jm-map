package sharedmap.threads;

/**
 * Slow work never runs on the thread that draws the game. Every scan, pack, disk and network step
 * starts with a check, which development and test builds switch on with {@code -ea}.
 */
public final class OffGameThread {
  private static final String GAME_THREAD = "Render thread";

  private OffGameThread() {}

  public static void check() {
    assert !Thread.currentThread().getName().equals(GAME_THREAD)
        : "slow work on the game's own thread";
  }
}
