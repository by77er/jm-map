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
 * @param skippedLayers layers not sent because the map said it had them
 * @param skippedChunks chunks not sent at all, because the map had all of them
 */
public record Status(
    Settings settings,
    Link link,
    Standing standing,
    Optional<WorldCode> collecting,
    Map<WorldCode, String> servers,
    boolean markers,
    boolean signIn,
    int waiting,
    long diskBytes,
    long sentChunks,
    long sentBytes,
    long requests,
    long skippedLayers,
    long skippedChunks) {
  static final Status AT_START =
      new Status(
          Settings.DEFAULT,
          new Link.Connecting(),
          new Standing.Nowhere(),
          Optional.empty(),
          Map.of(),
          false,
          false,
          0,
          0,
          0,
          0,
          0,
          0,
          0);
}
