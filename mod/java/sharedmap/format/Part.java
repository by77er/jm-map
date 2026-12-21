package sharedmap.format;

/** Which part of a chunk a layer shows. */
public sealed interface Part {
  /** The highest visible block of each column. */
  record Surface() implements Part {}

  /** Cave floors seen in the 16 blocks from {@code slice * 16} up. */
  record Cave(int slice) implements Part {
    public Cave {
      if (slice < Byte.MIN_VALUE || slice > Byte.MAX_VALUE) {
        throw new IllegalArgumentException("slice " + slice);
      }
    }
  }
}
