package sharedmap.upload;

import sharedmap.format.Dimension;

/**
 * Where the player is: whole blocks, and which way they face.
 *
 * @param yaw whole degrees from 0 to 359; 0 is south and 90 west, as in the game
 * @param died whether the player has just come back after dying
 */
public record Spot(Dimension dimension, int x, int y, int z, int yaw, boolean died) {
  public Spot {
    yaw = Math.floorMod(yaw, 360);
  }

  public Spot(Dimension dimension, int x, int y, int z, int yaw) {
    this(dimension, x, y, z, yaw, false);
  }

  Spot withDied(boolean died) {
    return new Spot(dimension, x, y, z, yaw, died);
  }

  String json() {
    return "{\"dimension\":\"%s\",\"x\":%d,\"y\":%d,\"z\":%d,\"yaw\":%d,\"everybody\":true%s}"
        .formatted(dimension.id(), x, y, z, yaw, died ? ",\"died\":true" : "");
  }
}
