package sharedmap.format;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Reads the protocol's bytes. Strict: anything the protocol calls out of range is damage. */
final class BodyReader {
  private static final int LOWEST = -2048;
  private static final int HIGHEST = 2047;
  private static final int BRIGHTEST = 15;

  private final DataInputStream in;

  BodyReader(byte[] raw) {
    in = new DataInputStream(new ByteArrayInputStream(raw));
  }

  Body body() throws IOException {
    try {
      check(Arrays.equals(in.readNBytes(BodyWriter.MAGIC.length), BodyWriter.MAGIC), "magic");
      Dimension dimension =
          Dimension.of(name()).orElseThrow(() -> new DamagedBodyException("dimension"));
      int count = in.readUnsignedShort();
      check(count >= 1 && count <= Body.MOST_CHUNKS, "chunk count");
      List<Chunk> chunks = new ArrayList<>();
      Set<Long> places = new HashSet<>();
      for (int i = 0; i < count; i++) {
        Chunk c = chunk();
        check(places.add((long) c.cx() << 32 | (c.cz() & 0xffffffffL)), "a chunk twice");
        chunks.add(c);
      }
      check(in.read() < 0, "bytes after the end");
      return new Body(dimension, chunks);
    } catch (EOFException _) {
      throw new DamagedBodyException("cut short");
    }
  }

  private Chunk chunk() throws IOException {
    int cx = in.readInt();
    int cz = in.readInt();
    long seenAt = in.readLong();
    int count = in.readUnsignedByte();
    check(count >= 1 && count <= Chunk.MOST_LAYERS, "layer count");
    List<Layer> layers = new ArrayList<>();
    Set<Part> parts = new HashSet<>();
    for (int i = 0; i < count; i++) {
      Layer l = layer();
      check(parts.add(l.part()), "a layer twice");
      layers.add(l);
    }
    return new Chunk(cx, cz, seenAt, layers);
  }

  private Layer layer() throws IOException {
    int kind = in.readUnsignedByte();
    int slice = in.readByte();
    Part part =
        switch (kind) {
          case 0 -> new Part.Surface();
          case 1 -> new Part.Cave(slice);
          default -> throw new DamagedBodyException("layer kind");
        };
    check(kind == 1 || slice == 0, "slice of a surface");
    return new Layer(part, columns(part));
  }

  private Columns columns(Part part) throws IOException {
    byte[] present = in.readNBytes(Columns.COUNT / Byte.SIZE);
    check(present.length == Columns.COUNT / Byte.SIZE, "cut short");
    int blockCount = in.readUnsignedShort();
    check(blockCount <= Columns.COUNT, "block count");
    List<String> blocks = names(blockCount);
    List<String> biomes = names(in.readUnsignedByte());
    var out = new Columns.Builder();
    for (int i = 0; i < Columns.COUNT; i++) {
      if ((present[i >> 3] >> (i & 7) & 1) == 0) {
        check(Arrays.equals(in.readNBytes(10), new byte[10]), "an absent column that isn't zero");
      } else {
        column(out, i, part, blocks, biomes);
      }
    }
    return out.build();
  }

  private void column(
      Columns.Builder out, int i, Part part, List<String> blocks, List<String> biomes)
      throws IOException {
    int block = in.readUnsignedShort();
    int height = in.readShort();
    int ground = in.readShort();
    int biome = in.readUnsignedByte();
    int light = in.readUnsignedByte();
    Fluid fluid = fluid(in.readUnsignedByte());
    int depth = in.readUnsignedByte();
    check(block < blocks.size() && biome < biomes.size(), "name index");
    check(height >= LOWEST && height <= HIGHEST, "height");
    check(ground >= LOWEST && ground <= height, "ground");
    check(light <= BRIGHTEST, "light");
    check(fluid != Fluid.NONE || depth == 0, "depth without fluid");
    check(fluid == Fluid.NONE || depth > 0, "fluid without depth");
    switch (part) {
      case Part.Surface _ -> check(ground == height || fluid == Fluid.NONE, "ground of a bed");
      case Part.Cave(int slice) -> {
        check(ground == height, "ground of a cave floor");
        check(height >= slice * 16 - 16 && height <= slice * 16 + 15, "height outside the slice");
      }
    }
    out.set(i, blocks.get(block), height, ground, biomes.get(biome), light, fluid, depth);
  }

  private static Fluid fluid(int code) throws DamagedBodyException {
    return switch (code) {
      case 0 -> Fluid.NONE;
      case 1 -> Fluid.WATER;
      case 2 -> Fluid.LAVA;
      default -> throw new DamagedBodyException("fluid");
    };
  }

  private List<String> names(int count) throws IOException {
    List<String> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      out.add(name());
    }
    return out;
  }

  private String name() throws IOException {
    int length = in.readUnsignedShort();
    check(length <= BodyWriter.LONGEST_NAME, "name length");
    byte[] b = in.readNBytes(length);
    check(b.length == length, "cut short");
    return new String(b, StandardCharsets.UTF_8);
  }

  private static void check(boolean ok, String what) throws DamagedBodyException {
    if (!ok) {
      throw new DamagedBodyException(what);
    }
  }
}
