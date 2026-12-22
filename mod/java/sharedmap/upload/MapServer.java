package sharedmap.upload;

import java.time.Duration;
import sharedmap.format.WorldCode;

/** Asks the map server one thing at a time and waits for the answer. Safe from any thread. */
interface MapServer {
  Answer hello(ServerAddress server, Key key) throws InterruptedException;

  /** Sends land: an SMC1 body, gzipped. */
  Answer send(ServerAddress server, Key key, WorldCode world, byte[] body)
      throws InterruptedException;

  /** Asks for a link that signs the player in on the map's page. Nothing about it is logged. */
  Answer signIn(ServerAddress server, Key key, WorldCode world) throws InterruptedException;

  /** Asks which of these layers the map doesn't have yet. */
  Answer have(ServerAddress server, Key key, WorldCode world, HaveQuestion question)
      throws InterruptedException;

  /** Puts the player's marker on the map, or moves it. Nothing about it is logged. */
  Answer position(ServerAddress server, Key key, WorldCode world, Spot spot)
      throws InterruptedException;

  /** Takes the marker away, if the map answers in time. */
  Answer dropPosition(ServerAddress server, Key key, WorldCode world, Duration patience)
      throws InterruptedException;
}
