package sharedmap.upload;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.Body;
import sharedmap.format.WorldCode;
import sharedmap.threads.OffGameThread;

/**
 * The map's gRPC service, {@code sharedmap.v1.Contribute} in shared-map.proto, over the JDK's own
 * HTTP/2 client. That client can't read trailers, which is where a call's status goes after a
 * reply. The map puts a refusal in the headers instead whenever it comes before any reply, which is
 * all of them that matter: the key, the server, the protocol, too many asks. A stream that ends
 * after replies, for whatever reason, is a stream that broke, and the courier tries again.
 *
 * <p>That client also reads a reply only once it has sent all of its request. So the marker's
 * positions, which get no Ack, go up one stream that lasts as long as the player is on the server:
 * client streaming. Land and questions each go up a Share call of their own, which ends after the
 * one message so that its Ack can be read. All of them share one HTTP/2 connection.
 */
final class GrpcMapServer implements MapServer {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");
  private static final String SERVICE = "/sharedmap.v1.Contribute/";
  static final int PROTOCOL = 2;
  private static final Duration CONNECT = Duration.ofSeconds(10);
  private static final Duration ONE_OFF = Duration.ofSeconds(10);
  private static final Duration ACK = Duration.ofSeconds(60);
  private static final long PING_AFTER = 30_000;
  private static final long QUIET_END = 10 * 60_000;
  private static final long LOOK_EVERY = 5_000;
  private static final int LONGEST_ANSWER = 64 * 1024;
  private static final int LONGEST_ACK = 64 * 1024;
  private static final long LONGEST_SLOW_DOWN = 3600_000;
  private static final long USUAL_SLOW_DOWN = 30_000;

  private final HttpClient http;
  private final Object lock = new Object();
  private Optional<Share> share = Optional.empty();

