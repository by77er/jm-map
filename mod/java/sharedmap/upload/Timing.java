package sharedmap.upload;

import java.time.Duration;

/**
 * How long to wait for what.
 *
 * @param settle how long a chunk stays in memory, in case it changes again or the server is back
 * @param patience how long to keep chunks in memory only, while the server can't be reached
 * @param between between two uploads; the server allows 60 requests a minute
 * @param firstRetry before the second try; each next wait is twice as long
 * @param longestRetry the longest wait between two tries
 * @param askAgain how often to ask whether a world that wasn't accepted now is
 */
record Timing(
    Duration settle,
    Duration patience,
    Duration between,
    Duration firstRetry,
    Duration longestRetry,
    Duration askAgain) {
  static final Timing NORMAL =
      new Timing(
          Duration.ofSeconds(30),
          Duration.ofSeconds(60),
          Duration.ofMillis(1_100),
          Duration.ofSeconds(5),
          Duration.ofMinutes(10),
          Duration.ofMinutes(10));
}
