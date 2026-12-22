package sharedmap.capture;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.Optional;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;

/**
 * Decides what to copy and when. Runs on the game thread, so it only ever copies parts of a few
 * chunks each tick, within a budget. What doesn't fit waits for a later tick, as a position rather
 * than as data. The scanner does the rest.
 *
 * <p>There are no lambdas here on purpose: Java links each of them the first time it runs, which
 * takes a millisecond or more, in the middle of a frame.
 */
public final class Capture {
  /** Ticks to wait after a chunk arrives, for its light and neighbours. */
  private static final int AFTER_LOAD = 20;

  /** Ticks to wait after a chunk's light arrives, for the game to spread it. */
  private static final int AFTER_LIGHT = 10;

  /** Ticks to wait again for a chunk whose light isn't there yet. */
  private static final int LIGHT_LATER = 20;

  /** Ticks to wait after a change, for the changes that follow it. */
  private static final int AFTER_CHANGE = 60;

  /** A chunk that keeps changing, such as a farm, is looked at no more often than this. */
  private static final int AT_LEAST_BETWEEN = 200;

  private static final int MOST_CHECKED = 256;
  private static final long NEVER = -1;

  private final Scanner scanner;
  private final Budget budget = new Budget();
  private long tick;
  private Optional<Place> place = Optional.empty();
  private Optional<WorldCode> recording = Optional.empty();

  /** The level the player is in, and what is known about it. */
  private record Place(ClientLevel level, Optional<Dimension> dimension)
      implements CaveCopies.Chunks {
    static Place of(ClientLevel level) {
      return new Place(level, Dimension.of(level.dimension().identifier().toString()));
    }

    /** The Nether has none: from above there is only its bedrock roof. */
    boolean hasSurface() {
      return dimension.isPresent() && dimension.get() != Dimension.NETHER;
    }

    boolean hasCaves() {
      return dimension.isPresent() && dimension.get() != Dimension.END;
    }

    @Override
    public @Nullable LevelChunk chunk(long key) {
      LevelChunk c = level.getChunkSource().getChunk(cx(key), cz(key), ChunkStatus.FULL, false);
      return c == null || c.isEmpty() ? null : c;
    }
  }

  private final LongSet loaded = new LongOpenHashSet();

  /** Chunks due whose light isn't there yet. */
  private final LongSet later = new LongOpenHashSet();

  /** Each chunk to look at, with the tick it's due. */
  private final Long2LongLinkedOpenHashMap due = new Long2LongLinkedOpenHashMap();

  private final Long2LongLinkedOpenHashMap lastLook = new Long2LongLinkedOpenHashMap();
  private Optional<CaveCopies> caves = Optional.empty();
  private Optional<BlockPos> cavesFrom = Optional.empty();
  private long cavesTick;
  private boolean cavesChanged;

  public Capture(Scanner scanner) {
    this.scanner = scanner;
    due.defaultReturnValue(NEVER);
    lastLook.defaultReturnValue(-AT_LEAST_BETWEEN);
  }

  /** Uses the collections here once, so that their classes are loaded. See {@link Scanner}. */
  static void loadCollections() {
    var map = new Long2LongLinkedOpenHashMap(new long[] {1}, new long[] {1});
    ObjectIterator<Long2LongMap.Entry> entries = map.long2LongEntrySet().iterator();
    entries.next();
    entries.remove();
    var set = new LongOpenHashSet(new long[] {1});
    LongIterator all = set.iterator();
    all.nextLong();
  }

  static long key(int cx, int cz) {
    return (long) cx << 32 | (cz & 0xffffffffL);
  }

  static int cx(long key) {
    return (int) (key >> 32);
  }

  static int cz(long key) {
    return (int) key;
  }

  private static long key(ChunkPos p) {
    return key(p.x(), p.z());
  }

