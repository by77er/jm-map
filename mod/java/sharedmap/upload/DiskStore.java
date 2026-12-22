package sharedmap.upload;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;
import sharedmap.threads.OffGameThread;

/**
 * Unsent chunks that couldn't stay in memory. Each file holds one group of chunks as one packed
 * body, whose checksum shows any damage. A file goes as soon as its chunks are sent.
 */
final class DiskStore implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");
  private static final Duration KEPT = Duration.ofDays(30);

  /** Four letters and the number of chunks, so that counting them doesn't need unpacking. */
  private static final byte[] MAGIC = {'S', 'M', 'W', '1'};

  private static final int HEADER = MAGIC.length + Integer.BYTES;
  private static final Pattern NAME = Pattern.compile("(-?\\d+)\\.(-?\\d+)\\.smw");

  private record Saved(Path file, int chunks, long bytes, long savedAt) {}

  private final Path folder;
  private final FileChannel lock;

  /** Oldest first. */
  private final Map<Place.Group, Saved> files = new LinkedHashMap<>();

  private DiskStore(Path folder, FileChannel lock) {
    this.folder = folder;
    this.lock = lock;
  }

  /** Empty if another running game already uses this folder. */
  static Optional<DiskStore> open(Path folder, long now) throws IOException {
    OffGameThread.check();
    Files.createDirectories(folder);
    FileChannel lock =
        FileChannel.open(
            folder.resolve("in-use"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    if (!locked(lock)) {
      lock.close();
      return Optional.empty();
    }
    var store = new DiskStore(folder.resolve("waiting"), lock);
    store.list(now);
    return Optional.of(store);
  }

  private static boolean locked(FileChannel file) throws IOException {
    try {
      return file.tryLock() != null;
    } catch (OverlappingFileLockException _) {
      return false; // this same game has it
    }
  }

  private void list(long now) throws IOException {
    record Found(Place.Group group, Saved saved) {}
    List<Found> found = new ArrayList<>();
    for (Path file : SafeFiles.tidied(folder)) {
      Optional<Place.Group> group = groupOf(file);
      long savedAt = Files.getLastModifiedTime(file).toMillis();
      int chunks = countIn(file);
      if (group.isEmpty() || chunks == 0 || now - savedAt > KEPT.toMillis()) {
        Files.delete(file);
      } else {
        found.add(new Found(group.get(), new Saved(file, chunks, Files.size(file), savedAt)));
      }
    }
    found.sort(Comparator.comparingLong(f -> f.saved.savedAt));
    found.forEach(f -> files.put(f.group, f.saved));
  }

  private Optional<Place.Group> groupOf(Path file) {
    Path inside = folder.relativize(file);
    if (inside.getNameCount() != 3) {
      return Optional.empty();
    }
    Matcher name = NAME.matcher(inside.getName(2).toString());
    Optional<WorldCode> world = WorldCode.parse(inside.getName(0).toString());
    Optional<Dimension> dimension = Dimension.of("minecraft:" + inside.getName(1));
    if (world.isEmpty() || dimension.isEmpty() || !name.matches()) {
      return Optional.empty();
    }
    return Optional.of(
        new Place.Group(
            world.get(),
            dimension.get(),
            Integer.parseInt(name.group(1)),
            Integer.parseInt(name.group(2))));
  }

  private Path folderOf(Place.Group g) {
    return folder.resolve(g.world().hex()).resolve(g.dimension().path());
  }

  private Path fileOf(Place.Group g) {
    return folderOf(g).resolve(g.x() + "." + g.z() + ".smw");
  }

  private static int countIn(Path file) throws IOException {
    try (var in = Files.newInputStream(file)) {
      byte[] header = in.readNBytes(HEADER);
      return header.length == HEADER && Arrays.equals(header, 0, 4, MAGIC, 0, 4)
          ? ByteBuffer.wrap(header, MAGIC.length, Integer.BYTES).getInt()
          : 0;
    }
  }

  long bytes() {
    return files.values().stream().mapToLong(Saved::bytes).sum();
  }

  int chunks() {
    return files.values().stream().mapToInt(Saved::chunks).sum();
  }

  /** Adds chunks to their group's file. */
  void save(Place.Group group, List<Chunk> chunks, long now) throws IOException {
    Map<Place, Chunk> all = new LinkedHashMap<>();
    for (Chunk c : read(group)) {
      all.put(placeOf(group, c), c);
    }
    for (Chunk c : chunks) {
      all.merge(placeOf(group, c), c, Chunk::with);
    }
    write(group, List.copyOf(all.values()), now);
  }

  private static Place placeOf(Place.Group g, Chunk c) {
    return new Place(g.world(), g.dimension(), c.cx(), c.cz());
  }

  private void write(Place.Group group, List<Chunk> chunks, long savedAt) throws IOException {
    byte[] packed = new Body(group.dimension(), chunks).packed();
    byte[] content =
        ByteBuffer.allocate(HEADER + packed.length)
            .put(MAGIC)
            .putInt(chunks.size())
            .put(packed)
            .array();
    Path file = fileOf(group);
    SafeFiles.write(file, content);
    files.remove(group); // so that it moves to the end
    files.put(group, new Saved(file, chunks.size(), content.length, savedAt));
  }

  /** What a group's file holds. A damaged file is deleted: those chunks are seen again some day. */
  private List<Chunk> read(Place.Group group) throws IOException {
    Saved saved = files.get(group);
    if (saved == null) {
      return List.of();
    }
    try {
      byte[] content = Files.readAllBytes(saved.file);
      return Body.unpack(
              Arrays.copyOfRange(content, Math.min(HEADER, content.length), content.length))
          .chunks();
    } catch (IOException e) {
      LOG.warn("Dropped {} unsent chunks from a damaged file: {}", saved.chunks, e.toString());
      delete(group);
      return List.of();
    }
  }

  private void delete(Place.Group group) throws IOException {
    Saved saved = files.remove(group);
    if (saved != null) {
      Files.deleteIfExists(saved.file);
      deleteIfEmpty(folderOf(group));
      deleteIfEmpty(folder.resolve(group.world().hex()));
    }
  }

  private static void deleteIfEmpty(Path folder) throws IOException {
    try (var inside = Files.list(folder)) {
      if (inside.findAny().isPresent()) {
        return;
      }
    }
    Files.delete(folder);
  }

  /**
   * The longest-kept chunks, from as many files of one world and dimension as fit in an upload. A
   * file holds a group of eight by eight chunks, but often only a few of them.
   */
  Optional<Batch> oldest(int most, Predicate<WorldCode> accepted) throws IOException {
    Optional<Place.Group> first = Optional.empty();
    Set<Long> regions = new HashSet<>();
    List<Chunk> chunks = new ArrayList<>();
    for (Place.Group g : List.copyOf(files.keySet())) {
      if (chunks.size() >= most) {
        break;
      }
      if (!accepted.test(g.world()) || (first.isPresent() && !fits(first.get(), regions, g))) {
        continue;
      }
      List<Chunk> some = read(g);
      if (!some.isEmpty()) {
        first = first.or(() -> Optional.of(g));
        regions.add(g.region());
        chunks.addAll(some.subList(0, Math.min(most - chunks.size(), some.size())));
      }
    }
    return first.map(g -> new Batch(g.world(), g.dimension(), chunks));
  }

  /** Whether a group can go in one upload with the first: same world and dimension, few regions. */
  private static boolean fits(Place.Group first, Set<Long> regions, Place.Group g) {
    boolean roomForRegion = regions.contains(g.region()) || regions.size() < Waiting.MOST_REGIONS;
    return first.world().equals(g.world()) && first.dimension() == g.dimension() && roomForRegion;
  }

  /** Deletes what was sent, unless something newer was saved in its place. */
  void sent(Batch b) throws IOException {
    Map<Place.Group, List<Chunk>> byGroup = new HashMap<>();
    for (Chunk c : b.chunks()) {
      byGroup.computeIfAbsent(b.placeOf(c).group(), _ -> new ArrayList<>()).add(c);
    }
    for (var e : byGroup.entrySet()) {
      Saved saved = files.get(e.getKey());
      if (saved != null) {
        List<Chunk> left = new ArrayList<>(read(e.getKey()));
        if (left.removeAll(e.getValue())) {
          if (left.isEmpty()) {
            delete(e.getKey());
          } else {
            write(e.getKey(), left, saved.savedAt);
          }
        }
      }
    }
  }

  /** Deletes the oldest files until the rest fits. Returns how many chunks that cost. */
  int trimTo(long most) throws IOException {
    int dropped = 0;
    while (bytes() > most) {
      var oldest = files.entrySet().iterator().next();
      dropped += oldest.getValue().chunks;
      delete(oldest.getKey());
    }
    return dropped;
  }

  boolean has(Place.Group group) {
    return files.containsKey(group);
  }

  void clear() throws IOException {
    for (Place.Group g : List.copyOf(files.keySet())) {
      delete(g);
    }
  }

  @Override
  public void close() throws IOException {
    lock.close();
  }
}
