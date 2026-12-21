package sharedmap.ui;

import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import sharedmap.upload.Link;
import sharedmap.upload.Standing;
import sharedmap.upload.Status;

/** What's going on, in plain words. */
final class StatusText {
  private static final double BYTES_A_MEGABYTE = 1024 * 1024;

  private StatusText() {}

  static Component of(Status s) {
    MutableComponent line = link(s.link()).copy();
    if (s.link() instanceof Link.Connected) {
      line.append(" ").append(standing(s.standing()));
    }
    boolean allSent = s.waiting() == 0 && s.standing() instanceof Standing.Accepted;
    if (s.waiting() > 0) {
      line.append(" ").append(waiting(s.waiting()));
    } else if (allSent && s.link() instanceof Link.Connected) {
      line.append(" ").append(Component.translatable("sharedmap.status.up_to_date"));
    }
    return line.withStyle(color(s));
  }

  private static ChatFormatting color(Status s) {
    boolean isFine =
        s.link() instanceof Link.Idle
            || (s.link() instanceof Link.Connected
                && !(s.standing() instanceof Standing.NotAccepted
                    || s.standing() instanceof Standing.SwitchedOff));
    return isFine ? ChatFormatting.GREEN : ChatFormatting.YELLOW;
  }

  private static Component link(Link link) {
    return switch (link) {
      case Link.Off() -> Component.translatable("sharedmap.status.off");
      case Link.NoKey() -> Component.translatable("sharedmap.status.no_key");
      case Link.BadAddress() -> Component.translatable("sharedmap.status.bad_address");
      case Link.Idle() -> Component.translatable("sharedmap.status.idle");
      case Link.Connecting() -> Component.translatable("sharedmap.status.connecting");
      case Link.Connected(String map, String friend) ->
          Component.translatable("sharedmap.status.connected", map, friend);
      case Link.Retrying(Link.Problem why, long nextTry) ->
          problem(why)
              .append(" ")
              .append(Component.translatable("sharedmap.status.retry", secondsUntil(nextTry)));
      case Link.Stopped(Link.Reason why) -> reason(why);
    };
  }

  private static long secondsUntil(long time) {
    return Math.max(0, Math.ceilDiv(time - System.currentTimeMillis(), 1000));
  }

  private static MutableComponent problem(Link.Problem why) {
    return Component.translatable(
        switch (why) {
          case NO_ANSWER -> "sharedmap.problem.no_answer";
          case MOVED -> "sharedmap.problem.moved";
          case NOT_A_MAP -> "sharedmap.problem.not_a_map";
          case BROKEN -> "sharedmap.problem.broken";
          case BUSY -> "sharedmap.problem.busy";
        });
  }

  private static Component reason(Link.Reason why) {
    return Component.translatable(
        switch (why) {
          case BAD_KEY -> "sharedmap.status.bad_key";
          case OLD_MOD -> "sharedmap.status.old";
          case NOT_OPEN -> "sharedmap.status.not_open";
          case FULL -> "sharedmap.status.full";
        });
  }

  private static Component standing(Standing standing) {
    return switch (standing) {
      case Standing.Nowhere() -> Component.empty();
      case Standing.Unknown() -> Component.empty();
      case Standing.Accepted(String name) ->
          name.isEmpty()
              ? Component.translatable("sharedmap.server.accepted")
              : Component.translatable("sharedmap.server.accepted_as", name);
      case Standing.SwitchedOff(_) -> Component.translatable("sharedmap.server.switched_off");
      case Standing.NotAccepted() -> Component.translatable("sharedmap.server.not_accepted");
    };
  }

  private static Component waiting(int chunks) {
    return chunks == 1
        ? Component.translatable("sharedmap.status.waiting_one")
        : Component.translatable("sharedmap.status.waiting", chunks);
  }

  static String megabytes(long bytes) {
    return String.format(Locale.ROOT, "%.1f MB", bytes / BYTES_A_MEGABYTE);
  }
}