  public void chunkLoaded(ClientLevel level, LevelChunk chunk) {
    enter(level);
    long key = key(chunk.getPos());
    loaded.add(key);
    if (recording.isPresent() && Place.of(level).hasSurface()) {
      due.put(key, tick + AFTER_LOAD);
    }
  }

  /** The last chance to see it, and it still has its data. */
  public void chunkUnloaded(ClientLevel level, LevelChunk chunk) {
    if (!isHere(level)) {
      return;
    }
    long key = key(chunk.getPos());
    loaded.remove(key);
    lastLook.remove(key);
    if (due.remove(key) != NEVER
        && budget.isLeft()
        && scanner.hasRoom()
        && !chunk.isEmpty()
        && hasLight(level, chunk.getPos().x(), chunk.getPos().z())) {
      budget.startStep();
      look(chunk);
      budget.endStep();
    }
  }

  public void blockChanged(ClientLevel level, BlockPos pos) {
    if (recording.isEmpty() || !isHere(level)) {
      return;
    }
    if (cavesFrom.isPresent() && pos.distManhattan(cavesFrom.get()) <= CaveCopies.NOTICED) {
      cavesChanged = true;
    }
    long key = key(pos.getX() >> 4, pos.getZ() >> 4);
    // The Nether has no surface to look at again: a change there shows only in its caves.
    boolean hasSurface = place.map(Place::hasSurface).orElse(false);
    if (hasSurface
        && !due.containsKey(key)
        && loaded.contains(key)
        && mayBeSeenFromAbove(level, pos)) {
      due.put(key, Math.max(tick + AFTER_CHANGE, lastLook.get(key) + AT_LEAST_BETWEEN));
    }
  }

  /**
   * The game brought light for a chunk: when it arrives, after the chunk itself, or later when the
   * server sends a change of light. A copy made before it would be dark, so the chunk is looked at
   * again.
   */
  public void lightArrived(ClientLevel level, int cx, int cz) {
    if (recording.isEmpty() || !isHere(level) || !place.map(Place::hasSurface).orElse(false)) {
      return;
    }
    long key = key(cx, cz);
    if (!loaded.contains(key)) {
      return;
    }
    long soon = tick + AFTER_LIGHT;
    long already = due.get(key);
    if (already == NEVER || already < soon) {
      due.put(key, Math.max(soon, lastLook.get(key) + AT_LEAST_BETWEEN));
    }
  }

  /**
   * Whether the game has put the chunk's light in place. A chunk comes with its light, but the game
   * applies the light later, a few chunks a frame; flying fast, that can be seconds later.
   */
  static boolean hasLight(ClientLevel level, int cx, int cz) {
    return level.getChunkSource().getLightEngine().lightOnInColumn(SectionPos.getZeroNode(cx, cz));
  }

