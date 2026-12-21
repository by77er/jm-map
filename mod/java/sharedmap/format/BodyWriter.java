package sharedmap.format;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Writes the protocol's bytes. */
final class BodyWriter {
  static final byte[] MAGIC = {'S', 'M', 'C', '1'};
  static final int LONGEST_NAME = 256;
  private static final byte[] ABSENT = new byte[10];

  private final DataOutputStream out;

  private BodyWriter(DataOutputStream out) {
    this.out = out;
  }

  private interface Step {
    void write(BodyWriter to) throws IOException;
  }

  private static byte[] bytes(Step step) {
    var bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      step.write(new BodyWriter(out));
    } catch (IOException e) {
      throw new UncheckedIOException("in memory", e);
    }
    return bytes.toByteArray();
  }

  static byte[] body(Body b) {
    return bytes(w -> w.write(b));
  }

  static byte[] layer(Layer l) {
    return bytes(w -> w.write(l));
  }

  private void write(Body b) throws IOException {
    out.write(MAGIC);
    name(b.dimension().id());
    out.writeShort(b.chunks().size());
    for (Chunk c : b.chunks()) {
      out.writeInt(c.cx());
      out.writeInt(c.cz());
      out.writeLong(c.seenAt());
      out.writeByte(c.layers().size());
      for (Layer l : c.layers()) {
        write(l);
      }
    }
  }

  private void write(Layer l) throws IOException {
    switch (l.part()) {
      case Part.Surface _ -> {
        out.writeByte(0);
        out.writeByte(0);
      }
      case Part.Cave(int slice) -> {
        out.writeByte(1);
        out.writeByte(slice);
      }
    }
    write(l.columns());
  }

  private void write(Columns c) throws IOException {
    byte[] present = new byte[Columns.COUNT / Byte.SIZE];
    for (int i = 0; i < Columns.COUNT; i++) {
      if (c.present(i)) {
        present[i >> 3] |= (byte) (1 << (i & 7));
      }
    }
    out.write(present);
    Map<String, Integer> blocks = c.blocks();
    out.writeShort(blocks.size());
    names(blocks);
    Map<String, Integer> biomes = c.biomes();
    out.writeByte(biomes.size());
    names(biomes);
    for (int i = 0; i < Columns.COUNT; i++) {
      if (!c.present(i)) {
        out.write(ABSENT);
        continue;
      }
      out.writeShort(blocks.getOrDefault(c.block(i), 0));
      out.writeShort(c.height(i));
      out.writeShort(c.ground(i));
      out.writeByte(biomes.getOrDefault(c.biome(i), 0));
      out.writeByte(c.light(i));
      out.writeByte(code(c.fluid(i)));
      out.writeByte(c.depth(i));
    }
  }

  private static int code(Fluid f) {
    return switch (f) {
      case NONE -> 0;
      case WATER -> 1;
      case LAVA -> 2;
    };
  }

  private void names(Map<String, Integer> names) throws IOException {
    for (String n : names.keySet()) {
      name(n);
    }
  }

  private void name(String s) throws IOException {
    byte[] b = s.getBytes(StandardCharsets.UTF_8);
    if (b.length > LONGEST_NAME) {
      throw new IllegalArgumentException("a name of " + b.length + " bytes");
    }
    out.writeShort(b.length);
    out.write(b);
  }
}
