package sharedmap.upload;

import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import sharedmap.format.WorldCode;

/**
 * Speaks gRPC with a map that offers it and answers that way, and JSON with any other. Each hello
 * decides again: the JSON one first, which every map answers, then gRPC's own if the map lists
 * "grpc". gRPC goes only to an https address.
 */
final class GrpcFirst implements MapServer {
  private static final Logger LOG = LoggerFactory.getLogger("Shared Map");

  private final MapServer json;
  private final MapServer grpc;
  private volatile boolean usingGrpc;

  GrpcFirst() {
    this(new JsonMapServer(), GrpcMapServer.usual());
  }

  GrpcFirst(MapServer json, MapServer grpc) {
    this.json = json;
    this.grpc = grpc;
  }

  boolean usingGrpc() {
    return usingGrpc;
  }

  @Override
  public Answer hello(ServerAddress server, Key key) throws InterruptedException {
    Answer plain = json.hello(server, key);
    boolean offered =
        plain instanceof Answer.Welcome w
            && w.features().contains("grpc")
            && "https".equalsIgnoreCase(server.uri().getScheme());
    Answer answer = offered ? grpc.hello(server, key) : plain;
    boolean grpcNow = offered && answer instanceof Answer.Welcome;
    if (grpcNow != usingGrpc) {
      LOG.info(
          grpcNow
              ? "Shared Map talks to the map over gRPC"
              : "Shared Map talks to the map with JSON");
    }
    usingGrpc = grpcNow;
    return grpcNow ? answer : plain;
  }

  private MapServer now() {
    return usingGrpc ? grpc : json;
  }

  @Override
  public Answer send(ServerAddress server, Key key, WorldCode world, byte[] body)
      throws InterruptedException {
    return now().send(server, key, world, body);
  }

  @Override
  public Answer signIn(ServerAddress server, Key key, WorldCode world) throws InterruptedException {
    return now().signIn(server, key, world);
  }

  @Override
  public Answer have(ServerAddress server, Key key, WorldCode world, HaveQuestion question)
      throws InterruptedException {
    return now().have(server, key, world, question);
  }

  @Override
  public Answer position(ServerAddress server, Key key, WorldCode world, Spot spot)
      throws InterruptedException {
    return now().position(server, key, world, spot);
  }

  @Override
  public Answer dropPosition(ServerAddress server, Key key, WorldCode world, Duration patience)
      throws InterruptedException {
    return now().dropPosition(server, key, world, patience);
  }
}
