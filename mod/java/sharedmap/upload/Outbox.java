package sharedmap.upload;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.Chunk;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.format.WorldCode;

/** Every unsent chunk, in memory or on disk, and what was sent before. Belongs to one thread. */
final class Outbox implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");

  /** Chunks in memory; more than this go to disk. */
  private static final int MOST_IN_MEMORY = 512;

  /** The part of the disk limit for remembering what was sent: about 5 of 64 MB. */
  private static final int SENT_SHARE = 12;

  private final Waiting waiting = new Waiting();
  private final SentMemory sent;

  /** Empty if another running game uses the folder. Then chunks only stay in memory. */
  private final Optional<DiskStore> disk;

  private long diskLimit = Settings.DEFAULT.diskLimitBytes();

  Outbox(Path folder) throws IOException {
    Files.createDirectories(folder);
    disk = DiskStore.open(folder, System.currentTimeMillis());
    sent = new SentMemory(folder.resolve("sent"));
    if (disk.isPresent()) {
      sent.load();
    } else {
      LOG.info("Another game uses {}, so unsent chunks stay in memory", folder.getFileName());
    }
  }

  int chunks() {
    return waiting.size() + disk.map(DiskStore::chunks).orElse(0);
  }

  long diskBytes() {
    return disk.map(DiskStore::bytes).orElse(0L) + sent.fileBytes();
  }

  void limitDisk(long bytes) throws IOException {
    diskLimit = bytes;
    sent.limit(bytes / SENT_SHARE);
    trim();
  }

  /** Takes a chunk, unless the map already has it like this. */
  void add(Captured c, long now) throws IOException {
    Place place = c.place();
    boolean sameMayBeWaiting =
        waiting.has(place) || (disk.isPresent() && disk.get().has(place.group()));
    List<Layer> layers = new ArrayList<>(c.chunk().layers());
    if (!sameMayBeWaiting) {
      layers.removeIf(l -> wasSent(place, l));
    }
    if (layers.isEmpty()) {
      return;
    }
    Chunk chunk = c.chunk();
    waiting.add(
        new Captured(
            c.world(), c.dimension(), new Chunk(chunk.cx(), chunk.cz(), chunk.seenAt(), layers)),
        now);
    if (waiting.size() > MOST_IN_MEMORY) {
      store();
    }
  }

  private boolean wasSent(Place place, Layer l) {
    return switch (l.part()) {
      case Part.Surface _ -> sent.has(place, l.fingerprint(), System.currentTimeMillis());
      case Part.Cave _ -> false; // only new cave floors get here
    };
  }

  /** What to send next, if anything has waited long enough. */
  Optional<Batch> next(long waitingSince, int most, Predicate<WorldCode> accepted)
      throws IOException {
    Optional<Batch> fromMemory = waiting.due(waitingSince, most, accepted);
    if (fromMemory.isPresent() || disk.isEmpty()) {
      return fromMemory;
    }
    return disk.get().oldest(most, accepted);
  }

  boolean anyInMemorySince(long time) {
    return waiting.anySince(time);
  }

  /** These chunks are done with: the server has them, or will never take them. */
  void done(Batch b) throws IOException {
    long now = System.currentTimeMillis();
    for (Chunk c : b.chunks()) {
      for (Layer l : c.layers()) {
        if (l.part() instanceof Part.Surface) {
          sent.add(b.placeOf(c), l.fingerprint(), now);
        }
      }
    }
    waiting.sent(b);
    if (disk.isPresent()) {
      disk.get().sent(b);
    }
  }

  /** Moves everything from memory to disk. */
  void store() throws IOException {
    if (disk.isEmpty()) {
      reportDropped(waiting.trimTo(MOST_IN_MEMORY));
      return;
    }
    try {
      for (var group : waiting.grouped().entrySet()) {
        disk.get().save(group.getKey(), group.getValue(), System.currentTimeMillis());
        waiting.forget(group.getKey());
      }
      trim();
    } finally {
      reportDropped(waiting.trimTo(MOST_IN_MEMORY));
    }
  }

  private void trim() throws IOException {
    if (disk.isPresent()) {
      reportDropped(disk.get().trimTo(diskLimit - diskLimit / SENT_SHARE));
    }
  }

  private static void reportDropped(int chunks) {
    if (chunks > 0) {
      LOG.warn("No room for the {} oldest unsent chunks, so they were dropped", chunks);
    }
  }

  void saveSent() throws IOException {
    if (disk.isPresent()) {
      sent.save();
    }
  }

  /** Another map server or friend: it doesn't have what the last one got. */
  void forgetSent() throws IOException {
    sent.clear();
  }

  void clear() throws IOException {
    waiting.clear();
    sent.clear();
    if (disk.isPresent()) {
      disk.get().clear();
    }
  }

  @Override
  public void close() throws IOException {
    try {
      store();
      saveSent();
    } finally {
      if (disk.isPresent()) {
        disk.get().close();
      }
    }
  }
}
