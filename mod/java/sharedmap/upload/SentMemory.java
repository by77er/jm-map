package sharedmap.upload;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.CRC32;
import sharedmap.threads.OffGameThread;

/**
 * Remembers the surfaces that were sent, so that an unchanged chunk isn't sent again each time the
 * player walks past. One number a chunk: 48 bits of its fingerprint, and the day it was sent.
 */
final class SentMemory {
  /** After this it is sent again, in case the map lost it or was started afresh. */
  private static final long DAYS = 2;

  private static final long MILLIS_A_DAY = 86_400_000L;
  private static final byte[] MAGIC = {'S', 'M', 'S', '1'};
  private static final int GROUP_BYTES = Long.BYTES * (1 + Place.Group.CHUNKS);

  private final Path file;

  /** By a hash of the group; longest unused first. */
  private final LinkedHashMap<Long, long[]> groups = new LinkedHashMap<>(16, 0.75f, true);

  private int mostGroups = Integer.MAX_VALUE;
  private long fileBytes;
  private boolean changed;

  SentMemory(Path file) {
    this.file = file;
  }

  /** Drops the longest unused ones beyond this size. */
  void limit(long bytes) {
    mostGroups = Math.toIntExact(bytes / GROUP_BYTES);
    trim();
  }

  private void trim() {
    while (groups.size() > mostGroups) {
      groups.pollFirstEntry();
    }
  }

  long fileBytes() {
    return fileBytes;
  }

  private static long hash(Place.Group g) {
    byte[] text =
        (g.world().hex() + " " + g.dimension().path() + " " + g.x() + " " + g.z())
            .getBytes(StandardCharsets.US_ASCII);
    long h = 0xcbf29ce484222325L; // FNV-1a
    for (byte b : text) {
      h = (h ^ b) * 0x100000001b3L;
    }
    return h;
  }

  private static long entry(long fingerprint, long now) {
    return fingerprint << 16 | (now / MILLIS_A_DAY & 0xffff);
  }

  boolean has(Place p, long fingerprint, long now) {
    long[] group = groups.get(hash(p.group()));
    if (group == null) {
      return false;
    }
    long known = group[Place.Group.indexOf(p)];
    long wanted = entry(fingerprint, now);
    long days = (wanted & 0xffff) - (known & 0xffff);
    return known >>> 16 == wanted >>> 16 && days >= 0 && days <= DAYS;
  }

  void add(Place p, long fingerprint, long now) {
    groups
            .computeIfAbsent(hash(p.group()), _ -> new long[Place.Group.CHUNKS])[
            Place.Group.indexOf(p)] =
        entry(fingerprint, now);
    changed = true;
    trim();
  }

  void clear() throws IOException {
    groups.clear();
    changed = false;
    fileBytes = 0;
    Files.deleteIfExists(file);
  }

  /** Reads the file. Damage only means that some chunks are sent once more. */
  void load() throws IOException {
    OffGameThread.check();
    if (!Files.exists(file)) {
      return;
    }
    byte[] all = Files.readAllBytes(file);
    int end = all.length - Long.BYTES;
    if (end < MAGIC.length
        || (end - MAGIC.length) % GROUP_BYTES != 0
        || !Arrays.equals(all, 0, MAGIC.length, MAGIC, 0, MAGIC.length)
        || crc(all, end) != ByteBuffer.wrap(all, end, Long.BYTES).getLong()) {
      Files.delete(file);
      return;
    }
    fileBytes = all.length;
    ByteBuffer in = ByteBuffer.wrap(all, MAGIC.length, end - MAGIC.length);
    while (in.hasRemaining()) {
      long key = in.getLong();
      long[] group = new long[Place.Group.CHUNKS];
      in.asLongBuffer().get(group);
      in.position(in.position() + group.length * Long.BYTES);
      groups.put(key, group);
    }
  }

  void save() throws IOException {
    if (!changed) {
      return;
    }
    ByteBuffer out =
        ByteBuffer.allocate(MAGIC.length + groups.size() * GROUP_BYTES + Long.BYTES).put(MAGIC);
    for (Map.Entry<Long, long[]> e : groups.sequencedEntrySet()) {
      out.putLong(e.getKey());
      for (long l : e.getValue()) {
        out.putLong(l);
      }
    }
    out.putLong(crc(out.array(), out.position()));
    SafeFiles.write(file, out.array());
    fileBytes = out.capacity();
    changed = false;
  }

  private static long crc(byte[] content, int length) {
    var crc = new CRC32();
    crc.update(content, 0, length);
    return crc.getValue();
  }
}
