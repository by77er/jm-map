package sharedmap.upload;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The group's code, which everyone on the map uses, with the name of the player who uses it. The
 * map knows who is who only by that name. The code never appears in logs.
 *
 * @param player the player's Minecraft name
 */
public record Key(String secret, String player) {
  private static final Pattern SHAPE = Pattern.compile("smg_[A-Za-z0-9_-]{43}");
  private static final String SHOWN = "smg_••••••••";

  public Key {
    if (!SHAPE.matcher(secret).matches()) {
      throw new IllegalArgumentException("not a code"); // without quoting it
    }
  }

  public Key(String secret) {
    this(secret, "");
  }

  public static Optional<Key> parse(String text) {
    return SHAPE.matcher(text).matches() ? Optional.of(new Key(text)) : Optional.empty();
  }

  public Key forPlayer(String name) {
    return new Key(secret, name);
  }

  /** What to show for a code someone has entered, whole or not. */
  public static String masked(String text) {
    return text.isEmpty() ? "" : SHOWN;
  }

  @Override
  public String toString() {
    return SHOWN;
  }
}
