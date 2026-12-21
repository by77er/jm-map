package sharedmap.colors;

import java.awt.color.ColorSpace;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;

/** Reads the game's textures, and only ever gives out averages. */
final class Textures {
  /** Model files measure textures in sixteenths. */
  private static final int UNITS = 16;

  private final Map<String, BufferedImage> read = new HashMap<>();

  /** Part of a texture, in sixteenths. */
  record Area(double left, double top, double right, double bottom) {
    static final Area ALL = new Area(0, 0, UNITS, UNITS);

    static Area between(double u0, double v0, double u1, double v1) {
      return new Area(Math.min(u0, u1), Math.min(v0, v1), Math.max(u0, u1), Math.max(v0, v1));
    }
  }

  /** The plain mean of the pixels that aren't fully clear, in an animation's first frame. */
  Shade mean(String texture, Area area) {
    BufferedImage image = image(texture);
    int width = image.getWidth();
    int height = Math.min(image.getHeight(), width);
    int left = Math.clamp((long) Math.floor(area.left / UNITS * width), 0, width - 1);
    int top = Math.clamp((long) Math.floor(area.top / UNITS * height), 0, height - 1);
    int right = Math.clamp((long) Math.ceil(area.right / UNITS * width), left + 1, width);
    int bottom = Math.clamp((long) Math.ceil(area.bottom / UNITS * height), top + 1, height);
    long red = 0;
    long green = 0;
    long blue = 0;
    long alpha = 0;
    int seen = 0;
    for (int y = top; y < bottom; y++) {
      for (int x = left; x < right; x++) {
        int p = image.getRGB(x, y);
        if (p >>> 24 != 0) {
          red += p >> 16 & 255;
          green += p >> 8 & 255;
          blue += p & 255;
          alpha += p >>> 24;
          seen++;
        }
      }
    }
    if (seen == 0) {
      return Shade.NOTHING;
    }
    double pixels = (right - left) * (double) (bottom - top);
    return new Shade(
        (double) red / seen, (double) green / seen, (double) blue / seen, alpha / 255.0 / pixels);
  }

  int pixel(String texture, int x, int y) {
    return image(texture).getRGB(x, y) & 0xffffff;
  }

  private BufferedImage image(String texture) {
    return read.computeIfAbsent(texture, Textures::load);
  }

  private static BufferedImage load(String texture) {
    try (InputStream in = Game.open("assets/minecraft/textures/" + texture + ".png")) {
      return withPlainGreys(ImageIO.read(in));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Java brightens grey pictures when asked for their colours, so those are copied by hand. */
  private static BufferedImage withPlainGreys(BufferedImage image) {
    if (image.getColorModel().getColorSpace().getType() != ColorSpace.TYPE_GRAY) {
      return image;
    }
    var out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
    int bits = Math.min(8, image.getColorModel().getComponentSize(0));
    int scale = 255 / ((1 << bits) - 1);
    int[] sample = new int[image.getRaster().getNumBands()];
    for (int y = 0; y < image.getHeight(); y++) {
      for (int x = 0; x < image.getWidth(); x++) {
        image.getRaster().getPixel(x, y, sample);
        int alpha = sample.length > 1 ? sample[1] * scale : image.getRGB(x, y) >>> 24;
        out.setRGB(x, y, alpha << 24 | sample[0] * scale * 0x010101);
      }
    }
    return out;
  }
}
