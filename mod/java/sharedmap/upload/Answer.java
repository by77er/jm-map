package sharedmap.upload;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import sharedmap.format.WorldCode;

/** What the map server said, or why it said nothing. */
sealed interface Answer {
  /**
   * The key is right.
   *
   * @param worlds the worlds the map accepts, with their names
   * @param features what the map can do besides taking land, such as {@code position}
   */
  record Welcome(
      String map,
      String friend,
      Map<WorldCode, String> worlds,
      Set<String> features,
      int mostChunks,
      int mostBytes)
      implements Answer {
    public Welcome {
      worlds = Map.copyOf(worlds);
      features = Set.copyOf(features);
    }
  }

  record Accepted() implements Answer {}

  record BadBody() implements Answer {}

  record WrongWorld() implements Answer {}

  record TooBig() implements Answer {}

  record SlowDown(Duration pause) implements Answer {}

  /** Nothing to do until the player changes something or joins again. */
  record Stop(Link.Reason why) implements Answer {}

  /** Worth another try later. */
  record Failed(Link.Problem why) implements Answer {}
}
