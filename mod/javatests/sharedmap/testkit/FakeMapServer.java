package sharedmap.testkit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.format.WorldCode;

/** A map server on 127.0.0.1 only. It checks every body as strictly as the protocol says. */
public final class FakeMapServer implements AutoCloseable {
  /** Made up, and only ever used here. */
  public static final String KEY = "smg_" + "A".repeat(43);

  /** What to say instead of dealing with a request. */
  public record Refusal(int status, String code) {}

  public record Got(WorldCode world, Dimension dimension, Chunk chunk) {}

  private final List<Got> chunks = new CopyOnWriteArrayList<>();
  private final List<Integer> batches = new CopyOnWriteArrayList<>();
  private final List<String> problems = new CopyOnWriteArrayList<>();
  private final List<String> positions = new CopyOnWriteArrayList<>();
  private final Map<String, String> held = new ConcurrentHashMap<>();
  private final AtomicInteger haveQuestions = new AtomicInteger();
  private final AtomicInteger skipped = new AtomicInteger();
  private volatile String signInPath = "/sign-in#" + "B".repeat(43);
  private final AtomicInteger busyDeletes = new AtomicInteger();
  private final AtomicInteger requests = new AtomicInteger();
  private volatile List<String> features = List.of("position");
  private volatile List<WorldCode> worlds = List.of(Samples.WORLD);
  private volatile Optional<Refusal> refusal = Optional.empty();
  private volatile int most = Body.MOST_CHUNKS;
  private volatile Runnable beforeAnswer = () -> {};
  private volatile HttpServer server;
  private final int port;

  public FakeMapServer() throws IOException {
    port = freePort();
    server = listen(port);
  }

  /**
   * Below the range that outgoing connections use. While the server is away, a client that keeps
   * trying could otherwise be given this very port for its own end and connect to itself.
   */
  private static int freePort() throws IOException {
    while (true) {
      int candidate = ThreadLocalRandom.current().nextInt(20_000, 30_000);
      try (var probe = new ServerSocket(candidate)) {
        return probe.getLocalPort();
      } catch (BindException _) {
        // taken, so try another
      }
    }
  }

