package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Fluid;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.format.WorldCode;
import sharedmap.testkit.Samples;

/**
 * The gRPC client against the map server itself and its TLS front end, both from this repository,
 * with a certificate made for the test and trusted only by it. Needs openssl, and Linux for the map
 * server; so it is run by hand: {@code bazel test //mod:grpc_real_test}.
 */
class GrpcRealTest {
  private static final WorldCode WORLD = Samples.WORLD;
  private static final Duration GOODBYE = Duration.ofSeconds(5);

  private final Path folder = Path.of(System.getenv("TEST_TMPDIR"), "grpc");
  private final List<Process> running = new ArrayList<>();
  private final int plain = freePort();
  private final int inner = freePort();
  private final int tlsPort = freePort();

  @Test
  void theWholeWay() throws Exception {
    Files.createDirectories(folder.resolve("data"));
    certificates();
    var tls = trusting(folder.resolve("ca.pem"));
    var grpc = new GrpcMapServer(tls);
    var address = ServerAddress.parse("https://localhost:" + tlsPort).orElseThrow();
    try {
      command("group-code", "new");
      var code =
          new Key(Files.readString(folder.resolve("own/uploads/keys/group-code.txt")).strip());
      var key = code.forPlayer("Tester");
      start();

      // Hello, before and after the map takes uploads
      assertEquals(new Answer.Stop(Link.Reason.NOT_OPEN), grpc.hello(address, key));
      command("uploads", "on");
      String secret = key.secret();
      var wrong =
          new Key(secret.substring(0, secret.length() - 1) + (secret.endsWith("A") ? "B" : "A"))
              .forPlayer("Tester");
      assertEquals(new Answer.Stop(Link.Reason.BAD_KEY), grpc.hello(address, wrong));
      var welcome = assertInstanceOf(Answer.Welcome.class, grpc.hello(address, key));
      assertEquals("Tester", welcome.friend());
      assertTrue(welcome.features().contains("grpc"), welcome.features().toString());

      // The JSON hello lists gRPC, so the mod picks it
      var first = new GrpcFirst(new JsonMapServer(Optional.of(tls)), grpc);
      assertInstanceOf(Answer.Welcome.class, first.hello(address, key));
      assertTrue(first.usingGrpc());

      // Land for a server the map doesn't take, then for one it does
      byte[] land = new Body(Dimension.OVERWORLD, List.of(plain(3, -4, 64))).packed();
      assertEquals(new Answer.WrongWorld(), grpc.send(address, key, WORLD, land));
      command("servers", "add", WORLD.hex(), "Test World");
      long before = kept();
      assertEquals(new Answer.Accepted(), grpc.send(address, key, WORLD, land));
      assertTrue(kept() > before, "the map keeps it");
      assertEquals(new Answer.BadBody(), grpc.send(address, key, WORLD, new byte[] {1, 2, 3}));
      assertEquals(
          new Answer.Accepted(), grpc.send(address, key, WORLD, land), "the stream goes on");

      // What the map has
      var batch = new Batch(WORLD, Dimension.OVERWORLD, List.of(plain(3, -4, 64), plain(9, 9, 70)));
      var question = HaveQuestion.of(batch);
      var needed = assertInstanceOf(Answer.Needed.class, grpc.have(address, key, WORLD, question));
      assertEquals(
          question.size() - 1, needed.indexes().size(), "all but the layer sent: " + needed);

      // A chunk sent dark, as 1.4.4 could, and seen again with its light: the map wants it
      byte[] dark = new Body(Dimension.OVERWORLD, List.of(plain(5, 5, 64, 0, 1_000L))).packed();
      assertEquals(new Answer.Accepted(), grpc.send(address, key, WORLD, dark));
      Chunk lit = plain(5, 5, 64, 12, 2_000L);
      var relit = HaveQuestion.of(new Batch(WORLD, Dimension.OVERWORLD, List.of(lit)));
      var wanted = assertInstanceOf(Answer.Needed.class, grpc.have(address, key, WORLD, relit));
      assertEquals(1, wanted.indexes().size(), "only the light is new: " + wanted);
      byte[] litBody = new Body(Dimension.OVERWORLD, List.of(lit)).packed();
      assertEquals(new Answer.Accepted(), grpc.send(address, key, WORLD, litBody));
      until(
          "the map has it lit",
          () -> {
            try {
              return grpc.have(address, key, WORLD, relit) instanceof Answer.Needed n
                  && n.indexes().isEmpty();
            } catch (InterruptedException e) {
              throw new IllegalStateException(e);
            }
          });

      // The marker
      var spot = new Spot(Dimension.OVERWORLD, 40, 70, -12, 90);
      assertEquals(new Answer.Accepted(), grpc.position(address, key, WORLD, spot));
      until("the marker is on the map", () -> players().contains("\"Tester\""));
      assertTrue(players().contains("\"x\":40"), players());
      var back = new Spot(Dimension.OVERWORLD, 41, 70, -12, 90, true);
      assertEquals(new Answer.Accepted(), grpc.position(address, key, WORLD, back), "after dying");
      until("it moves", () -> players().contains("\"x\":41"));
      assertEquals(new Answer.Accepted(), grpc.dropPosition(address, key, WORLD, GOODBYE));
      until("and it goes", () -> players().equals("[]"));

      // Signing in
      if (welcome.features().contains("sign-in")) {
        var link = assertInstanceOf(Answer.SignInLink.class, grpc.signIn(address, key, WORLD));
        assertTrue(link.link().toString().startsWith(address.uri() + "/sign-in#"));
      }

      // Another player with the same code, under their own name
      var alex = code.forPlayer("Alex");
      var greeted = assertInstanceOf(Answer.Welcome.class, grpc.hello(address, alex));
      assertEquals("Alex", greeted.friend());
      var json = new JsonMapServer(Optional.of(tls));
      assertEquals(
          "Alex", assertInstanceOf(Answer.Welcome.class, json.hello(address, alex)).friend());
      assertEquals(new Answer.Accepted(), grpc.send(address, alex, WORLD, land));
      assertEquals(new Answer.Accepted(), json.send(address, alex, WORLD, land));
      assertEquals(
          new Answer.Accepted(),
          json.position(address, alex, WORLD, new Spot(Dimension.OVERWORLD, 0, 64, 0, 0, true)),
          "after dying, as JSON");
      assertEquals(new Answer.Accepted(), grpc.position(address, alex, WORLD, spot));
      until("Alex is on the map", () -> players().contains("\"Alex\""));
      assertEquals(new Answer.Accepted(), grpc.dropPosition(address, alex, WORLD, GOODBYE));
      assertEquals(
          new Answer.Stop(Link.Reason.BAD_KEY), json.hello(address, code), "not without a name");

      // Taking a name off, in any case, and keeping one out before it comes
      command("friends", "remove", "alex");
      assertEquals(new Answer.Stop(Link.Reason.BAD_KEY), grpc.hello(address, alex));
      assertEquals(new Answer.Stop(Link.Reason.BAD_KEY), json.hello(address, alex));
      command("friends", "remove", "Blocked");
      assertEquals(
          new Answer.Stop(Link.Reason.BAD_KEY), json.hello(address, code.forPlayer("blocked")));

      // The map restarts: what is under way fails, and the next stream works
      assertEquals(new Answer.Accepted(), grpc.send(address, key, WORLD, land));
      stop();
      Answer meanwhile = grpc.send(address, key, WORLD, land);
      assertEquals(new Answer.Failed(Link.Problem.NO_ANSWER), meanwhile);
      start();
      assertEquals(new Answer.Accepted(), grpc.send(address, key, WORLD, land), "after a restart");
    } finally {
      stop();
      keepLogs();
    }
  }

