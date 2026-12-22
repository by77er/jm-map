package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class ReleasesTest {
  /** As GitHub lists tags, shortened. */
  private static String tag(String name) {
    return "{\"ref\":\"refs/tags/%s\",\"object\":{\"type\":\"commit\"}}".formatted(name);
  }

  private static final String LIST =
      "["
          + String.join(
              ",",
              tag("mod-v1.4.10"),
              tag("mod-v1.4.2"),
              tag("mod-v1.4.9"),
              tag("mod-vtest"),
              tag("server-v2026.12.22.10"))
          + "]";

  @Test
  void findsTheNewestVersion() {
    assertEquals(
        Optional.of(
            new Releases.Newer(
                "1.4.10", URI.create("https://github.com/by77er/jm-map/releases/tag/mod-v1.4.10"))),
        Releases.newest(LIST, "1.4.3"));
  }

  @Test
  void nothingWhenThisIsTheNewest() {
    assertEquals(Optional.empty(), Releases.newest(LIST, "1.4.10"));
    assertEquals(Optional.empty(), Releases.newest(LIST, "2.0.0"));
  }

  @Test
  void nothingFromWhatIsntAList() {
    assertEquals(Optional.empty(), Releases.newest("{\"message\":\"rate limited\"}", "1.0.0"));
    assertEquals(Optional.empty(), Releases.newest("not json", "1.0.0"));
    assertEquals(Optional.empty(), Releases.newest(LIST, "1.4.3-dev"));
  }

  @Test
  void asksOverHttp() throws IOException, InterruptedException, ExecutionException {
    var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
    server.createContext(
        "/tags",
        x -> {
          byte[] body = LIST.getBytes(StandardCharsets.UTF_8);
          x.sendResponseHeaders(200, body.length);
          x.getResponseBody().write(body);
          x.close();
        });
    server.start();
    try {
      String at = "http://127.0.0.1:" + server.getAddress().getPort();
      assertEquals(
          "1.4.10",
          Releases.check(URI.create(at + "/tags"), "1.4.3").get().orElseThrow().version());
      assertEquals(Optional.empty(), Releases.check(URI.create(at + "/none"), "1.4.3").get());
    } finally {
      server.stop(0);
    }
  }
}
