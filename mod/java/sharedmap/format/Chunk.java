package sharedmap.format;

import java.util.ArrayList;
import java.util.List;

/** What was seen of one chunk, and when, in Unix milliseconds. */
public record Chunk(int cx, int cz, long seenAt, List<Layer> layers) {
  static final int MOST_LAYERS = 32;

  public Chunk {
    layers = List.copyOf(layers);
    if (layers.isEmpty() || layers.size() > MOST_LAYERS) {
      throw new IllegalArgumentException(layers.size() + " layers");
    }
    if (layers.stream().map(Layer::part).distinct().count() != layers.size()) {
      throw new IllegalArgumentException("the same part twice");
    }
  }

  /**
   * Both together. A newer surface replaces the old one; newer cave floors are added to the old.
   */
  public Chunk with(Chunk newer) {
    List<Layer> out = new ArrayList<>(layers);
    for (Layer add : newer.layers) {
      int at = out.stream().map(Layer::part).toList().indexOf(add.part());
      if (at < 0) {
        out.add(add);
      } else {
        out.set(at, onTop(out.get(at), add));
      }
    }
    return new Chunk(cx, cz, newer.seenAt, out);
  }

  private static Layer onTop(Layer old, Layer add) {
    return switch (add.part()) {
      case Part.Surface _ -> add;
      case Part.Cave _ -> new Layer(add.part(), old.columns().with(add.columns()));
    };
  }
}
