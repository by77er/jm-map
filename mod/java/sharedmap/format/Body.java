package sharedmap.format;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import sharedmap.threads.OffGameThread;

/**
 * An upload, version 1 of map-mod/PROTOCOL.md. The mod keeps unsent chunks on disk in the same
 * form.
 */
public record Body(Dimension dimension, List<Chunk> chunks) {
  public static final int MOST_CHUNKS = 64;
  public static final int MOST_PACKED = 2 * 1024 * 1024;
  static final int MOST_UNPACKED = 16 * 1024 * 1024;

  public Body {
    chunks = List.copyOf(chunks);
    if (chunks.isEmpty() || chunks.size() > MOST_CHUNKS) {
      throw new IllegalArgumentException(chunks.size() + " chunks");
    }
  }

  public byte[] packed() {
    OffGameThread.check();
    var out = new ByteArrayOutputStream();
    try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
      gzip.write(unpacked());
    } catch (IOException e) {
      throw new UncheckedIOException("in memory", e);
    }
    return out.toByteArray();
  }

  byte[] unpacked() {
    return BodyWriter.body(this);
  }

  public static Body unpack(byte[] packed) throws IOException {
    OffGameThread.check();
    try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(packed))) {
      byte[] raw = in.readNBytes(MOST_UNPACKED + 1);
      if (raw.length > MOST_UNPACKED) {
        throw new DamagedBodyException("too big");
      }
      return new BodyReader(raw).body();
    }
  }
}
