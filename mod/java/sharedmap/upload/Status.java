package sharedmap.upload;

import java.util.Map;
import java.util.Optional;
import sharedmap.format.WorldCode;

/**
 * Everything the rest of the mod may know about the uploads, as of one moment.
 *
 * @param collecting the world to record chunks of, if any
 * @param servers every server and Realm the map accepts, as far as is known, with their names
 * @param markers whether the map can show the player's marker
 * @param waiting chunks that aren't sent yet
 * @param diskBytes what the mod's folder takes
 */
public record Status(
    Settings settings,
    Link link,
    Standing standing,
    Optional<WorldCode> collecting,
    Map<WorldCode, String> servers,
    boolean markers,
    int waiting,
    long diskBytes,
    long sentChunks,
    long sentBytes,
    long requests) {
  static final Status AT_START =
      new Status(
          Settings.DEFAULT,
          new Link.Connecting(),
          new Standing.Nowhere(),
          Optional.empty(),
          Map.of(),
          false,
          0,
          0,
          0,
          0,
          0);
}
