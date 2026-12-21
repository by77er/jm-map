package sharedmap.game;

import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import sharedmap.format.Chunk;
import sharedmap.format.Columns;
import sharedmap.format.Dimension;
import sharedmap.format.Layer;
import sharedmap.format.Part;
import sharedmap.testkit.FakeMapServer;

/** Questions about what the map server got. */
record Received(FakeMapServer server) {
  int count() {
    return server.chunks().size();
  }

  Stream<Chunk> in(Dimension d) {
    return server.chunks().stream().filter(g -> g.dimension() == d).map(FakeMapServer.Got::chunk);
  }

  Stream<Layer> layers(Dimension d) {
    return in(d).flatMap(c -> c.layers().stream());
  }

  static boolean isSurface(Layer l) {
    return l.part() instanceof Part.Surface;
  }

  static boolean has(Layer l, String block) {
    Columns c = l.columns();
    return IntStream.range(0, Columns.COUNT)
        .anyMatch(i -> c.present(i) && c.block(i).startsWith("minecraft:" + block));
  }

  boolean anywhere(String block) {
    return server.chunks().stream()
        .flatMap(g -> g.chunk().layers().stream())
        .anyMatch(l -> has(l, block));
  }

  boolean inCaves(Dimension d, String block) {
    return layers(d).anyMatch(l -> !isSurface(l) && has(l, block));
  }

  /** Whether that block was the surface at that place, in any upload. */
  boolean onTop(int x, int y, int z, String block) {
    int i = (z & 15) * 16 + (x & 15);
    return surfacesOf(x >> 4, z >> 4).stream()
        .map(Layer::columns)
        .anyMatch(c -> c.present(i) && c.height(i) == y && c.block(i).equals("minecraft:" + block));
  }

  /** Every surface of one chunk of the overworld, in the order they came. */
  List<Layer> surfacesOf(int cx, int cz) {
    return in(Dimension.OVERWORLD)
        .filter(c -> c.cx() == cx && c.cz() == cz)
        .flatMap(c -> c.layers().stream())
        .filter(Received::isSurface)
        .toList();
  }
}
