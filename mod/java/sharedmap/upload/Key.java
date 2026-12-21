package sharedmap.upload;

import java.util.Optional;
import java.util.regex.Pattern;

/** A friend's key. It never appears in logs: as text it only says which key it is. */
public record Key(String secret) {
  private static final Pattern SHAPE = Pattern.compile("smk_[a-z2-7]{8}_[A-Za-z0-9_-]{43}");
  private static final int NAME_LENGTH = 12;
  private static final String DOTS = "••••••••";

  public Key {
    if (!SHAPE.matcher(secret).matches()) {
      throw new IllegalArgumentException("not a key"); // without quoting it
    }
  }

  public static Optional<Key> parse(String text) {
    return SHAPE.matcher(text).matches() ? Optional.of(new Key(text)) : Optional.empty();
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
    return secret.substring(0, NAME_LENGTH) + "_" + DOTS;
  }
}
