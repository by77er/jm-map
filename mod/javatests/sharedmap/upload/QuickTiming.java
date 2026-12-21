package sharedmap.upload;

import java.time.Duration;

/** Everything the courier waits for, a hundred times sooner. */
final class QuickTiming {
  static final Timing QUICK =
      new Timing(
          Duration.ofMillis(20),
          Duration.ofMillis(60),
          Duration.ofMillis(5),
          Duration.ofMillis(40),
          Duration.ofMillis(400),
          Duration.ofMillis(200));

  private QuickTiming() {}
}
