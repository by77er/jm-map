package sharedmap.format;

import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Says which world a chunk is from: the SHA-256 of the Realm and its slot, or of a server's
 * address.
 */
public record WorldCode(String hex) {
  private static final Pattern SHAPE = Pattern.compile("[0-9a-f]{64}");

  public WorldCode {
    if (!SHAPE.matcher(hex).matches()) {
      throw new IllegalArgumentException("not a world code");
    }
  }

  public static WorldCode ofRealm(long id, int slot) {
    return of("realm:" + id + ":" + slot);
  }

  /** The host in lowercase, as typed. */
  public static WorldCode ofServer(String host, int port) {
    return of("server:" + host + ":" + port);
  }

  public static Optional<WorldCode> parse(String text) {
    return SHAPE.matcher(text).matches() ? Optional.of(new WorldCode(text)) : Optional.empty();
  }

  private static WorldCode of(String id) {
    return new WorldCode(HexFormat.of().formatHex(Sha256.of(id.getBytes(StandardCharsets.UTF_8))));
  }
}
