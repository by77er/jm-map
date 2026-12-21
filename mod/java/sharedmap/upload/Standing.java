package sharedmap.upload;

/** Whether land from the server or Realm the player is on belongs on the map. */
public sealed interface Standing {
  /** Not on a server, or somewhere that is never recorded, such as single-player. */
  record Nowhere() implements Standing {}

  /** The map server hasn't said yet. */
  record Unknown() implements Standing {}

  record Accepted(String name) implements Standing {}

  /** The map accepts it, but the player switched it off. */
  record SwitchedOff(String name) implements Standing {}

  record NotAccepted() implements Standing {}
}
