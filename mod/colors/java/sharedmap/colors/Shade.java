package sharedmap.colors;

/**
 * An average colour.
 *
 * @param red from 0 to 255, and so are the others
 * @param opacity from 0 to 1
 */
record Shade(double red, double green, double blue, double opacity) {
  static final Shade NOTHING = new Shade(0, 0, 0, 0);

  /** Sums of whole numbers divided and multiplied again can end up just under what they were. */
  private static final double ROUNDING = 1e-6;

  /** Each channel rounded down. */
  int rgb() {
    return (int) (red + ROUNDING) << 16 | (int) (green + ROUNDING) << 8 | (int) (blue + ROUNDING);
  }

  /** Adds up shades, each counting as much as it covers. */
  static final class Sum {
    private double red;
    private double green;
    private double blue;
    private double weight;

    void add(Shade s, double part) {
      double w = s.opacity * part;
      red += s.red * w;
      green += s.green * w;
      blue += s.blue * w;
      weight += w;
    }

    double weight() {
      return weight;
    }

    Shade average(double opacity) {
      return weight == 0
          ? NOTHING
          : new Shade(red / weight, green / weight, blue / weight, Math.min(1, opacity));
    }
  }
}
