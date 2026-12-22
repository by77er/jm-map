package sharedmap.upload;

import java.time.Duration;
import java.util.List;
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

  /** A sign-in link, already checked to be on the map's own address. */
  record SignInLink(java.net.URI link) implements Answer {
    @Override
    public String toString() {
      return "SignInLink[]";
    }
  }

  /** Of the layers asked about, these the map doesn't have yet: indexes, in order. */
  record Needed(List<Integer> indexes) implements Answer {
    public Needed {
      indexes = List.copyOf(indexes);
    }
  }

  record BadBody() implements Answer {}

  record WrongWorld() implements Answer {}

  record TooBig() implements Answer {}

  record SlowDown(Duration pause) implements Answer {}

  /** Nothing to do until the player changes something or joins again. */
  record Stop(Link.Reason why) implements Answer {}

  /** Worth another try later. */
  record Failed(Link.Problem why) implements Answer {}
}
