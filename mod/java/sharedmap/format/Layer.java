package sharedmap.format;

/** One part of a chunk, as seen at one moment. */
public record Layer(Part part, Columns columns) {
  /** A short hash of the content, to tell whether anything changed. */
  public long fingerprint() {
    return Sha256.first8Bytes(BodyWriter.layer(this));
  }
}
