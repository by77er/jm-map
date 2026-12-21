package sharedmap.upload;

/** Things worth telling the player once, in chat. */
public sealed interface Notice {
  /** Land from the server or Realm the player just joined goes to the map. */
  record Sharing(String map) implements Notice {}

  enum Trouble implements Notice {
    BAD_KEY,
    OLD_MOD,
    FULL,
    SERVER_NOT_ACCEPTED
  }
}