  /** The server logs, where Bazel keeps them: bazel-testlogs/mod/grpc_real_test/test.outputs */
  private void keepLogs() throws IOException {
    String outputs = System.getenv("TEST_UNDECLARED_OUTPUTS_DIR");
    for (String name : List.of("server.log", "front.log")) {
      if (outputs != null && Files.exists(folder.resolve(name))) {
        Files.copy(folder.resolve(name), Path.of(outputs, name));
      }
    }
  }

  /** Stone at one height, in daylight: land the map takes as it is. */
  private static Chunk plain(int cx, int cz, int height) {
    return plain(cx, cz, height, 15, 1_000L);
  }

  private static Chunk plain(int cx, int cz, int height, int light, long seenAt) {
    var out = new Columns.Builder();
    for (int i = 0; i < Columns.COUNT; i++) {
      out.set(i, "minecraft:stone", height, height, "minecraft:plains", light, Fluid.NONE, 0);
    }
    return new Chunk(cx, cz, seenAt, List.of(new Layer(new Part.Surface(), out.build())));
  }

  // The map server and its front end.

  private void start() throws IOException, InterruptedException {
    var server = process(List.of());
    server
        .environment()
        .putAll(Map.of("PORT", Integer.toString(plain), "FRONT_PORT", Integer.toString(inner)));
    running.add(logged(server, "server.log").start());
    var front =
        new ProcessBuilder(program("sharedmap.front").toString()).directory(folder.toFile());
    front
        .environment()
        .putAll(
            Map.of(
                "FRONT_LISTEN",
                "127.0.0.1:" + tlsPort,
                "FRONT_CERT",
                folder.resolve("cert.pem").toString(),
                "FRONT_KEY",
                folder.resolve("cert.key").toString(),
                "FRONT_BACKEND",
                "127.0.0.1:" + inner));
    running.add(logged(front, "front.log").start());
    for (int port : new int[] {inner, tlsPort}) {
      until("listening on " + port, () -> listening(port));
    }
  }

