package sharedmap.upload;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.Body;
import sharedmap.format.WorldCode;

/**
 * Keeps what the player saw until the map server has it.
 *
 * <p>One thread owns everything in here and deals with one message at a time. Requests run on
 * threads of their own and come back as messages. Everyone else sends messages, which never waits
 * for the disk or the network, and looks at {@link #status}, which never changes once published.
 */
public final class Courier implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");
  private static final int MOST_UNREAD = 256;
  private static final Duration LONGEST_NAP = Duration.ofMinutes(1);
  private static final Duration AFTER_A_MISHAP = Duration.ofSeconds(30);
  private static final Duration SAVE_EVERY = Duration.ofMinutes(10);
  private static final Duration LAST_WORDS = Duration.ofSeconds(5);
  private static final Duration GOODBYE = Duration.ofSeconds(2);
  private static final long MOVED_EVERY = 3_000;
  private static final long STILL_EVERY = 10_000;

  private final BlockingQueue<Message> inbox = new LinkedBlockingQueue<>();

  /** Bounds the chunks in the inbox. The few other messages always fit. */
  private final Semaphore room = new Semaphore(MOST_UNREAD);

  private final Thread thread = new Thread(this::run, "Shared Map courier");
  private final Path folder;
  private final SettingsFile settingsFile;
  private final Timing timing;
  private final Consumer<Notice> notices;
  private final MapServer server = new GrpcFirst();
  private final Supplier<String> player;
  private volatile Status status = Status.AT_START;

  /** The question that is out, if any. */
  private sealed interface Asked {
    record Nothing() implements Asked {}

    record Hello(long question) implements Asked {}

    record Upload(long question, Batch batch, int bytes) implements Asked {}

    record Have(long question, Batch batch, HaveQuestion layers) implements Asked {}
  }

  // From here on, only the courier's own thread. Times are in milliseconds of System.nanoTime.
  private Settings settings = Settings.DEFAULT;
  private Optional<WorldCode> world = Optional.empty();
  private KnownMap known = KnownMap.NONE;
  private Link link = new Link.Connecting();
  private Asked asked = new Asked.Nothing();
  private long questions;
  private boolean helloDue = true;

  /** The player changed something or pressed Test, and wants to know. */
  private boolean testing;

  private boolean heardFromServer;
  private int failures;
  private int refusals;
  private int mostChunks = Body.MOST_CHUNKS;
  private int mostBytes = Body.MOST_PACKED;
  private long notBefore = now();
  private long lastHello = now();
  private long lastSave = now();
  // The player's marker. Its requests go beside the others, so that a long upload never holds it
  // up.
  private Set<String> features = Set.of();
  private Optional<CompletableFuture<SignIn>> signingIn = Optional.empty();
  private long signInQuestion = -1;
  // Asking first is worth it only for more than this; it is turned off if the map answers oddly.
  private static final int ASK_FIRST_BYTES = 2048;
  private boolean askFirst = true;
  private Optional<Checked> checked = Optional.empty();
  private long skippedLayers;
  private long skippedChunks;

  /** A batch the map was asked about, and what it still needs of it. */
  private record Checked(Batch batch, Batch rest) {}

  private Optional<Spot> spot = Optional.empty();

  /** The player came back after dying, and the next position sent says so. */
  private boolean died;

  private Optional<Spot> spotSent = Optional.empty();
  private long spotSentAt;
  private long spotQuestion = -1;
  private Optional<WorldCode> markerIn = Optional.empty();
  private Optional<WorldCode> dropping = Optional.empty();
  private long spotNotBefore;
  private boolean markerRefused;

  private final Set<Notice> told = new HashSet<>();
  private String lastMishap = "";
  private long sentChunks;
  private long sentBytes;
  private long requests;

  /**
   * @param folder where unsent chunks go; safe to delete while the game is closed
   * @param notices called on the courier's thread
   * @param player the player's Minecraft name, which goes along with the code
   */
  public Courier(
      Path folder, Path settingsFile, Consumer<Notice> notices, Supplier<String> player) {
    this(folder, settingsFile, notices, Timing.NORMAL, player);
  }

  /** For tests, as the player Tester. */
  Courier(Path folder, Path settingsFile, Consumer<Notice> notices, Timing timing) {
    this(folder, settingsFile, notices, timing, () -> "Tester");
  }

  Courier(
      Path folder,
      Path settingsFile,
      Consumer<Notice> notices,
      Timing timing,
      Supplier<String> player) {
    this.player = player;
    this.folder = folder;
    this.settingsFile = new SettingsFile(settingsFile);
    this.notices = notices;
    this.timing = timing;
    thread.setPriority(Thread.MIN_PRIORITY);
    thread.setDaemon(true);
  }

  public void start() {
    thread.start();
  }

  public Status status() {
    return status;
  }

  /**
   * Hands over a chunk. Waits while the courier is far behind, so never call it on the game thread.
   */
  public void take(Captured c) throws InterruptedException {
    room.acquire();
    inbox.add(new Message.Seen(c));
  }

  /** Asks the map for a sign-in link. The answer comes on the courier's thread. */
  public CompletableFuture<SignIn> signIn() {
    var answer = new CompletableFuture<SignIn>();
    inbox.add(new Message.AskSignIn(answer));
    return answer;
  }

  /** Where the player is. Cheap enough for the game thread, about once a second. */
  public void position(Spot s) {
    inbox.add(new Message.Position(s));
  }

  public void configure(Settings s) {
    inbox.add(new Message.Configure(s));
  }

  public void enter(Optional<WorldCode> w) {
    inbox.add(new Message.Enter(w));
  }

  public void askNow() {
    inbox.add(new Message.AskNow());
  }

  public void clear() {
    inbox.add(new Message.Clear());
  }

  /** Puts everything on disk and stops. Waits for that, so never call it on the game thread. */
  @Override
  public void close() {
    inbox.add(new Message.Quit());
    try {
      if (!thread.join(LAST_WORDS)) {
        LOG.warn("Unsent chunks weren't saved in time");
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private static long now() {
    return System.nanoTime() / 1_000_000;
  }

  private void run() {
    try (Outbox outbox = open()) {
      long nap = 0;
      while (true) {
        Message m = inbox.poll(nap, TimeUnit.MILLISECONDS);
        if (m instanceof Message.Quit) {
          goodbye();
          return;
        }
        nap = step(outbox, Optional.ofNullable(m));
      }
    } catch (IOException e) {
      LOG.error("Shared Map can't use its folder, so nothing is recorded", e);
    } catch (InterruptedException _) {
      LOG.debug("Interrupted");
    }
  }

  private Outbox open() throws IOException {
    settings = settingsFile.load();
    var outbox = new Outbox(folder);
    outbox.limitDisk(settings.diskLimitBytes());
    recall(outbox);
    LOG.info("Shared Map is ready ({})", settings);
    return outbox;
  }

  /** What was learned earlier about the server in the settings, if it is the same one. */
  private void recall(Outbox outbox) throws IOException {
    known = KnownMap.load(knownFile());
    if (!known.server().equals(settings.address())) {
      known = KnownMap.NONE;
      outbox.forgetSent();
    }
  }

  private Path knownFile() {
    return folder.resolve("map.json");
  }

  /** Deals with one message and says how long to wait for the next. One mishap never stops it. */
  private long step(Outbox outbox, Optional<Message> message) {
    long nap;
    try {
      if (message.isPresent()) {
        handle(outbox, message.get());
      }
      nap = act(outbox);
    } catch (IOException | RuntimeException e) {
      report(e);
      nap = AFTER_A_MISHAP.toMillis();
    }
    publish(outbox);
    return nap;
  }

  /** Logs a mishap, but not the same one over and over. */
  private void report(Exception e) {
    if (!e.toString().equals(lastMishap)) {
      lastMishap = e.toString();
      LOG.warn("Shared Map had a problem and carries on", e);
    }
  }

  private void handle(Outbox outbox, Message message) throws IOException {
    switch (message) {
      case Message.Seen(Captured c) -> {
        room.release();
        if (isWanted(c.world())) {
          outbox.add(c, now());
        }
      }
      case Message.Position(Spot s) -> {
        died |= s.died();
        spot = Optional.of(s.withDied(false));
      }
      case Message.AskSignIn(var answer) -> askSignIn(answer);
      case Message.Configure(Settings s) -> configure(outbox, s);
      case Message.Enter(Optional<WorldCode> w) -> {
        world = w;
        spot = Optional.empty();
        died = false;
        markerRefused = false;
        told.remove(Notice.Trouble.SERVER_NOT_ACCEPTED);
        told.removeIf(n -> n instanceof Notice.Sharing);
        if (w.isPresent()) {
          startOver();
        } else {
          outbox.store();
          outbox.saveSent();
        }
      }
      case Message.AskNow() -> {
        testing = true;
        startOver();
      }
      case Message.Clear() -> outbox.clear();
      case Message.Answered(long question, Answer a) -> answered(outbox, question, a);
      case Message.Quit() -> throw new IllegalStateException("handled by the loop");
    }
  }

  private void configure(Outbox outbox, Settings s) throws IOException {
    if (s.equals(settings)) {
      return;
    }
    boolean otherServer = !s.address().equals(settings.address());
    boolean otherKey = !s.key().equals(settings.key());
    settings = s;
    if (otherServer) {
      recall(outbox);
    }
    if (otherServer || otherKey) {
      asked = new Asked.Nothing(); // an answer still under way isn't about these
      checked = Optional.empty();
      outbox.forgetSent();
    }
    told.clear();
    testing = true;
    startOver();
    outbox.limitDisk(s.diskLimitBytes());
    settingsFile.save(s);
  }

  /** Forgets earlier failures and asks the server who and what it is. */
  private void startOver() {
    helloDue = true;
    failures = 0;
    if (!(link instanceof Link.Retrying(Link.Problem why, _) && why == Link.Problem.BUSY)) {
      notBefore = Math.min(notBefore, now()); // but if the server asked for a pause, it gets it
      link = new Link.Connecting();
    }
  }

  /** The code as typed, with the player's name for the map. */
  private Optional<Key> key() {
    return settings.parsedKey().map(k -> k.forPlayer(player.get()));
  }

  /** Does whatever is due and says how long until something else may be. */
  private long act(Outbox outbox) throws IOException {
    long now = now();
    if (now - lastSave > SAVE_EVERY.toMillis()) {
      lastSave = now;
      outbox.saveSent();
    }
    Optional<ServerAddress> address = settings.parsedAddress();
    Optional<Key> key = key();
    if (address.isEmpty()) {
      link = new Link.BadAddress();
    } else if (settings.key().isEmpty()) {
      link = new Link.NoKey();
    } else if (key.isEmpty()) {
      link = new Link.Stopped(Link.Reason.BAD_KEY);
    } else {
      talk(outbox, address.get(), key.get(), now);
    }
    if (address.isPresent() && key.isPresent()) {
      marker(address.get(), key.get(), now);
    }
    storeIfStuck(outbox, now);
    return nap(now);
  }

  private void talk(Outbox outbox, ServerAddress address, Key key, long now) throws IOException {
    if (!(asked instanceof Asked.Nothing) || link instanceof Link.Stopped || now < notBefore) {
      return;
    }
    if (world.isEmpty() && !testing && outbox.chunks() == 0) {
      link = link instanceof Link.Connected ? link : new Link.Idle();
      return;
    }
    if (helloDue || (isWorldRefused() && now - lastHello > timing.askAgain().toMillis())) {
      helloDue = false;
      lastHello = now;
      asked = new Asked.Hello(ask(() -> server.hello(address, key)));
      return;
    }
    if (checked.isPresent()) {
      Checked c = checked.get();
      checked = Optional.empty();
      upload(outbox, address, key, c.batch(), c.rest());
      return;
    }
    Optional<Batch> next =
        outbox.next(now - timing.settle().toMillis(), mostChunks, this::isWanted);
    if (next.isEmpty()) {
      return;
    }
    Batch batch = next.get();
    byte[] body = batch.body().packed();
    if (askFirst && features.contains("have") && body.length > ASK_FIRST_BYTES) {
      var q = HaveQuestion.of(batch);
      if (!q.isEmpty()) {
        asked = new Asked.Have(ask(() -> server.have(address, key, batch.world(), q)), batch, q);
        return;
      }
    }
    upload(outbox, address, key, batch, batch);
  }

  /** Sends what the map needs of a batch, and then counts the whole of it as done. */
  private void upload(Outbox outbox, ServerAddress address, Key key, Batch batch, Batch rest)
      throws IOException {
    byte[] body = rest.body().packed();
    if (body.length > mostBytes) {
      tooBig(outbox, batch);
      return;
    }
    long question = ask(() -> server.send(address, key, rest.world(), body));
    asked = new Asked.Upload(question, batch, body.length);
  }

  /**
   * Keeps the marker where the player is: every few seconds while they move, and less often while
   * they don't, which also tells the map that they are still there. One request at a time, so that
   * taking it away always comes last.
   */
  private void marker(ServerAddress address, Key key, long now) {
    if (spotQuestion >= 0 || now < spotNotBefore) {
      return;
    }
    boolean wanted =
        settings.shareLocation()
            && features.contains("position")
            && !markerRefused
            && link instanceof Link.Connected
            && spot.isPresent()
            && world.filter(this::isWanted).isPresent();
    if (wanted) {
      long every = spot.equals(spotSent) && !died ? STILL_EVERY : MOVED_EVERY;
      if (spotSent.isEmpty() || now - spotSentAt >= every) {
        Spot s = spot.get().withDied(died);
        died = false;
        WorldCode w = world.get();
        spotSent = spot;
        spotSentAt = now;
        markerIn = world;
        spotQuestion = ask(() -> server.position(address, key, w, s));
      }
    } else {
      died = false; // a death is only news to a map that shows the marker
    }
    if (!wanted && markerIn.isPresent()) {
      WorldCode w = markerIn.get();
      markerIn = Optional.empty();
      dropping = Optional.of(w);
      spotSent = Optional.empty();
      spotQuestion = ask(() -> server.dropPosition(address, key, w, timing.longestRetry()));
    }
  }

  /** Takes the marker away when the game ends, if there is time. */
  private void goodbye() {
    Optional<ServerAddress> address = settings.parsedAddress();
    Optional<Key> key = key();
    if (markerIn.isEmpty() || address.isEmpty() || key.isEmpty()) {
      return;
    }
    try {
      server.dropPosition(address.get(), key.get(), markerIn.get(), GOODBYE);
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }

  private interface Question {
    Answer ask() throws InterruptedException;
  }

  private long ask(Question q) {
    long question = ++questions;
    Thread.ofVirtual()
        .name("Shared Map request")
        .start(() -> {
          Answer a = new Answer.Failed(Link.Problem.NO_ANSWER);
          try {
            a = q.ask();
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
          } finally {
            inbox.add(new Message.Answered(question, a));
          }
        });
    return question;
  }

  private void answered(Outbox outbox, long question, Answer answer) throws IOException {
    if (question == signInQuestion) {
      signInQuestion = -1;
      SignIn result =
          switch (answer) {
            case Answer.SignInLink(var link) -> new SignIn.Ready(link);
            case Answer.SlowDown _ -> new SignIn.Unavailable(SignIn.Why.TOO_MANY);
            default -> new SignIn.Unavailable(SignIn.Why.FAILED);
          };
      signingIn.ifPresent(f -> f.complete(result));
      signingIn = Optional.empty();
      return;
    }
    if (question == spotQuestion) {
      spotQuestion = -1;
      Optional<WorldCode> dropped = dropping;
      dropping = Optional.empty();
      switch (answer) {
        case Answer.Accepted _ -> {}
        case Answer.Stop _, Answer.WrongWorld _ -> {
          markerRefused = true; // until the next join
          markerIn = Optional.empty();
        }
        default -> {
          // A lost position doesn't matter, the next one comes soon; a lost goodbye does.
          spotNotBefore = now() + MOVED_EVERY / 2;
          if (dropped.isPresent() && markerIn.isEmpty()) {
            markerIn = dropped;
          }
        }
      }
      return;
    }
    switch (asked) {
      case Asked.Hello(long expected) when expected == question -> {
        asked = new Asked.Nothing();
        greeted(answer);
      }
      case Asked.Upload(long expected, Batch batch, int bytes) when expected == question -> {
        asked = new Asked.Nothing();
        delivered(outbox, batch, bytes, answer);
      }
      case Asked.Have(long expected, Batch batch, HaveQuestion q) when expected == question -> {
        asked = new Asked.Nothing();
        checked(outbox, batch, q, answer);
      }
      case Asked.Nothing(), Asked.Hello(_), Asked.Upload(_, _, _), Asked.Have(_, _, _) -> {}
    }
  }

  /**
   * Asks with the server the player is on, or else with any the map takes: the key decides who
   * signs in, and the map wants to know where from.
   */
  private void askSignIn(CompletableFuture<SignIn> answer) {
    Optional<ServerAddress> address = settings.parsedAddress();
    Optional<Key> key = key();
    Optional<WorldCode> from =
        world
            .filter(known.worlds()::containsKey)
            .or(() -> known.worlds().keySet().stream().findFirst());
    if (!(link instanceof Link.Connected) || address.isEmpty() || key.isEmpty() || from.isEmpty()) {
      answer.complete(new SignIn.Unavailable(SignIn.Why.NOT_CONNECTED));
    } else if (!features.contains("sign-in")) {
      answer.complete(new SignIn.Unavailable(SignIn.Why.NOT_OFFERED));
    } else if (signInQuestion >= 0) {
      signingIn.ifPresent(earlier -> earlier.complete(new SignIn.Unavailable(SignIn.Why.FAILED)));
      signingIn = Optional.of(answer);
    } else {
      signingIn = Optional.of(answer);
      signInQuestion = ask(() -> server.signIn(address.get(), key.get(), from.get()));
    }
  }

  private void checked(Outbox outbox, Batch batch, HaveQuestion q, Answer answer)
      throws IOException {
    requests++;
    switch (answer) {
      case Answer.Needed(List<Integer> need) -> {
        Optional<Batch> rest;
        try {
          rest = q.rest(need);
        } catch (IllegalArgumentException e) {
          LOG.warn("The map server's answer about what it has makes no sense, so it isn't asked");
          askFirst = false;
          return;
        }
        skippedLayers += q.size() - need.size();
        failures = 0;
        if (rest.isEmpty()) {
          outbox.done(batch); // it has all of it
          skippedChunks += batch.chunks().size();
          notBefore = now() + timing.between().toMillis();
        } else {
          checked = Optional.of(new Checked(batch, rest.get()));
        }
      }
      case Answer.SlowDown _, Answer.Failed _, Answer.Stop _, Answer.WrongWorld _ ->
          delivered(outbox, batch, 0, answer);
      case Answer.Accepted(),
          Answer.BadBody(),
          Answer.TooBig(),
          Answer.Welcome _,
          Answer.SignInLink _ -> {
        LOG.warn("The map server can't say what it has, so it isn't asked");
        askFirst = false; // until the next hello
      }
    }
  }

  private void greeted(Answer answer) throws IOException {
    switch (answer) {
      case Answer.Welcome(var map, var friend, var worlds, var offered, int chunks, int bytes) -> {
        features = offered;
        askFirst = true;
        var fresh = new KnownMap(settings.address(), worlds);
        if (!fresh.equals(known)) {
          known = fresh;
          fresh.save(knownFile());
        }
        mostChunks = chunks;
        mostBytes = bytes;
        helloDue = false;
        testing = false;
        heardFromServer = true;
        failures = 0;
        link = new Link.Connected(map, friend);
        switch (standing()) {
          case Standing.NotAccepted() -> {
            told.removeIf(n -> n instanceof Notice.Sharing);
            tell(Notice.Trouble.SERVER_NOT_ACCEPTED);
          }
          case Standing.Accepted _ -> {
            told.remove(Notice.Trouble.SERVER_NOT_ACCEPTED);
            tell(new Notice.Sharing(map));
          }
          case Standing.SwitchedOff _, Standing.Nowhere(), Standing.Unknown() -> {}
        }
      }
      case Answer.SlowDown(Duration wait) -> {
        helloDue = true;
        slowDown(wait);
      }
      case Answer.Stop(Link.Reason why) -> stop(why);
      case Answer.Failed(Link.Problem why) -> {
        helloDue = true;
        retry(why);
      }
      case Answer.Accepted(),
          Answer.BadBody(),
          Answer.WrongWorld(),
          Answer.TooBig(),
          Answer.Needed _,
          Answer.SignInLink _ -> {
        helloDue = true;
        retry(Link.Problem.NOT_A_MAP);
      }
    }
  }

  private void delivered(Outbox outbox, Batch batch, int bytes, Answer answer) throws IOException {
    switch (answer) {
      case Answer.Accepted() -> {
        outbox.done(batch);
        sentChunks += batch.chunks().size();
        sentBytes += bytes;
        requests++;
        failures = 0;
        refusals = 0;
        notBefore = now() + pauseAfter(bytes);
      }
      case Answer.BadBody() -> {
        LOG.warn("The map server couldn't read {} chunks. Dropped them.", batch.chunks().size());
        outbox.done(batch);
        notBefore = now() + timing.between().toMillis();
      }
      case Answer.TooBig() -> tooBig(outbox, batch);
      case Answer.WrongWorld() -> {
        // The list may have changed since the last hello. The chunks stay, in case it changes back.
        helloDue = true;
        notBefore = now() + backoff(refusals++);
      }
      case Answer.SlowDown(Duration wait) -> slowDown(wait);
      case Answer.Stop(Link.Reason why) -> stop(why);
      case Answer.Failed(Link.Problem why) -> retry(why);
      case Answer.Welcome _, Answer.Needed _, Answer.SignInLink _ -> retry(Link.Problem.NOT_A_MAP);
    }
  }

  private void tooBig(Outbox outbox, Batch batch) throws IOException {
    if (batch.chunks().size() > 1) {
      mostChunks = batch.chunks().size() / 2;
    } else {
      LOG.warn("One chunk is too big for the map server. Dropped it.");
      outbox.done(batch);
    }
    notBefore = now() + timing.between().toMillis();
  }

  /** Keeps to the server's limit, and to the player's own. */
  private long pauseAfter(int bytes) {
    long perSecond = settings.uploadLimitKb() * 1024L;
    long ours = perSecond == 0 ? 0 : bytes * 1000L / perSecond;
    return Math.max(ours, timing.between().toMillis());
  }

  private void slowDown(Duration wait) {
    waitFor(wait.toMillis(), Link.Problem.BUSY);
  }

  /**
   * Waits twice as long each time, with some chance in it so that friends don't all come at once.
   */
  private void retry(Link.Problem why) {
    waitFor(backoff(failures++), why);
  }

  private long backoff(int earlier) {
    long doubled = timing.firstRetry().toMillis() << Math.min(earlier, 20);
    long wait = Math.min(doubled, timing.longestRetry().toMillis());
    return (long) (wait * ThreadLocalRandom.current().nextDouble(0.5, 1));
  }

  private void waitFor(long millis, Link.Problem why) {
    notBefore = now() + millis;
    link = new Link.Retrying(why, System.currentTimeMillis() + millis);
    helloDue = true;
  }

  private void stop(Link.Reason why) {
    link = new Link.Stopped(why);
    switch (why) {
      case BAD_KEY -> tell(Notice.Trouble.BAD_KEY);
      case OLD_MOD -> tell(Notice.Trouble.OLD_MOD);
      case FULL -> tell(Notice.Trouble.FULL);
      case NOT_OPEN -> {} // nothing the player can do, and it may well be on purpose
    }
  }

  private void tell(Notice n) {
    if (told.add(n)) {
      notices.accept(n);
    }
  }

  /** Chunks go to disk once they have waited a while for a server that isn't there. */
  private void storeIfStuck(Outbox outbox, long now) throws IOException {
    if (!(link instanceof Link.Connected)
        && outbox.anyInMemorySince(now - timing.patience().toMillis())) {
      outbox.store();
    }
  }

  private long nap(long now) {
    long tick = Math.min(timing.between().toMillis(), 1000);
    long untilAllowed = notBefore - now;
    // Not a whole tick when the next upload is allowed sooner: woken by a message shortly before,
    // it would otherwise sleep a second past it, and sending what waited took twice as long.
    return Math.clamp(untilAllowed > 0 ? untilAllowed : tick, 1, LONGEST_NAP.toMillis());
  }

  /** Whether the map takes land from there and the player wants it sent. */
  private boolean isWanted(WorldCode server) {
    return known.worlds().containsKey(server) && settings.isOn(server);
  }

  private boolean isWorldRefused() {
    return world.isPresent() && !known.worlds().containsKey(world.get());
  }

  private Standing standing() {
    if (world.isEmpty()) {
      return new Standing.Nowhere();
    }
    String name = known.worlds().get(world.get());
    if (name != null) {
      return settings.switchedOff().contains(world.get())
          ? new Standing.SwitchedOff(name)
          : new Standing.Accepted(name);
    }
    return heardFromServer ? new Standing.NotAccepted() : new Standing.Unknown();
  }

  private void publish(Outbox outbox) {
    Standing standing = standing();
    boolean collecting =
        settings.parsedKey().isPresent()
            && settings.parsedAddress().isPresent()
            && standing instanceof Standing.Accepted;
    status =
        new Status(
            settings,
            link,
            standing,
            collecting ? world : Optional.empty(),
            known.worlds(),
            features.contains("position"),
            features.contains("sign-in"),
            outbox.chunks(),
            outbox.diskBytes(),
            sentChunks,
            sentBytes,
            requests,
            skippedLayers,
            skippedChunks);
  }
}
