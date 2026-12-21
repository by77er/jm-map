package sharedmap.upload;

import sharedmap.format.Chunk;
import sharedmap.format.Dimension;
import sharedmap.format.WorldCode;

/** What the player saw of a chunk, with the world it was seen in. */
public record Captured(WorldCode world, Dimension dimension, Chunk chunk) {
  Place place() {
    return new Place(world, dimension, chunk.cx(), chunk.cz());
  }
}