  /** Well under solid ground a change can't show. */
  private static boolean mayBeSeenFromAbove(ClientLevel level, BlockPos pos) {
    int x = pos.getX();
    int z = pos.getZ();
    int top = level.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
    int solid = level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z);
    return pos.getY() >= Math.min(top, solid) - 1
        || !level.getFluidState(new BlockPos(x, top - 1, z)).isEmpty();
  }

  private boolean isHere(ClientLevel level) {
    return place.isPresent() && place.get().level == level;
  }

  /** Until the next tick says so, nothing is recorded in a new level. */
  private void enter(ClientLevel level) {
    if (!isHere(level)) {
      forget();
      place = Optional.of(Place.of(level));
    }
  }

  private void forget() {
    place = Optional.empty();
    recording = Optional.empty();
    loaded.clear();
    stopLooking();
  }

  private void stopLooking() {
    due.clear();
    lastLook.clear();
    caves = Optional.empty();
    cavesFrom = Optional.empty();
  }

  /** The player leaves. What they changed last is still worth having, as far as it fits. */
  public void leave() {
    budget.startTick();
    if (recording.isPresent()) {
      surfaces(Long.MAX_VALUE);
    }
    forget();
  }

  /**
   * Once a tick.
   *
   * @param world the world to record, or empty where nothing may be
   */
  public void tick(ClientLevel level, LocalPlayer player, Optional<WorldCode> world) {
    budget.startTick();
    tick++;
    enter(level);
    var here = Place.of(level);
    if (!world.equals(recording)) {
      recording = world;
      stopLooking();
      if (world.isPresent() && here.hasSurface()) {
        LongIterator all = loaded.iterator();
        while (all.hasNext()) {
          due.put(all.nextLong(), tick);
        }
      }
    }
    if (world.isPresent()) {
      if (here.hasSurface()) {
        surfaces(tick);
      }
      if (here.hasCaves()) {
        caves(here, player);
      }
    }
  }

  private void surfaces(long dueBy) {
    if (place.isEmpty()) {
      return;
    }
    Place here = place.get();
    int checked = 0;
    later.clear();
    // In the order they were added, which is nearly the order they are due.
    ObjectIterator<Long2LongMap.Entry> all = due.long2LongEntrySet().iterator();
    while (all.hasNext() && checked < MOST_CHECKED && budget.isLeft() && scanner.hasRoom()) {
      checked++;
      Long2LongMap.Entry next = all.next();
      if (next.getLongValue() <= dueBy) {
        long key = next.getLongKey();
        all.remove();
        if (!hasLight(here.level, cx(key), cz(key))) {
          later.add(key);
          continue;
        }
        budget.startStep();
        look(here, key);
        budget.endStep();
      }
    }
    if (dueBy != Long.MAX_VALUE) {
      LongIterator waiting = later.iterator();
      while (waiting.hasNext()) {
        due.put(waiting.nextLong(), dueBy + LIGHT_LATER);
      }
    }
  }

  private void look(Place here, long key) {
    LevelChunk chunk = here.chunk(key);
    if (chunk != null) {
      look(chunk);
      lastLook.put(key, tick);
    }
  }

  private void look(LevelChunk chunk) {
    Optional<Job.Scene> scene = scene();
    if (scene.isPresent()) {
      scanner.offer(new Job.Surface(scene.get(), Snapshot.surface(chunk)));
    }
  }

  private Optional<Job.Scene> scene() {
    if (recording.isEmpty() || place.isEmpty() || place.get().dimension.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        new Job.Scene(recording.get(), place.get().dimension.get(), System.currentTimeMillis()));
  }

  private void caves(Place here, LocalPlayer player) {
    if (caves.isEmpty()) {
      var eyes = BlockPos.containing(player.getEyePosition());
      if (cavesAreDue(eyes) && !player.isSpectator() && !player.isRemoved()) {
        cavesTick = tick;
        cavesFrom = Optional.of(eyes);
        cavesChanged = false;
        caves = Optional.of(new CaveCopies(eyes));
      }
      return;
    }
    CaveCopies copies = caves.get();
    while (!copies.isComplete() && budget.isLeft()) {
      budget.startStep();
      copies.next(here);
      budget.endStep();
    }
    if (copies.isComplete() && scanner.hasRoom()) {
      Optional<Job.Scene> scene = scene();
      if (scene.isPresent()) {
        scanner.offer(new Job.Caves(scene.get(), copies.copies(), copies.from()));
      }
      caves = Optional.empty();
    }
  }

  private boolean cavesAreDue(BlockPos eyes) {
    long since = tick - cavesTick;
    boolean moved = cavesFrom.isEmpty() || eyes.distManhattan(cavesFrom.get()) >= CaveCopies.MOVED;
    return since >= CaveCopies.AT_LEAST_BETWEEN
        && (moved || cavesChanged || since >= CaveCopies.AT_MOST_BETWEEN);
  }

  /** Whether everything seen so far was handed over. For tests. */
  public boolean isIdle() {
    return due.isEmpty() && caves.isEmpty();
  }
}
