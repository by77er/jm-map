package sharedmap.upload;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.WorldCode;

/** Chunks that wait a moment in memory, in case they change again, before they are sent. */
final class Waiting {
  private static final int MOST_REGIONS = 4;

  /** Since when it waits, in the clock's milliseconds. */
  private record Entry(Chunk chunk, long since) {}

  private final Map<Place, Entry> entries = new LinkedHashMap<>();

  void add(Captured c, long now) {
    entries.merge(
        c.place(),
        new Entry(c.chunk(), now),
        (old, add) -> new Entry(old.chunk.with(add.chunk), old.since));
  }

  int size() {
    return entries.size();
  }

  boolean has(Place p) {
    return entries.containsKey(p);
  }

  boolean anySince(long time) {
    return !entries.isEmpty() && entries.values().iterator().next().since <= time;
  }

  /** The longest-waiting chunks that can go together, once they have waited or there are plenty. */
  Optional<Batch> due(long waitingSince, int most, Predicate<WorldCode> accepted) {
    Optional<Map.Entry<Place, Entry>> first =
        entries.entrySet().stream().filter(e -> accepted.test(e.getKey().world())).findFirst();
    if (first.isEmpty()
        || (first.get().getValue().since > waitingSince && entries.size() < Body.MOST_CHUNKS)) {
      return Optional.empty();
    }
    Place start = first.get().getKey();
    Set<Long> regions = new HashSet<>();
    List<Chunk> chunks = new ArrayList<>();
    for (var e : entries.entrySet()) {
      Place p = e.getKey();
      if (chunks.size() == most) {
        break;
      }
      if (p.world().equals(start.world())
          && p.dimension() == start.dimension()
          && (regions.contains(p.region()) || regions.size() < MOST_REGIONS)) {
        regions.add(p.region());
        chunks.add(e.getValue().chunk);
      }
    }
    return Optional.of(new Batch(start.world(), start.dimension(), chunks));
  }

  /**
   * Forgets what was sent. A chunk that changed in the meantime stays; one that was only seen again
   * the same goes too.
   */
  void sent(Batch b) {
    for (Chunk c : b.chunks()) {
      entries.computeIfPresent(
          b.placeOf(c), (_, e) -> e.chunk.layers().equals(c.layers()) ? null : e);
    }
  }

  void clear() {
    entries.clear();
  }

  /** Everything, grouped as it goes to disk. */
  Map<Place.Group, List<Chunk>> grouped() {
    Map<Place.Group, List<Chunk>> out = new LinkedHashMap<>();
    entries.forEach((p, e) -> out.computeIfAbsent(p.group(), _ -> new ArrayList<>()).add(e.chunk));
    return out;
  }

  void forget(Place.Group group) {
    entries.keySet().removeIf(p -> p.group().equals(group));
  }

  /** Drops the longest-waiting ones. */
  int trimTo(int most) {
    int dropped = 0;
    var all = entries.keySet().iterator();
    while (entries.size() > most) {
      all.next();
      all.remove();
      dropped++;
    }
    return dropped;
  }
}
