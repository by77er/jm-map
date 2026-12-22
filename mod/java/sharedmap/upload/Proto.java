package sharedmap.upload;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * As much of Protocol Buffers' encoding as shared-map.proto needs, and gRPC's framing around each
 * message. Nothing is compressed.
 */
final class Proto {
  private Proto() {}

  private static final int VARINT = 0;
  private static final int FIXED64 = 1;
  private static final int BYTES = 2;
  private static final int FIXED32 = 5;
  private static final int HEAD = 5;

  /** One message, field by field. Every field given is written, zero or not. */
  @SuppressWarnings("CanIgnoreReturnValueSuggester") // a builder: each call adds a field
  static final class Writer {
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();

    Writer number(int field, long n) {
      key(field, VARINT);
      varint(n);
      return this;
    }

    Writer signed(int field, int n) {
      return number(field, Integer.toUnsignedLong((n << 1) ^ (n >> 31)));
    }

    Writer fixed(int field, long n) {
      key(field, FIXED64);
      for (int i = 0; i < 8; i++) {
        out.write((int) (n >>> (8 * i)));
      }
      return this;
    }

    Writer bytes(int field, byte[] data) {
      key(field, BYTES);
      varint(data.length);
      out.writeBytes(data);
      return this;
    }

    Writer text(int field, String s) {
      return bytes(field, s.getBytes(StandardCharsets.UTF_8));
    }

    /** An inner message, written even when empty: that is how a oneof says which it holds. */
    Writer message(int field, Writer inner) {
      return bytes(field, inner.done());
    }

    byte[] done() {
      return out.toByteArray();
    }

    private void key(int field, int wire) {
      varint(((long) field << 3) | wire);
    }

    private void varint(long n) {
      long rest = n;
      while ((rest & ~0x7FL) != 0) {
        out.write((int) ((rest & 0x7F) | 0x80));
        rest >>>= 7;
      }
      out.write((int) rest);
    }
  }

  /** Reads a message field by field. Anything malformed throws IllegalArgumentException. */
  static final class Reader {
    private final byte[] data;
    private int at;
    private int field;
    private int wire;

    Reader(byte[] data) {
      this.data = data;
    }

    /** Moves to the next field. False at the end. */
    boolean next() {
      if (at >= data.length) {
        return false;
      }
      long key = varint();
      field = (int) (key >>> 3);
      wire = (int) (key & 7);
      if (field <= 0 || key >>> 3 > Integer.MAX_VALUE) {
        throw new IllegalArgumentException("field " + key);
      }
      return true;
    }

    int field() {
      return field;
    }

    long number() {
      expect(VARINT);
      return varint();
    }

    int signed() {
      long n = number();
      var raw = (int) n;
      return (raw >>> 1) ^ -(raw & 1);
    }

    long fixed() {
      expect(FIXED64);
      need(8);
      long n = 0;
      for (int i = 0; i < 8; i++) {
        n |= (data[at + i] & 0xFFL) << (8 * i);
      }
      at += 8;
      return n;
    }

    byte[] bytes() {
      expect(BYTES);
      long n = varint();
      if (n > data.length - at) {
        throw new IllegalArgumentException("length " + n);
      }
      int start = at;
      at += (int) n;
      return Arrays.copyOfRange(data, start, at);
    }

    String text() {
      return new String(bytes(), StandardCharsets.UTF_8);
    }

    Reader message() {
      return new Reader(bytes());
    }

    /** A repeated number, packed or not. */
    List<Long> numbers() {
      if (wire != BYTES) {
        return List.of(number());
      }
      var packed = new Reader(bytes());
      List<Long> out = new ArrayList<>();
      while (packed.at < packed.data.length) {
        out.add(packed.varint());
      }
      return out;
    }

    void skip() {
      switch (wire) {
        case VARINT -> varint();
        case FIXED64 -> {
          need(8);
          at += 8;
        }
        case BYTES -> bytes();
        case FIXED32 -> {
          need(4);
          at += 4;
        }
        default -> throw new IllegalArgumentException("wire type " + wire);
      }
    }

    private void expect(int type) {
      if (wire != type) {
        throw new IllegalArgumentException("wire type " + wire + " for field " + field);
      }
    }

    private void need(int n) {
      if (data.length - at < n) {
        throw new IllegalArgumentException("cut short");
      }
    }

    private long varint() {
      long n = 0;
      for (int shift = 0; shift < 64; shift += 7) {
        need(1);
        byte b = data[at++];
        n |= (long) (b & 0x7F) << shift;
        if (b >= 0) {
          return n;
        }
      }
      throw new IllegalArgumentException("varint too long");
    }
  }

  /** A message as gRPC sends it: not compressed, its length, then the message. */
  static ByteBuffer frame(byte[] message) {
    var out = ByteBuffer.allocate(HEAD + message.length);
    out.put((byte) 0).putInt(message.length).put(message).flip();
    return out;
  }

  static byte[] framed(byte[] message) {
    return frame(message).array();
  }

  /** The one uncompressed message of a body that holds exactly one. */
  static Optional<byte[]> only(byte[] body) {
    if (body.length < HEAD || body[0] != 0) {
      return Optional.empty();
    }
    int length = ByteBuffer.wrap(body, 1, 4).getInt();
    if (length != body.length - HEAD) {
      return Optional.empty();
    }
    return Optional.of(Arrays.copyOfRange(body, HEAD, body.length));
  }
}