  GrpcMapServer(SSLContext tls) {
    http =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_2)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT)
            .sslContext(tls)
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .build();
  }

  static GrpcMapServer usual() {
    try {
      return new GrpcMapServer(SSLContext.getDefault());
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("no TLS", e);
    }
  }

  @Override
  public Answer hello(ServerAddress server, Key key) throws InterruptedException {
    byte[] ask = new Proto.Writer().number(1, PROTOCOL).done();
    return oneOff(server, key, "Hello", Optional.empty(), ask, GrpcMapServer::welcome);
  }

  @Override
  public Answer signIn(ServerAddress server, Key key, WorldCode world) throws InterruptedException {
    return oneOff(
        server, key, "SignIn", Optional.of(world), new byte[0], r -> signInLink(server, r));
  }

  @Override
  public Answer send(ServerAddress server, Key key, WorldCode world, byte[] body)
      throws InterruptedException {
    var chunks = new Proto.Writer().bytes(1, body);
    return once(server, key, world).ask(seq -> upload(seq).message(2, chunks));
  }

  @Override
  public Answer have(ServerAddress server, Key key, WorldCode world, HaveQuestion question)
      throws InterruptedException {
    var have = new Proto.Writer().text(1, question.dimension().id());
    for (HaveQuestion.Ref r : question.refs()) {
      have.message(
          2,
          new Proto.Writer()
              .signed(1, r.cx())
              .signed(2, r.cz())
              .number(3, r.kind())
              .signed(4, r.slice())
              .fixed(5, r.hash()));
    }
    return once(server, key, world).ask(seq -> upload(seq).message(5, have));
  }

  @Override
  public Answer position(ServerAddress server, Key key, WorldCode world, Spot spot)
      throws InterruptedException {
    var position =
        new Proto.Writer()
            .text(1, spot.dimension().id())
            .signed(2, spot.x())
            .signed(3, spot.y())
            .signed(4, spot.z())
            .number(5, spot.yaw());
    if (spot.died()) {
      position.number(6, 1); // bool died
    }
    return share(server, key, world).tell(upload(0).message(3, position), true);
  }

  /** Takes the marker away, and ends the stream: the player is leaving, or keeps it to themself. */
  @Override
  public Answer dropPosition(ServerAddress server, Key key, WorldCode world, Duration patience)
      throws InterruptedException {
    Share s = share(server, key, world);
    Answer told = s.tell(upload(0).message(4, new Proto.Writer()), true);
    if (!(told instanceof Answer.Accepted)) {
      return told;
    }
    return s.end(patience);
  }

  private static Proto.Writer upload(long seq) {
    return new Proto.Writer().number(1, seq);
  }

  // One-off calls.

  private interface Reading {
    Answer read(Proto.Reader message);
  }

  private Answer oneOff(
      ServerAddress server,
      Key key,
      String method,
      Optional<WorldCode> world,
      byte[] message,
      Reading whenOk)
      throws InterruptedException {
    OffGameThread.check();
    HttpRequest request =
        request(server, key, method, world)
            .timeout(ONE_OFF)
            .POST(HttpRequest.BodyPublishers.ofByteArray(Proto.framed(message)))
            .build();
    HttpResponse<byte[]> response;
    try {
      response =
          http.send(
              request,
              HttpResponse.BodyHandlers.limiting(
                  HttpResponse.BodyHandlers.ofByteArray(), LONGEST_ANSWER));
    } catch (IOException e) {
      LOG.debug("No gRPC answer from the map server: {}", e.getClass().getSimpleName());
      return new Answer.Failed(Link.Problem.NO_ANSWER);
    }
    if (response.statusCode() != 200) {
      return new Answer.Failed(Link.Problem.BROKEN);
    }
    Optional<Answer> refused = refusal(response.headers());
    if (refused.isPresent()) {
      return refused.get();
    }
    Optional<byte[]> reply = Proto.only(response.body());
    if (reply.isEmpty()) {
      return new Answer.Failed(Link.Problem.NOT_A_MAP);
    }
    try {
      return whenOk.read(new Proto.Reader(reply.get()));
    } catch (IllegalArgumentException _) {
      return new Answer.Failed(Link.Problem.NOT_A_MAP);
    }
  }

  private static HttpRequest.Builder request(
      ServerAddress server, Key key, String method, Optional<WorldCode> world) {
    var b =
        HttpRequest.newBuilder(URI.create(server.uri() + SERVICE + method))
            .header("content-type", "application/grpc")
            .header("te", "trailers")
            .header("authorization", "Bearer " + key.secret())
            .header("user-agent", "sharedmap");
    world.ifPresent(w -> b.header("x-world", w.hex()));
    JsonMapServer.playerOf(key).ifPresent(name -> b.header("x-player", name));
    return b;
  }

  /**
   * A status the map put in the headers, which it does whenever it refuses before any reply. As
   * with the JSON API, a refusal counts only in the map's own words: {@code sharedmap-error}.
   */
  static Optional<Answer> refusal(HttpHeaders h) {
    Optional<String> status = h.firstValue("grpc-status");
    if (status.isEmpty() || status.get().equals("0")) {
      return Optional.empty();
    }
    String error = h.firstValue("sharedmap-error").orElse("");
    return Optional.of(
        switch (status.get() + " " + error) {
          case "16 bad_key" -> new Answer.Stop(Link.Reason.BAD_KEY);
          case "7 wrong_world" -> new Answer.WrongWorld();
          case "9 not_open" -> new Answer.Stop(Link.Reason.NOT_OPEN);
          case "9 old_protocol" -> new Answer.Stop(Link.Reason.OLD_MOD);
          default ->
              status.get().equals("8") && !error.isEmpty()
                  ? new Answer.SlowDown(slowDown(h.firstValue("retry-after-ms")))
                  : new Answer.Failed(Link.Problem.NO_ANSWER);
        });
  }

  private static Duration slowDown(Optional<String> millis) {
    long ms;
    try {
      ms = Long.parseLong(millis.orElse("").strip());
    } catch (NumberFormatException _) {
      ms = USUAL_SLOW_DOWN;
    }
    return Duration.ofMillis(Math.clamp(ms, 1000, LONGEST_SLOW_DOWN));
  }

  private static Answer welcome(Proto.Reader r) {
    long protocol = 0;
    String map = "";
    String friend = "";
    Map<WorldCode, String> worlds = new HashMap<>();
    Set<String> features = new HashSet<>();
    Optional<Integer> mostChunks = Optional.empty();
    Optional<Integer> mostBytes = Optional.empty();
    while (r.next()) {
      switch (r.field()) {
        case 1 -> protocol = r.number();
        case 2 -> map = r.text();
        case 3 -> friend = r.text();
        case 4 -> server(r.message(), worlds);
        case 5 -> features.add(r.text());
        case 6 -> mostChunks = Optional.of((int) Math.min(r.number(), Integer.MAX_VALUE));
        case 7 -> mostBytes = Optional.of((int) Math.min(r.number(), Integer.MAX_VALUE));
        default -> r.skip();
      }
    }
    if (protocol == 0) {
      return new Answer.Failed(Link.Problem.NOT_A_MAP);
    }
    if (protocol != PROTOCOL) {
      return new Answer.Stop(Link.Reason.OLD_MOD);
    }
    return new Answer.Welcome(
        JsonMapServer.clean(map),
        JsonMapServer.clean(friend),
        worlds,
        features,
        JsonMapServer.limit(mostChunks, Body.MOST_CHUNKS),
        JsonMapServer.limit(mostBytes, Body.MOST_PACKED));
  }

  private static void server(Proto.Reader r, Map<WorldCode, String> into) {
    String code = "";
    String name = "";
    while (r.next()) {
      switch (r.field()) {
        case 1 -> code = r.text();
        case 2 -> name = r.text();
        default -> r.skip();
      }
    }
    String shown = JsonMapServer.clean(name);
    WorldCode.parse(code).ifPresent(w -> into.put(w, shown));
  }

  private static Answer signInLink(ServerAddress server, Proto.Reader r) {
    String path = "";
    while (r.next()) {
      if (r.field() == 1) {
        path = r.text();
      } else {
        r.skip();
      }
    }
    return JsonMapServer.signInLink(server, path);
  }

  /** What an Ack says about the Chunks or Have it answers. */
  static Answer ack(Proto.Reader r) {
    Answer out = new Answer.Failed(Link.Problem.NOT_A_MAP);
    while (r.next()) {
      switch (r.field()) {
        case 2 -> {
          r.skip();
          out = new Answer.Accepted();
        }
        case 3 -> out = needed(r.message());
        case 4 -> out = refused(r.message());
        default -> r.skip();
      }
    }
    return out;
  }

  private static Answer needed(Proto.Reader r) {
    List<Integer> out = new ArrayList<>();
    while (r.next()) {
      if (r.field() == 1) {
        for (long n : r.numbers()) {
          out.add((int) Math.min(n, Integer.MAX_VALUE));
        }
      } else {
        r.skip();
      }
    }
    return new Answer.Needed(out);
  }

  private static Answer refused(Proto.Reader r) {
    long why = 0;
    long retryAfter = 0;
    while (r.next()) {
      switch (r.field()) {
        case 1 -> why = r.number();
        case 3 -> retryAfter = r.number();
        default -> r.skip();
      }
    }
    return switch ((int) why) {
      case 1 -> new Answer.BadBody();
      case 2 -> new Answer.TooBig();
      case 3 ->
          new Answer.SlowDown(
              slowDown(retryAfter > 0 ? Optional.of(Long.toString(retryAfter)) : Optional.empty()));
      case 4 -> new Answer.Stop(Link.Reason.FULL);
      default -> new Answer.Failed(Link.Problem.BROKEN);
    };
  }

  static long seqOf(Proto.Reader r) {
    long seq = 0;
    while (r.next()) {
      if (r.field() == 1) {
        seq = r.number();
      } else {
        r.skip();
      }
    }
    return seq;
  }

  // The stream.

  /** The lasting stream for this server, key and world: the one open, or a new one. */
  private Share share(ServerAddress server, Key key, WorldCode world) {
    OffGameThread.check();
    synchronized (lock) {
      if (share.isPresent() && share.get().isFor(server, key, world) && share.get().isOpen()) {
        return share.get();
      }
      share.ifPresent(Share::close);
      var s = new Share(server, key, world, true);
      share = Optional.of(s);
      s.start();
      return s;
    }
  }

  /** A Share call for one message and its Ack. */
  private Share once(ServerAddress server, Key key, WorldCode world) {
    OffGameThread.check();
    var s = new Share(server, key, world, false);
    s.start();
    return s;
  }

  private interface Numbered {
    Proto.Writer with(long seq);
  }

  /** One Share call: a lasting one for the marker, or one for a single message and its Ack. */
  private final class Share {
    private final ServerAddress server;
    private final Key key;
    private final WorldCode world;
    private final boolean lasting;
    private final Pipe up = new Pipe();
    private final Map<Long, CompletableFuture<Answer>> waiting = new ConcurrentHashMap<>();
    private final AtomicLong seq = new AtomicLong();
    private final CompletableFuture<Answer> over = new CompletableFuture<>();
    private volatile long lastSent = now();
    private volatile long lastSaid = now();

    Share(ServerAddress server, Key key, WorldCode world, boolean lasting) {
      this.server = server;
      this.key = key;
      this.world = world;
      this.lasting = lasting;
    }

    boolean isFor(ServerAddress s, Key k, WorldCode w) {
      return server.equals(s) && key.equals(k) && world.equals(w);
    }

    boolean isOpen() {
      return !over.isDone() && !up.isClosed();
    }

    void start() {
      HttpRequest request =
          request(server, key, "Share", Optional.of(world))
              .POST(HttpRequest.BodyPublishers.fromPublisher(up))
              .build();
      var _ =
          http.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
              .whenComplete((response, e) -> {
                if (response == null) {
                  LOG.debug("No gRPC stream: {}", e == null ? "" : e.getClass().getSimpleName());
                  finish(new Answer.Failed(Link.Problem.NO_ANSWER));
                } else {
                  Thread.ofVirtual().name("Shared Map stream").start(() -> read(response));
                }
              });
      if (lasting) {
        Thread.ofVirtual().name("Shared Map ping").start(this::keepUp);
      }
    }

    /** Sends a Chunks or a Have, ends the call's sending half, and waits for the Ack. */
    Answer ask(Numbered message) throws InterruptedException {
      long n = seq.incrementAndGet();
      var answer = new CompletableFuture<Answer>();
      waiting.put(n, answer);
      var _ = over.thenAccept(answer::complete);
      Answer told = tell(message.with(n), true);
      if (!(told instanceof Answer.Accepted)) {
        waiting.remove(n);
        return told;
      }
      up.close();
      try {
        return answer.get(ACK.toMillis(), TimeUnit.MILLISECONDS);
      } catch (TimeoutException _) {
        LOG.debug("No Ack in time");
        close();
        return new Answer.Failed(Link.Problem.NO_ANSWER);
      } catch (ExecutionException _) {
        return new Answer.Failed(Link.Problem.BROKEN);
      } finally {
        waiting.remove(n);
      }
    }

    /** Sends one message that gets no Ack. Accepted means only that it went into the stream. */
    Answer tell(Proto.Writer message, boolean said) throws InterruptedException {
      if (!up.put(Proto.frame(message.done()))) {
        return over.getNow(new Answer.Failed(Link.Problem.NO_ANSWER));
      }
      lastSent = now();
      if (said) {
        lastSaid = lastSent;
      }
      return new Answer.Accepted();
    }

    /** Ends the sending half, and waits a while for the map to end the call. */
    Answer end(Duration patience) throws InterruptedException {
      up.close();
      try {
        over.get(patience.toMillis(), TimeUnit.MILLISECONDS);
        return new Answer.Accepted();
      } catch (TimeoutException | ExecutionException _) {
        return new Answer.Failed(Link.Problem.NO_ANSWER);
      }
    }

    /** Ends the sending half, and with it the call. Whatever waits gets "no answer". */
    void close() {
      up.close();
    }

    private void read(HttpResponse<InputStream> response) {
      try (InputStream in = response.body()) {
        if (response.statusCode() != 200) {
          finish(new Answer.Failed(Link.Problem.BROKEN));
          return;
        }
        Optional<Answer> refused = refusal(response.headers());
        if (refused.isPresent()) {
          finish(refused.get());
          return;
        }
        while (true) {
          byte[] head = in.readNBytes(5);
          if (head.length < 5) {
            break;
          }
          int length = ByteBuffer.wrap(head, 1, 4).getInt();
          if (head[0] != 0 || length < 0 || length > LONGEST_ACK) {
            finish(new Answer.Failed(Link.Problem.NOT_A_MAP));
            return;
          }
          byte[] message = in.readNBytes(length);
          if (message.length < length) {
            break;
          }
          long n = seqOf(new Proto.Reader(message));
          CompletableFuture<Answer> answer = waiting.get(n);
          if (answer != null) {
            answer.complete(ack(new Proto.Reader(message)));
          }
        }
        finish(new Answer.Failed(Link.Problem.NO_ANSWER));
      } catch (IOException | IllegalArgumentException e) {
        LOG.debug("The gRPC stream broke: {}", e.getClass().getSimpleName());
        finish(new Answer.Failed(Link.Problem.NO_ANSWER));
      }
    }

    private void finish(Answer why) {
      up.close();
      over.complete(why);
    }

    /** Pings when quiet, so that the stream stays, and ends it when nothing else was said. */
    private void keepUp() {
      try {
        while (isOpen()) {
          Thread.sleep(LOOK_EVERY);
          long now = now();
          if (now - lastSaid >= QUIET_END) {
            close();
          } else if (now - lastSent >= PING_AFTER) {
            var _ = tell(upload(0).message(6, new Proto.Writer()), false);
          }
        }
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }

  private static long now() {
    return System.nanoTime() / 1_000_000;
  }
}
