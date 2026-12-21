package sharedmap.testkit;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;

/** A map server on 127.0.0.1 only. It checks every body as strictly as the protocol says. */
public final class FakeMapServer implements AutoCloseable {
  /** Made up, and only ever used here. */
  public static final String KEY = "smk_testtest_" + "A".repeat(43);

  /** What to say instead of dealing with a request. */
  public record Refusal(int status, String code) {}

  public record Got(WorldCode world, Dimension dimension, Chunk chunk) {}

  private final List<Got> chunks = new CopyOnWriteArrayList<>();
  private final List<Integer> batches = new CopyOnWriteArrayList<>();
  private final List<String> problems = new CopyOnWriteArrayList<>();
  private final List<String> positions = new CopyOnWriteArrayList<>();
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
    s.start();
    return s;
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

  private void handle(HttpExchange x) throws IOException {
    try (x) {
      requests.incrementAndGet();
      byte[] body = x.getRequestBody().readAllBytes();
      beforeAnswer.run();
      if (x.getRequestURI().getQuery() != null) {
        problems.add("something was put in the address");
      }
      Refusal no = refusal.orElse(null);
      if (no != null) {
        x.getResponseHeaders().add("Retry-After", "1");
        x.getResponseHeaders().add("Location", address() + "/api/contribute/v1/stolen");
        refuse(x, no.status, no.code);
      } else if (!("Bearer " + KEY).equals(x.getRequestHeaders().getFirst("Authorization"))) {
        refuse(x, 401, "bad_key");
      } else {
        route(x, body);
      }
    }
  }

  private void route(HttpExchange x, byte[] body) throws IOException {
    switch (x.getRequestURI().getPath()) {
      case "/api/contribute/v1/hello" -> answer(x, 200, hello());
      case "/api/contribute/v1/chunks" -> receive(x, body);
      case "/api/contribute/v1/position" -> position(x, body);
      default -> {
        problems.add("unexpected path " + x.getRequestURI().getPath());
        refuse(x, 404, "");
      }
    }
  }

  private String hello() {
    String list =
        worlds.stream()
            .map(w -> "{\"code\":\"" + w.hex() + "\",\"name\":\"Test World\"}")
            .collect(Collectors.joining(","));
    String offered = features.stream().map(f -> "\"" + f + "\"").collect(Collectors.joining(","));
    // "later" stands for anything a later version may add, which the mod has to pass over
    return "{\"protocol\":1,\"later\":{\"x\":[1]},\"features\":["
        + offered
        + "],\"name\":\"Tester\","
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
    }
    batches.add(body.chunks().size());
    answer(x, 200, "{\"accepted\":" + body.chunks().size() + "}");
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
