package sharedmap.upload;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Optional;

/** Where the map server is. A key may only go there encrypted, or to a server on this computer. */
public record ServerAddress(URI uri) {
  public static Optional<ServerAddress> parse(String typed) {
    String text = typed.strip();
    if (!text.contains("://")) {
      text = "https://" + text;
    }
    while (text.endsWith("/")) {
      text = text.substring(0, text.length() - 1);
    }
    try {
      var uri = new URI(text);
      return allowed(uri) ? Optional.of(new ServerAddress(uri)) : Optional.empty();
    } catch (URISyntaxException _) {
      return Optional.empty();
    }
  }

  private static boolean allowed(URI uri) {
    if (uri.getScheme() == null || uri.getHost() == null) {
      return false;
    }
    if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
      return false;
    }
    return switch (uri.getScheme().toLowerCase(Locale.ROOT)) {
      case "https" -> true;
      case "http" ->
          uri.getHost().equalsIgnoreCase("localhost") || uri.getHost().equals("127.0.0.1");
      default -> false;
    };
  }

  URI at(String path) {
    return URI.create(uri + "/api/contribute/v1" + path);
  }
}
