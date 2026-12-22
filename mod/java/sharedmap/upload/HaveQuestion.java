package sharedmap.upload;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.format.Layer;
import sharedmap.format.Part;

/**
 * Which layers of a batch to ask the map about, so that it can say which it already has. As many as
 * the protocol lets one question hold; the others are simply sent.
 */
final class HaveQuestion {
  static final int MOST_LAYERS = 1024;
  static final int MOST_GROUPS = 16;
  private static final int REGION_BITS = 5;

  /** Which chunk of the batch, and which of its layers. */
  private record Asked(int chunk, int layer) {}

  private record Group(int rx, int rz, int kind, int slice) {}

  /**
   * One layer asked about.
   *
   * @param kind 0 for the surface, 1 for a cave slice
   * @param hash the layer's fingerprint
   */
  record Ref(int cx, int cz, int kind, int slice, long hash) {}

  private final Batch batch;
  private final List<Asked> asked;
  private final List<Ref> refs;
  private final String json;

  private HaveQuestion(Batch batch, List<Asked> asked, List<Ref> refs, String json) {
    this.batch = batch;
    this.asked = List.copyOf(asked);
    this.refs = List.copyOf(refs);
    this.json = json;
  }

  static HaveQuestion of(Batch batch) {
    List<Asked> asked = new ArrayList<>();
    List<Ref> refs = new ArrayList<>();
    Set<Group> groups = new HashSet<>();
    var json = new StringBuilder();
    json.append("{\"dimension\":\"").append(batch.dimension().id()).append("\",\"layers\":[");
    var hex = HexFormat.of();
    for (int c = 0; c < batch.chunks().size(); c++) {
      Chunk chunk = batch.chunks().get(c);
      for (int l = 0; l < chunk.layers().size(); l++) {
        Layer layer = chunk.layers().get(l);
        int kind = layer.part() instanceof Part.Cave ? 1 : 0;
        int slice = layer.part() instanceof Part.Cave(int s) ? s : 0;
        var group = new Group(chunk.cx() >> REGION_BITS, chunk.cz() >> REGION_BITS, kind, slice);
        if (asked.size() == MOST_LAYERS
            || (!groups.contains(group) && groups.size() == MOST_GROUPS)) {
          continue;
        }
        groups.add(group);
        json.append(asked.isEmpty() ? "[" : ",[")
            .append(chunk.cx())
            .append(',')
            .append(chunk.cz())
            .append(',')
            .append(kind)
            .append(',')
            .append(slice)
            .append(",\"")
            .append(hex.toHexDigits(layer.fingerprint()))
            .append("\"]");
        asked.add(new Asked(c, l));
        refs.add(new Ref(chunk.cx(), chunk.cz(), kind, slice, layer.fingerprint()));
      }
    }
    json.append("]}");
    return new HaveQuestion(batch, asked, refs, json.toString());
  }

  boolean isEmpty() {
    return asked.isEmpty();
  }

  int size() {
    return asked.size();
  }

  String json() {
    return json;
  }

  Dimension dimension() {
    return batch.dimension();
  }

  /** The layers asked about, in the question's order. */
  List<Ref> refs() {
    return refs;
  }

  /**
   * What is left to send: the layers the map needs and the ones it wasn't asked about. Empty if
   * nothing is.
   *
   * @param need indexes into the question, in order
   * @throws IllegalArgumentException if an index is not one of the question's
   */
  Optional<Batch> rest(List<Integer> need) {
    Set<Asked> needed = new HashSet<>();
    int last = -1;
    for (int i : need) {
      if (i <= last || i >= asked.size()) {
        throw new IllegalArgumentException("index " + i);
      }
      last = i;
      needed.add(asked.get(i));
    }
    Set<Asked> all = new HashSet<>(asked);
    List<Chunk> out = new ArrayList<>();
    for (int c = 0; c < batch.chunks().size(); c++) {
      Chunk chunk = batch.chunks().get(c);
      List<Layer> layers = new ArrayList<>();
      for (int l = 0; l < chunk.layers().size(); l++) {
        var a = new Asked(c, l);
        if (!all.contains(a) || needed.contains(a)) {
          layers.add(chunk.layers().get(l));
        }
      }
      if (!layers.isEmpty()) {
        out.add(new Chunk(chunk.cx(), chunk.cz(), chunk.seenAt(), layers));
      }
    }
    return out.isEmpty()
        ? Optional.empty()
        : Optional.of(new Batch(batch.world(), batch.dimension(), out));
  }
}
