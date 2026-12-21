package sharedmap.upload;

/** How things stand between this game and the map server. */
public sealed interface Link {
  record Off() implements Link {}

  record NoKey() implements Link {}

  record BadAddress() implements Link {}

  /** Nothing to ask: the player isn't on a server, and nothing waits. */
  record Idle() implements Link {}

  record Connecting() implements Link {}

  record Connected(String map, String friend) implements Link {}

  /**
   * @param nextTry in Unix milliseconds
   */
  record Retrying(Problem why, long nextTry) implements Link {}

  record Stopped(Reason why) implements Link {}

  enum Problem {
    NO_ANSWER,
    MOVED,
    NOT_A_MAP,
    BROKEN,
    BUSY
  }

  enum Reason {
    BAD_KEY,
    OLD_MOD,
    NOT_OPEN,
    FULL
  }
}
