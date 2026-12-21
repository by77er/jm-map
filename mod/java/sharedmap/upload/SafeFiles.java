package sharedmap.upload;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.stream.Stream;
import sharedmap.threads.OffGameThread;

/** Writes files so that a crash leaves either the old one or the new one, never half of one. */
final class SafeFiles {
  private static final String UNFINISHED = ".tmp";

  private SafeFiles() {}

  static void write(Path file, byte[] content) throws IOException {
    OffGameThread.check();
    Files.createDirectories(file.toAbsolutePath().getParent());
    Path unfinished = file.resolveSibling(file.getFileName() + UNFINISHED);
    try (FileChannel out =
        FileChannel.open(
            unfinished,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      ByteBuffer left = ByteBuffer.wrap(content);
      while (left.hasRemaining()) {
        out.write(left);
      }
      out.force(true);
    }
    Files.move(unfinished, file, StandardCopyOption.REPLACE_EXISTING);
  }

  /** Every finished file under a folder. What a crash left unfinished is deleted. */
  static List<Path> tidied(Path folder) throws IOException {
    OffGameThread.check();
    List<Path> all;
    try (Stream<Path> files = Files.walk(folder)) {
      all = files.filter(Files::isRegularFile).toList();
    } catch (NoSuchFileException _) {
      return List.of();
    }
    for (Path file : all) {
      if (isUnfinished(file)) {
        Files.deleteIfExists(file);
      }
    }
    return all.stream().filter(f -> !isUnfinished(f)).toList();
  }

  private static boolean isUnfinished(Path file) {
    return file.toString().endsWith(UNFINISHED);
  }
}
