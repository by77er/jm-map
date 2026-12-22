package sharedmap.upload;

import java.util.Optional;
import sharedmap.format.WorldCode;

/** Everything that can happen to the courier. */
sealed interface Message {
  record Seen(Captured captured) implements Message {}

  /** Where the player is now. */
  record Position(Spot spot) implements Message {}

  /** The player wants a sign-in link. */
  record AskSignIn(java.util.concurrent.CompletableFuture<SignIn> answer) implements Message {}

  record Configure(Settings settings) implements Message {}

  /** The player came into a world, or left it; empty where nothing may be recorded. */
  record Enter(Optional<WorldCode> world) implements Message {}

  /** The player wants to know whether it works now. */
  record AskNow() implements Message {}

  /** Delete everything that is stored. */
  record Clear() implements Message {}

  /**
   * @param question which question this answers; answers to old questions are ignored
   */
  record Answered(long question, Answer answer) implements Message {}

  record Quit() implements Message {}
}
