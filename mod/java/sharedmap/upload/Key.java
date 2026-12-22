package sharedmap.upload;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A friend's own key, or the group's code that everyone may use. It never appears in logs: as text
 * it only says which key it is.
 *
 * @param player the player's Minecraft name, which goes along with the group's code: with it, the
 *     map knows who is who only by what the mod says. A friend's own key has the name in it.
 */
public record Key(String secret, String player) {
  private static final Pattern OWN = Pattern.compile("smk_[a-z2-7]{8}_[A-Za-z0-9_-]{43}");
  private static final Pattern GROUP = Pattern.compile("smg_[A-Za-z0-9_-]{43}");
  private static final int NAME_LENGTH = 12;
  private static final String DOTS = "••••••••";

  public Key {
    if (!fits(secret)) {
      throw new IllegalArgumentException("not a key"); // without quoting it
    }
  }

  public Key(String secret) {
    this(secret, "");
  }

  private static boolean fits(String text) {
    return OWN.matcher(text).matches() || GROUP.matcher(text).matches();
  }

  public static Optional<Key> parse(String text) {
    return fits(text) ? Optional.of(new Key(text)) : Optional.empty();
  }

  /** The group's code, rather than a friend's own key. */
  public boolean isGroup() {
    return secret.startsWith("smg_");
  }

  public Key forPlayer(String name) {
    return new Key(secret, name);
  }

  /** What to show for a key someone has entered, whole or not. */
  public static String masked(String text) {
    if (text.isEmpty()) {
      return "";
    }
    return parse(text).map(Key::toString).orElse(DOTS);
  }

  @Override
  public String toString() {
    // A friend's key starts with a name for it; the group's code has nothing that isn't secret.
    return isGroup() ? "smg_" + DOTS : secret.substring(0, NAME_LENGTH) + "_" + DOTS;
  }
}
