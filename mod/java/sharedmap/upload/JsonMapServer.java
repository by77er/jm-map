package sharedmap.upload;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.Body;
import sharedmap.format.WorldCode;
import sharedmap.threads.OffGameThread;

/** The map server's JSON API, as PROTOCOL.md describes it: one request and one answer at a time. */
final class JsonMapServer implements MapServer {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");
  private static final Gson GSON = new Gson();
  private static final Duration CONNECT = Duration.ofSeconds(10);
  private static final Duration ANSWER = Duration.ofSeconds(60);
  private static final int LONGEST_ANSWER = 64 * 1024;
  private static final int LONGEST_NAME = 40;
  private static final int PROTOCOL = 1;
  private static final long LONGEST_SLOW_DOWN = 3600;
  private static final long USUAL_SLOW_DOWN = 30;

  private final HttpClient http;

  JsonMapServer() {
    this(Optional.empty());
  }

  /**
   * @param tls what to trust, if not the usual authorities: for tests
   */
  JsonMapServer(Optional<SSLContext> tls) {
    // Never follows a redirect: the key would go along.
    var b =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(CONNECT)
            .executor(Executors.newVirtualThreadPerTaskExecutor());
    tls.ifPresent(b::sslContext);
    http = b.build();
  }

  @Override
  public Answer hello(ServerAddress server, Key key) throws InterruptedException {
    return exchange(request(server, key, "/hello").GET().build(), JsonMapServer::welcome);
  }

  @Override
  public Answer send(ServerAddress server, Key key, WorldCode world, byte[] body)
      throws InterruptedException {
    HttpRequest request =
        request(server, key, "/chunks")
            .header("X-World", world.hex())
            .header("Content-Type", "application/octet-stream")
            .header("Content-Encoding", "gzip")
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
    return exchange(request, _ -> new Answer.Accepted());
  }

  private static final Pattern SIGN_IN = Pattern.compile("/sign-in#[A-Za-z0-9_-]{43}");

  /** Asks for a link that signs the player in on the map's page. Nothing about it is logged. */
  @Override
  public Answer signIn(ServerAddress server, Key key, WorldCode world) throws InterruptedException {
    HttpRequest request =
        request(server, key, "/sign-in")
            .header("X-World", world.hex())
            .POST(HttpRequest.BodyPublishers.noBody())
            .build();
    return exchange(request, o -> signInLink(server, o));
  }

  static Answer signInLink(ServerAddress server, JsonObject o) {
    return signInLink(server, text(o, "path").orElse(""));
  }

  /** Only a link of the one fixed form, so that an answer can never lead to another site. */
  static Answer signInLink(ServerAddress server, String path) {
    return SIGN_IN.matcher(path).matches()
        ? new Answer.SignInLink(URI.create(server.uri() + path))
        : new Answer.Failed(Link.Problem.NOT_A_MAP);
  }

