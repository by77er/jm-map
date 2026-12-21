package sharedmap.format;

import java.util.Arrays;
import java.util.Optional;

/** The dimensions a map can show. */
public enum Dimension {
  OVERWORLD("overworld"),
  NETHER("the_nether"),
  END("the_end");

  private final String path;

  Dimension(String path) {
    this.path = path;
  }

  public static Optional<Dimension> of(String id) {
    return Arrays.stream(values()).filter(d -> d.id().equals(id)).findFirst();
  }

  public String id() {
    return "minecraft:" + path;
  }

  /** The id without its namespace, which is safe as a file name. */
  public String path() {
    return path;
  }
}
