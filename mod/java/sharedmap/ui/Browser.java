package sharedmap.ui;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Opens a link in the player's browser. The game has a call for this too, but it writes the whole
 * link to its log when it fails, and a sign-in link must never be written anywhere.
 */
final class Browser {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");

  private Browser() {}

  /** Whether the browser could be asked to open it. */
  static boolean open(URI link) {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    List<String> command =
        os.contains("win")
            ? List.of("rundll32", "url.dll,FileProtocolHandler", link.toString())
            : os.contains("mac")
                ? List.of("open", link.toString())
                : List.of("xdg-open", link.toString());
    try {
      new ProcessBuilder(command)
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .redirectError(ProcessBuilder.Redirect.DISCARD)
          .start();
      return true;
    } catch (IOException e) {
      LOG.warn("Couldn't open the browser: {}", e.getClass().getSimpleName());
      return false;
    }
  }
}
