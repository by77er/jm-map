package sharedmap.upload;

import sharedmap.format.Dimension;

/**
 * Where the player is: whole blocks, and which way they face.
 *
 * @param yaw whole degrees from 0 to 359; 0 is south and 90 west, as in the game
 */
public record Spot(Dimension dimension, int x, int y, int z, int yaw) {
  public Spot {
    yaw = Math.floorMod(yaw, 360);
  }

  String json() {
    return "{\"dimension\":\"%s\",\"x\":%d,\"y\":%d,\"z\":%d,\"yaw\":%d,\"everybody\":true}"
        .formatted(dimension.id(), x, y, z, yaw);
  }
}