  private void stop() {
    for (Process p : running) {
      p.destroyForcibly().onExit().join();
    }
    running.clear();
  }

  private ProcessBuilder logged(ProcessBuilder p, String name) {
    var log = folder.resolve(name).toFile();
    return p.redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log));
  }

  private String command(String... words) throws IOException {
    Process p = process(List.of(words)).redirectErrorStream(true).start();
    try (InputStream out = p.getInputStream()) {
      var said = new String(out.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      assertEquals(0, p.onExit().join().exitValue(), String.join(" ", words) + ": " + said);
      return said;
    }
  }

  private ProcessBuilder process(List<String> words) {
    List<String> command = new ArrayList<>();
    command.add(program("sharedmap.map_server").toString());
    command.addAll(words);
    var p = new ProcessBuilder(command).directory(folder.toFile());
    // Never where a map server of this computer's owner keeps its data.
    p.environment().put("HOME", folder.toString());
    p.environment().put("PORT", Integer.toString(plain));
    p.environment().put("JM_DATA", folder.resolve("data").toString());
    p.environment().put("DATA_DIR", folder.resolve("own").toString());
    return p;
  }

  private static Path program(String property) {
    return Path.of(System.getenv("TEST_SRCDIR"), System.getenv("TEST_WORKSPACE"))
        .resolve(System.getProperty(property, ""));
  }

  private long kept() throws IOException {
    try (var files = Files.walk(folder.resolve("own/uploads"))) {
      return files.filter(Files::isRegularFile).mapToLong(f -> f.toFile().length()).sum();
    }
  }

  private String players() {
    try {
      return command("players", "list").replaceAll("\\s+", "");
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  private static void until(String what, BooleanSupplier done) throws InterruptedException {
    for (int i = 0; i < 100; i++) {
      if (done.getAsBoolean()) {
        return;
      }
      Thread.sleep(100);
    }
    throw new AssertionError("not in time: " + what);
  }

  private static boolean listening(int port) {
    try (var _ = new Socket("127.0.0.1", port)) {
      return true;
    } catch (IOException _) {
      return false;
    }
  }

  private static int freePort() {
    try (var s = new ServerSocket(0)) {
      return s.getLocalPort();
    } catch (IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
  }

  // A test authority, and a certificate for localhost that it signed, as dev/tls_test.py makes
  // them.

  private void certificates() throws IOException, InterruptedException {
    Files.writeString(
        folder.resolve("ext.cnf"),
        """
        subjectAltName=DNS:localhost,IP:127.0.0.1
        extendedKeyUsage=serverAuth
        keyUsage=critical,digitalSignature
        basicConstraints=CA:FALSE
        """);
    openssl(
        "req",
        "-x509",
        "-newkey",
        "ec",
        "-pkeyopt",
        "ec_paramgen_curve:P-256",
        "-nodes",
        "-keyout",
        "ca.key",
        "-out",
        "ca.pem",
        "-days",
        "2",
        "-subj",
        "/CN=sharedmap test authority",
        "-addext",
        "basicConstraints=critical,CA:TRUE",
        "-addext",
        "keyUsage=critical,keyCertSign,cRLSign");
    openssl(
        "req",
        "-newkey",
        "ec",
        "-pkeyopt",
        "ec_paramgen_curve:P-256",
        "-nodes",
        "-keyout",
        "cert.key",
        "-out",
        "cert.csr",
        "-subj",
        "/CN=localhost");
    openssl(
        "x509",
        "-req",
        "-in",
        "cert.csr",
        "-CA",
        "ca.pem",
        "-CAkey",
        "ca.key",
        "-CAcreateserial",
        "-out",
        "cert.pem",
        "-days",
        "1",
        "-extfile",
        "ext.cnf");
  }

  private void openssl(String... words) throws IOException, InterruptedException {
    List<String> command = new ArrayList<>(List.of("openssl"));
    command.addAll(List.of(words));
    Process p =
        logged(new ProcessBuilder(command).directory(folder.toFile()), "openssl.log").start();
    assertEquals(0, p.waitFor(), "openssl " + words[0]);
  }

  private static SSLContext trusting(Path ca) throws Exception {
    var store = KeyStore.getInstance(KeyStore.getDefaultType());
    store.load(null, null);
    try (InputStream in = Files.newInputStream(ca)) {
      store.setCertificateEntry(
          "test", CertificateFactory.getInstance("X.509").generateCertificate(in));
    }
    var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
    trust.init(store);
    var tls = SSLContext.getInstance("TLS");
    tls.init(null, trust.getTrustManagers(), null);
    return tls;
  }
}
