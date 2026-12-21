package sharedmap.format;

import java.io.IOException;

/** The bytes aren't a body as the protocol describes it. */
public final class DamagedBodyException extends IOException {
  private static final long serialVersionUID = 1L;

  DamagedBodyException(String what) {
    super("damaged body: " + what);
  }
}
