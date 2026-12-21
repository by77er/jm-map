package sharedmap.upload;

import java.util.List;
import sharedmap.format.Body;
import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;

/** Chunks to send together. */
record Batch(WorldCode world, Dimension dimension, List<Chunk> chunks) {
  Batch {
    chunks = List.copyOf(chunks);
  }

  Body body() {
    return new Body(dimension, chunks);
  }

  Place placeOf(Chunk c) {
    return new Place(world, dimension, c.cx(), c.cz());
  }
}
