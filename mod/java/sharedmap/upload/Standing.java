package sharedmap.upload;

/** Whether the world the player is in belongs on the map. */
public sealed interface Standing {
  /** Not in a world, or in one that is never recorded, such as single-player. */
  record Nowhere() implements Standing {}

  /** The map server hasn't said yet. */
  record Unknown() implements Standing {}

  record Accepted(String name) implements Standing {}

  record NotAccepted() implements Standing {}
}