  @Override
  public Answer have(ServerAddress server, Key key, WorldCode world, HaveQuestion question)
      throws InterruptedException {
    HttpRequest request =
        request(server, key, "/have")
            .header("X-World", world.hex())
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(question.json()))
            .build();
    return exchange(request, JsonMapServer::needed);
  }

  private static Answer needed(JsonObject o) {
    if (!(o.get("need") instanceof JsonArray list)) {
      return new Answer.Failed(Link.Problem.NOT_A_MAP);
    }
    List<Integer> out = new ArrayList<>();
    for (JsonElement e : list) {
      if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
        return new Answer.Failed(Link.Problem.NOT_A_MAP);
      }
      out.add(e.getAsInt());
    }
    return new Answer.Needed(out);
  }

  /** Puts the player's marker on the map, or moves it. Nothing about it is logged. */
  @Override
  public Answer position(ServerAddress server, Key key, WorldCode world, Spot spot)
      throws InterruptedException {
    HttpRequest request =
        request(server, key, "/position")
            .header("X-World", world.hex())
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(spot.json()))
            .build();
    return exchange(request, _ -> new Answer.Accepted());
  }

  /** Takes the marker away. */
  @Override
  public Answer dropPosition(ServerAddress server, Key key, WorldCode world, Duration patience)
      throws InterruptedException {
    HttpRequest request =
        request(server, key, "/position")
            .timeout(patience)
            .header("X-World", world.hex())
            .DELETE()
            .build();
    return exchange(request, _ -> new Answer.Accepted());
  }

  /** With the group's code, the name the player goes by on the map. */
  private static final Pattern PLAYER = Pattern.compile("[A-Za-z0-9_]{1,16}");

  static Optional<String> playerOf(Key key) {
    // Only a name of the shape Minecraft gives: anything else could break the request
    return key.isGroup() && PLAYER.matcher(key.player()).matches()
        ? Optional.of(key.player())
        : Optional.empty();
  }

  private static HttpRequest.Builder request(ServerAddress server, Key key, String path) {
    var b =
        HttpRequest.newBuilder(server.at(path))
            .timeout(ANSWER)
            .header("Authorization", "Bearer " + key.secret())
            .header("User-Agent", "sharedmap");
    playerOf(key).ifPresent(name -> b.header("X-Player", name));
    return b;
  }

  private interface Reading {
    Answer read(JsonObject body);
  }

  private Answer exchange(HttpRequest request, Reading whenOk) throws InterruptedException {
    OffGameThread.check();
    HttpResponse<String> response;
    try {
      response =
          http.send(
              request,
              HttpResponse.BodyHandlers.limiting(
                  HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), LONGEST_ANSWER));
    } catch (IOException e) {
      LOG.debug("No answer from the map server: {}", e.getClass().getSimpleName());
      return new Answer.Failed(Link.Problem.NO_ANSWER);
    }
    if (response.statusCode() == 204) {
      return new Answer.Accepted();
    }
    Optional<JsonObject> body = json(response.body());
    if (response.statusCode() != 200) {
      return refusal(response, body.flatMap(b -> text(b, "error")).orElse(""));
    }
    return body.map(whenOk::read).orElse(new Answer.Failed(Link.Problem.NOT_A_MAP));
  }

  /**
   * Something in between, such as a proxy, can answer with these codes too, so a refusal only
   * counts in the map server's own words.
   */
  private static Answer refusal(HttpResponse<String> r, String error) {
    return switch (r.statusCode() + " " + error) {
      case "400 bad_body", "411 length_required" -> new Answer.BadBody();
      case "401 bad_key" -> new Answer.Stop(Link.Reason.BAD_KEY);
      case "403 wrong_world" -> new Answer.WrongWorld();
      case "404 not_open" -> new Answer.Stop(Link.Reason.NOT_OPEN);
      case "413 too_big" -> new Answer.TooBig();
      case "426 old_protocol" -> new Answer.Stop(Link.Reason.OLD_MOD);
      case "507 full" -> new Answer.Stop(Link.Reason.FULL);
      default ->
          switch (r.statusCode()) {
            case 429 -> new Answer.SlowDown(slowDown(r));
            case 301, 302, 303, 307, 308 -> new Answer.Failed(Link.Problem.MOVED);
            default -> new Answer.Failed(Link.Problem.BROKEN);
          };
    };
  }

  private static Duration slowDown(HttpResponse<String> r) {
    long seconds;
    try {
      seconds = Long.parseLong(r.headers().firstValue("Retry-After").orElse("").strip());
    } catch (NumberFormatException _) {
      seconds = USUAL_SLOW_DOWN;
    }
    return Duration.ofSeconds(Math.clamp(seconds, 1, LONGEST_SLOW_DOWN));
  }

  private static Answer welcome(JsonObject o) {
    Optional<Integer> protocol = number(o, "protocol");
    if (protocol.isEmpty() || !o.has("worlds") || !o.get("worlds").isJsonArray()) {
      return new Answer.Failed(Link.Problem.NOT_A_MAP);
    }
    if (protocol.get() != PROTOCOL) {
      return new Answer.Stop(Link.Reason.OLD_MOD);
    }
    return new Answer.Welcome(
        clean(text(o, "map").orElse("")),
        clean(text(o, "name").orElse("")),
        worlds(o.getAsJsonArray("worlds")),
        features(o),
        limit(number(o, "maxChunks"), Body.MOST_CHUNKS),
        limit(number(o, "maxBody"), Body.MOST_PACKED));
  }

  private static Set<String> features(JsonObject o) {
    Set<String> out = new HashSet<>();
    if (o.get("features") instanceof JsonArray list) {
      for (JsonElement e : list) {
        if (e.isJsonPrimitive()) {
          out.add(e.getAsString());
        }
      }
    }
    return out;
  }

  static int limit(Optional<Integer> theirs, int ours) {
    return theirs.filter(n -> n > 0).map(n -> Math.min(n, ours)).orElse(ours);
  }

  /** The worlds in a list of {@code {"code": …, "name": …}}. Anything else in it is skipped. */
  static Map<WorldCode, String> worlds(Iterable<JsonElement> list) {
    Map<WorldCode, String> out = new HashMap<>();
    for (JsonElement e : list) {
      if (e instanceof JsonObject o) {
        text(o, "code")
            .flatMap(WorldCode::parse)
            .ifPresent(code -> out.put(code, clean(text(o, "name").orElse(""))));
      }
    }
    return out;
  }

  static Optional<JsonObject> json(String text) {
    try {
      return Optional.ofNullable(GSON.fromJson(text, JsonElement.class))
          .filter(JsonElement::isJsonObject)
          .map(JsonElement::getAsJsonObject);
    } catch (JsonParseException _) {
      return Optional.empty();
    }
  }

  static Optional<String> text(JsonObject o, String name) {
    return Optional.ofNullable(o.get(name))
        .filter(JsonElement::isJsonPrimitive)
        .map(JsonElement::getAsString);
  }

  private static Optional<Integer> number(JsonObject o, String name) {
    try {
      return text(o, name).map(Integer::valueOf);
    } catch (NumberFormatException _) {
      return Optional.empty();
    }
  }

  /** Names from the server are shown in the game, so they may not hold formatting codes. */
  static String clean(String name) {
    String plain = name.replaceAll("[\\p{Cntrl}§]", "").strip();
    return plain.substring(0, Math.min(LONGEST_NAME, plain.length()));
  }
}
