package sharedmap.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Fluid;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.format.WorldCode;

/**
 * The mod's map client against a map that already runs, such as the live one, with a test key from
 * a file. Neither the key nor a sign-in link is ever printed. Run by hand:
 *
 * <pre>
 * bazel test //mod:grpc_live_test --test_env=SHAREDMAP_SERVER=https://map.example \
 *     --test_env=SHAREDMAP_KEY_FILE=/path/to/code --test_env=SHAREDMAP_PLAYER=a_test_name \
 *     --test_env=SHAREDMAP_WORLD=64-hex-digits
 * </pre>
 */
class GrpcLiveTest {
  @Test
  void live() throws java.io.IOException, InterruptedException {
    var address = ServerAddress.parse(System.getenv("SHAREDMAP_SERVER")).orElseThrow();
    var key =
        Key.parse(Files.readString(Path.of(System.getenv("SHAREDMAP_KEY_FILE"))).strip())
            .orElseThrow()
            .forPlayer(System.getenv("SHAREDMAP_PLAYER"));
    var world = WorldCode.parse(System.getenv("SHAREDMAP_WORLD")).orElseThrow();
    var grpc = GrpcMapServer.usual();

    var first = new GrpcFirst(new JsonMapServer(), grpc);
    var welcome = assertInstanceOf(Answer.Welcome.class, first.hello(address, key));
    assertTrue(first.usingGrpc(), "the map offers gRPC, and it answers");
    assertTrue(welcome.worlds().containsKey(world), "the test server is on the map");

    byte[] land = new Body(Dimension.OVERWORLD, List.of(plain(0, 0, 64))).packed();
    assertEquals(new Answer.Accepted(), first.send(address, key, world, land));
    var question =
        HaveQuestion.of(
            new Batch(world, Dimension.OVERWORLD, List.of(plain(0, 0, 64), plain(1, 0, 64))));
    var needed = assertInstanceOf(Answer.Needed.class, first.have(address, key, world, question));
    assertTrue(!needed.indexes().contains(0), "not the chunk just sent: " + needed);

    var spot = new Spot(Dimension.OVERWORLD, 8, 65, 8, 0);
    assertEquals(new Answer.Accepted(), first.position(address, key, world, spot));
    Thread.sleep(3_000);
    assertEquals(
        new Answer.Accepted(), first.dropPosition(address, key, world, Duration.ofSeconds(5)));

    if (welcome.features().contains("sign-in")) {
      var link = assertInstanceOf(Answer.SignInLink.class, first.signIn(address, key, world));
      assertTrue(
          link.link().toString().startsWith(address.uri() + "/sign-in#"), "a link on the map");
    }
  }

  private static Chunk plain(int cx, int cz, int height) {
    var out = new Columns.Builder();
    for (int i = 0; i < Columns.COUNT; i++) {
      out.set(i, "minecraft:stone", height, height, "minecraft:plains", 15, Fluid.NONE, 0);
    }
    return new Chunk(cx, cz, 1_000L, List.of(new Layer(new Part.Surface(), out.build())));
  }
}
