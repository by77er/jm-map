package sharedmap.format;

import java.util.Optional;

/** The dimensions a map can show. */
public enum Dimension {
  OVERWORLD("overworld"),
  NETHER("the_nether"),
  END("the_end");

  private final String path;
  private final String id;

  Dimension(String path) {
    this.path = path;
    id = "minecraft:" + path;
  }

  public static Optional<Dimension> of(String id) {
    for (Dimension d : values()) {
      if (d.id().equals(id)) {
        return Optional.of(d);
      }
    }
    return Optional.empty();
  }

  public String id() {
    return id;
  }

  /** The id without its namespace, which is safe as a file name. */
  public String path() {
    return path;
  }
}
