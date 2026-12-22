package sharedmap.upload;

import java.net.URI;

/** What came of asking the map for a sign-in link. */
public sealed interface SignIn {
  /** Works once, for a few minutes. Like a key: never put it in chat or a log. */
  record Ready(URI link) implements SignIn {
    @Override
    public String toString() {
      return "Ready[a link]";
    }
  }

  record Unavailable(Why why) implements SignIn {}

  enum Why {
    /** No key, or the map hasn't answered yet. */
    NOT_CONNECTED,
    /** The map has no signing in. */
    NOT_OFFERED,
    /** Too many links lately. */
    TOO_MANY,
    FAILED
  }
}
