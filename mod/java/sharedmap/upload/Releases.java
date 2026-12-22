package sharedmap.upload;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asks GitHub whether there is a newer version of the mod. Only the list of the mod's tags is
 * fetched, with nothing about the player in the request.
 */
public final class Releases {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");

  /**
   * The mod's release tags, such as mod-v1.4.4. The map has releases of its own, many more, so the
   * list of releases would soon hide the mod's.
   */
  public static final URI GITHUB =
      URI.create("https://api.github.com/repos/by77er/jm-map/git/matching-refs/tags/mod-v");

  private static final String TAG = "refs/tags/mod-v";
  private static final String PAGES = "https://github.com/by77er/jm-map/releases/tag/mod-v";
  private static final Duration PATIENCE = Duration.ofSeconds(10);

  /** A newer version, and the page to get it from. */
  public record Newer(String version, URI page) {}

  private Releases() {}

  /** Asks on another thread. Any trouble only means that there is no answer. */
  public static CompletableFuture<Optional<Newer>> check(URI list, String current) {
    var request =
        HttpRequest.newBuilder(list)
            .timeout(PATIENCE)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "sharedmap")
            .GET()
            .build();
    var client =
        HttpClient.newBuilder()
            .connectTimeout(PATIENCE)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    return client
        .sendAsync(request, HttpResponse.BodyHandlers.ofString())
        .thenApply(r -> r.statusCode() == 200 ? newest(r.body(), current) : Optional.<Newer>empty())
        .exceptionally(e -> {
          LOG.debug("Couldn't look for a newer version: {}", e.getClass().getSimpleName());
          return Optional.empty();
        })
        .whenComplete((_, _) -> client.close());
  }

  /** The newest version in GitHub's list of tags, if it is newer than this one. */
  static Optional<Newer> newest(String json, String current) {
    Optional<int[]> mine = version(current);
    if (mine.isEmpty()) {
      return Optional.empty();
    }
    int[] best = mine.get();
    Optional<Newer> out = Optional.empty();
    try {
      for (JsonElement e : JsonParser.parseString(json).getAsJsonArray()) {
        String ref = text(e.getAsJsonObject(), "ref");
        if (!ref.startsWith(TAG)) {
          continue;
        }
        String v = ref.substring(TAG.length());
        Optional<int[]> parsed = version(v);
        if (parsed.isPresent() && Arrays.compare(parsed.get(), best) > 0) {
          best = parsed.get();
          out = Optional.of(new Newer(v, URI.create(PAGES + v)));
        }
      }
    } catch (RuntimeException e) { // not a list as GitHub sends it, such as an error
      LOG.debug("Couldn't read the list of versions: {}", e.getClass().getSimpleName());
      return Optional.empty();
    }
    return out;
  }

  private static String text(JsonObject o, String name) {
    JsonElement e = o.get(name);
    return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
  }

  /** Three whole numbers, such as 1.4.4. */
  static Optional<int[]> version(String text) {
    if (!text.matches("\\d{1,6}\\.\\d{1,6}\\.\\d{1,6}")) {
      return Optional.empty();
    }
    return Optional.of(Arrays.stream(text.split("\\.")).mapToInt(Integer::parseInt).toArray());
  }
}