  private HttpServer listen(int on) throws IOException {
    var s = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), on), 0);
    s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    s.createContext("/api/contribute/v1/", this::handle);
    s.createContext("/releases", FakeMapServer::releases);
    s.start();
    return s;
  }

  /** GitHub's list of the mod's tags, with a newer version than any real one. */
  private static void releases(HttpExchange x) throws IOException {
    byte[] body = "[{\"ref\":\"refs/tags/mod-v99.0.0\"}]".getBytes(StandardCharsets.UTF_8);
    x.sendResponseHeaders(200, body.length);
    x.getResponseBody().write(body);
    x.close();
  }

  public String address() {
    return "http://127.0.0.1:" + port;
  }

  public void goAway() {
    server.stop(0);
  }

  public void comeBack() throws IOException {
    server = listen(port);
  }

  public void accept(WorldCode... accepted) {
    worlds = List.of(accepted);
  }

  /** What hello says the map can do besides taking land. */
  public void offer(String... offered) {
    features = List.of(offered);
  }

  public void refuse(int status, String code) {
    refusal = Optional.of(new Refusal(status, code));
  }

  public void stopRefusing() {
    refusal = Optional.empty();
  }

  /** Bodies with more chunks than this are too big. */
  public void acceptAtMost(int chunksInOneBody) {
    most = chunksInOneBody;
  }

  /** Run between reading a request and answering it. */
  public void beforeAnswer(Runnable what) {
    beforeAnswer = what;
  }

  public List<Got> chunks() {
    return chunks;
  }

  public List<Integer> batches() {
    return batches;
  }

  /** Anything a real server would have found odd. */
  public List<String> problems() {
    return problems;
  }

  /** Answers the next few DELETEs of a marker with "wait". */
  public void busyDeletes(int count) {
    busyDeletes.set(count);
  }

  /** Each position call, in order: the body of a POST, or DELETE. */
  public List<String> positions() {
    return positions;
  }

  public int requests() {
    return requests.get();
  }

  /** One request: when it came, for what, and how long the answer took, in milliseconds. */
  public record Call(long at, String path, int bytes, long took) {}

  private final List<Call> calls = new CopyOnWriteArrayList<>();

  public List<Call> calls() {
    return calls;
  }

  private void handle(HttpExchange x) throws IOException {
    long start = System.nanoTime();
    try {
      handleTimed(x);
    } finally {
      long end = System.nanoTime();
      calls.add(
          new Call(
              start / 1_000_000,
              x.getRequestURI().getPath().replace("/api/contribute/v1/", ""),
              lastBody,
              (end - start) / 1_000_000));
    }
  }

  private volatile int lastBody;

  private void handleTimed(HttpExchange x) throws IOException {
    try (x) {
      requests.incrementAndGet();
      byte[] body = x.getRequestBody().readAllBytes();
      lastBody = body.length;
      beforeAnswer.run();
      if (x.getRequestURI().getQuery() != null) {
        problems.add("something was put in the address");
      }
      Refusal no = refusal.orElse(null);
      if (no != null) {
        x.getResponseHeaders().add("Retry-After", "1");
        x.getResponseHeaders().add("Location", address() + "/api/contribute/v1/stolen");
        refuse(x, no.status, no.code);
      } else if (playerOf(x).isEmpty()) {
        refuse(x, 401, "bad_key");
      } else {
        route(x, body, playerOf(x).get());
      }
    }
  }

  /** Who is asking: with the code, the player named in X-Player. Empty when not. */
  private static Optional<String> playerOf(HttpExchange x) {
    String auth = x.getRequestHeaders().getFirst("Authorization");
    String named = x.getRequestHeaders().getFirst("X-Player");
    if (("Bearer " + KEY).equals(auth) && named != null && named.matches("[A-Za-z0-9_]{1,16}")) {
      return Optional.of(named);
    }
    return Optional.empty();
  }

  private void route(HttpExchange x, byte[] body, String player) throws IOException {
    switch (x.getRequestURI().getPath()) {
      case "/api/contribute/v1/hello" -> answer(x, 200, hello(player));
      case "/api/contribute/v1/chunks" -> receive(x, body);
      case "/api/contribute/v1/position" -> position(x, body);
      case "/api/contribute/v1/have" -> have(x, body);
      case "/api/contribute/v1/sign-in" ->
          answer(x, 200, "{\"path\":\"" + signInPath + "\",\"seconds\":300}");
      default -> {
        problems.add("unexpected path " + x.getRequestURI().getPath());
        refuse(x, 404, "");
      }
    }
  }

  private String hello(String player) {
    String list =
        worlds.stream()
            .map(w -> "{\"code\":\"" + w.hex() + "\",\"name\":\"Test World\"}")
            .collect(Collectors.joining(","));
    String offered = features.stream().map(f -> "\"" + f + "\"").collect(Collectors.joining(","));
    // "later" stands for anything a later version may add, which the mod has to pass over
    return "{\"protocol\":1,\"later\":{\"x\":[1]},\"features\":["
        + offered
        + "],\"name\":\""
        + player
        + "\","
        + "\"map\":\"Test Map\",\"maxBody\":2097152,\"maxChunks\":64,\"worlds\":["
        + list
        + "]}";
  }

  private void receive(HttpExchange x, byte[] packed) throws IOException {
    Optional<WorldCode> world =
        Optional.ofNullable(x.getRequestHeaders().getFirst("X-World")).flatMap(WorldCode::parse);
    if (world.isEmpty() || !worlds.contains(world.get())) {
      refuse(x, 403, "wrong_world");
      return;
    }
    if (!"gzip".equals(x.getRequestHeaders().getFirst("Content-Encoding"))) {
      problems.add("no Content-Encoding");
    }
    Body body;
    try {
      body = Body.unpack(packed);
    } catch (IOException e) {
      problems.add(e.toString());
      refuse(x, 400, "bad_body");
      return;
    }
    if (regions(body) > 4) {
      problems.add("chunks of more than 4 regions");
    }
    if (body.chunks().size() > most) {
      refuse(x, 413, "too_big");
      return;
    }
    for (Chunk c : body.chunks()) {
      chunks.add(new Got(world.get(), body.dimension(), c));
      for (Layer l : c.layers()) {
        held.put(
            place(body.dimension().id(), c.cx(), c.cz(), l.part()),
            HexFormat.of().toHexDigits(l.fingerprint()));
      }
    }
    batches.add(body.chunks().size());
    answer(x, 200, "{\"accepted\":" + body.chunks().size() + "}");
  }

  private static String place(String dimension, int cx, int cz, Part part) {
    int kind = part instanceof Part.Cave ? 1 : 0;
    int slice = part instanceof Part.Cave(int s) ? s : 0;
    return place(dimension, cx, cz, kind, slice);
  }

  private static String place(String dimension, int cx, int cz, int kind, int slice) {
    return dimension + " " + cx + " " + cz + " " + kind + " " + slice;
  }

  private static final Pattern DIMENSION = Pattern.compile("\"dimension\":\"([a-z0-9_:/.-]+)\"");
  private static final Pattern ASKED =
      Pattern.compile("\\[(-?\\d+),(-?\\d+),([01]),(-?\\d+),\"([0-9a-f]{16})\"\\]");

  /** Says which layers it doesn't have exactly like that, as the real map server does. */
  private void have(HttpExchange x, byte[] body) throws IOException {
    haveQuestions.incrementAndGet();
    var text = new String(body, StandardCharsets.UTF_8);
    Matcher d = DIMENSION.matcher(text);
    if (!d.find()) {
      problems.add("a question without a dimension");
      refuse(x, 400, "bad_body");
      return;
    }
    List<Integer> need = new ArrayList<>();
    Matcher m = ASKED.matcher(text);
    int i = 0;
    for (; m.find(); i++) {
      String at =
          place(
              d.group(1),
              Integer.parseInt(m.group(1)),
              Integer.parseInt(m.group(2)),
              Integer.parseInt(m.group(3)),
              Integer.parseInt(m.group(4)));
      if (m.group(5).equals(held.get(at))) {
        skipped.incrementAndGet();
      } else {
        need.add(i);
      }
    }
    if (i > 1024) {
      problems.add("asked about " + i + " layers");
    }
    answer(
        x,
        200,
        "{\"need\":[" + need.stream().map(String::valueOf).collect(Collectors.joining(",")) + "]}");
  }

  /** What it answers when asked for a sign-in link. */
  public void signInPath(String path) {
    signInPath = path;
  }

  /** How often it was asked what it has, and how many layers it had. */
  public int haveQuestions() {
    return haveQuestions.get();
  }

  public int skipped() {
    return skipped.get();
  }

  private void position(HttpExchange x, byte[] body) throws IOException {
    Optional<WorldCode> world =
        Optional.ofNullable(x.getRequestHeaders().getFirst("X-World")).flatMap(WorldCode::parse);
    if (world.isEmpty() || !worlds.contains(world.get())) {
      refuse(x, 403, "wrong_world");
      return;
    }
    switch (x.getRequestMethod()) {
      case "POST" -> {
        if (body.length > 512) {
          problems.add("a position of " + body.length + " bytes");
        }
        positions.add(new String(body, StandardCharsets.UTF_8));
      }
      case "DELETE" -> {
        if (busyDeletes.getAndDecrement() > 0) {
          x.getResponseHeaders().add("Retry-After", "1");
          refuse(x, 429, "slow_down");
          return;
        }
        positions.add("DELETE");
      }
      default -> problems.add("position with " + x.getRequestMethod());
    }
    x.sendResponseHeaders(204, -1);
  }

  private static long regions(Body b) {
    return b.chunks().stream().map(c -> (c.cx() >> 5) + " " + (c.cz() >> 5)).distinct().count();
  }

  private static void refuse(HttpExchange x, int status, String code) throws IOException {
    answer(x, status, "{\"error\":\"" + code + "\",\"message\":\"test\"}");
  }

  private static void answer(HttpExchange x, int status, String json) throws IOException {
    byte[] b = json.getBytes(StandardCharsets.UTF_8);
    x.getResponseHeaders().add("Content-Type", "application/json");
    x.sendResponseHeaders(status, b.length);
    x.getResponseBody().write(b);
  }

  @Override
  public void close() {
    server.stop(0);
  }
}
