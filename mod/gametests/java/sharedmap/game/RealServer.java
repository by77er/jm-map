package sharedmap.game;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** The map server itself, as a program of its own with empty data, and its command line. */
final class RealServer implements AutoCloseable {
  private static final int PORT = Player.PORT + 1000;

  private final Path program;
  private final Path folder;
  private Optional<Process> running = Optional.empty();

  RealServer() throws IOException {
    program =
        Path.of(System.getenv("TEST_SRCDIR"), System.getenv("TEST_WORKSPACE"))
            .resolve(System.getProperty("sharedmap.map_server", ""));
    folder = Files.createDirectories(Path.of(System.getenv("TEST_TMPDIR"), "map"));
    Files.createDirectories(folder.resolve("data"));
  }

  String address() {
    return "http://localhost:" + PORT;
  }

  void start() throws IOException {
    running = Optional.of(process(List.of()).start());
    try (var http = HttpClient.newHttpClient()) {
      var hello = HttpRequest.newBuilder(URI.create(address())).build();
      for (int i = 0; i < 100; i++) {
        try {
          http.send(hello, HttpResponse.BodyHandlers.discarding());
          return;
        } catch (IOException e) {
          Thread.sleep(100); // not listening yet
        }
      }
      throw new AssertionError("the map server doesn't start");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  void stop() {
    running.ifPresent(p -> p.destroyForcibly().onExit().join());
    running = Optional.empty();
  }

  /** Uses its command line, and returns what it says. */
  String run(String... words) throws IOException {
    Process p = process(List.of(words)).redirectOutput(ProcessBuilder.Redirect.PIPE).start();
    try (var out = p.inputReader()) {
      String said = String.join("\n", out.readAllLines());
      Player.check(p.onExit().join().exitValue() == 0, "jm-map " + String.join(" ", words));
      return said;
    }
  }

  /** The group's code, once {@code group-code new} has made it. */
  String code() throws IOException {
    return Files.readString(folder.resolve("own/uploads/keys/group-code.txt")).strip();
  }

  /** All that it keeps of the land that was sent, in bytes. */
  long kept() {
    try (var files = Files.walk(folder.resolve("own/uploads"))) {
      return files.map(Path::toFile).filter(f -> f.isFile()).mapToLong(f -> f.length()).sum();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private ProcessBuilder process(List<String> words) {
    List<String> command = new ArrayList<>();
    command.add(program.toString());
    command.addAll(words);
    var p = new ProcessBuilder(command).directory(folder.toFile()).inheritIO();
    // Whatever isn't set below lands in this home too, and never where a map server of this
    // computer's
    // owner keeps its data.
    p.environment().put("HOME", folder.toString());
    p.environment().put("PORT", Integer.toString(PORT));
    p.environment().put("JM_DATA", folder.resolve("data").toString());
    p.environment().put("DATA_DIR", folder.resolve("own").toString());
    return p;
  }

  @Override
  public void close() {
    stop();
  }
}
