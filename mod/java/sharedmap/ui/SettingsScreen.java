package sharedmap.ui;

import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import org.jspecify.annotations.Nullable;
import sharedmap.format.WorldCode;
import sharedmap.upload.Courier;
import sharedmap.upload.Key;
import sharedmap.upload.Settings;
import sharedmap.upload.Status;

/** The mod's only screen. Changes count once the player presses Done or Test connection. */
public final class SettingsScreen extends Screen {
  private static final int WIDTH = 300;
  private static final int GAP = 4;
  private static final int HALF = (WIDTH - GAP) / 2;
  private static final int ROW = 20;
  private static final int LINE = 10;
  private static final int REMOVE_WIDTH = 60;
  private static final int LABEL = 72;
  private static final int BOX = WIDTH - LABEL;
  private static final int HEIGHT = 218;
  private static final int LONGEST_TEXT = 200;
  private static final int SHOWN_OF_CODE = 16;
  private static final List<Integer> DISK_LIMITS = List.of(16, 32, 64, 128, 256);
  private static final List<Integer> UPLOAD_LIMITS = List.of(0, 10, 25, 50, 100, 250);

  private final @Nullable Screen parent;
  private final Courier courier;
  private final Optional<WorldCode> server;
  private Settings settings;
  private Optional<Live> live = Optional.empty();

  /** The widgets that show how things stand right now. */
  private record Live(
      MultiLineTextWidget status, CycleButton<Boolean> share, Button all, Button clear) {}

  /**
   * @param parent the screen to go back to, or null for the game
   * @param server the code of the server or Realm the player is on, if land from there can be
   *     shared
   */
  public SettingsScreen(@Nullable Screen parent, Courier courier, Optional<WorldCode> server) {
    super(Component.translatable("sharedmap.title"));
    this.parent = parent;
    this.courier = courier;
    this.server = server;
    settings = courier.status().settings();
  }

  @Override
  protected void init() {
    int x = (width - WIDTH) / 2;
    int right = x + HALF + GAP;
    int y = Math.max(GAP, (height - HEIGHT) / 2);
    addRenderableWidget(new StringWidget(x, y, WIDTH, LINE, title, font));
    y += LINE + GAP;
    addRenderableWidget(enabled(x, y));
    addRenderableWidget(
        button(
            "sharedmap.test", right, y, _ -> courier.configure(settings), _ -> courier.askNow()));
    y += ROW + GAP;
    label(x, y + (ROW - LINE) / 2, LABEL, Component.translatable("sharedmap.address"));
    addRenderableWidget(address(x + LABEL, y));
    y += ROW + GAP;
    label(x, y + (ROW - LINE) / 2, LABEL, Component.translatable("sharedmap.key"));
    EditBox key = addRenderableWidget(key(x + LABEL, y));
    addRenderableWidget(
        Button.builder(Component.translatable("sharedmap.key.remove"), _ -> removeKey(key))
            .bounds(x + WIDTH - REMOVE_WIDTH, y, REMOVE_WIDTH, ROW)
            .build());
    y += ROW + GAP;
    addRenderableWidget(uploadLimit(x, y));
    addRenderableWidget(diskLimit(right, y));
    y += ROW + GAP;
    label(x, y, WIDTH, codeLine());
    y += LINE;
    CycleButton<Boolean> share = addRenderableWidget(share(x, y));
    addRenderableWidget(copyCode(right, y));
    y += ROW + GAP;
    Button all = addRenderableWidget(allServers(x, y));
    Button clear = addRenderableWidget(clear(right, y));
    y += ROW + GAP;
    var status = new MultiLineTextWidget(x, y, Component.empty(), font).setMaxWidth(WIDTH);
    addRenderableWidget(status);
    addRenderableWidget(
        Button.builder(CommonComponents.GUI_DONE, _ -> done())
            .bounds(x, Math.min(height - ROW - GAP, y + 3 * LINE), WIDTH, ROW)
            .build());
    live = Optional.of(new Live(status, share, all, clear));
    tick();
  }

  private void label(int x, int y, int width, Component text) {
    addRenderableWidget(new StringWidget(x, y, width, LINE, text, font));
  }

  private static Button button(
      String text, int x, int y, Button.OnPress first, Button.OnPress second) {
    return Button.builder(
            Component.translatable(text),
            b -> {
              first.onPress(b);
              second.onPress(b);
            })
        .bounds(x, y, HALF, ROW)
        .build();
  }

  private CycleButton<Boolean> enabled(int x, int y) {
    return CycleButton.onOffBuilder(settings.enabled())
        .create(
            x,
            y,
            HALF,
            ROW,
            Component.translatable("sharedmap.enabled"),
            (_, on) -> settings = settings.withEnabled(on));
  }

  private EditBox address(int x, int y) {
    var box = new EditBox(font, x, y, BOX, ROW, Component.translatable("sharedmap.address"));
    box.setMaxLength(LONGEST_TEXT);
    box.setValue(settings.address());
    box.setResponder(typed -> settings = settings.withAddress(typed));
    return box;
  }

  /**
   * Never shows a key: dots for one that is being typed or pasted, a hint for one that is saved.
   */
  private EditBox key(int x, int y) {
    var box =
        new EditBox(
            font, x, y, BOX - REMOVE_WIDTH - GAP, ROW, Component.translatable("sharedmap.key")) {
          @Override
          protected MutableComponent createNarrationMessage() {
            return Component.translatable("sharedmap.key"); // the usual one reads the text aloud
          }
        };
    box.setMaxLength(LONGEST_TEXT);
    box.addFormatter(
        (text, _) -> FormattedCharSequence.forward("•".repeat(text.length()), Style.EMPTY));
    box.setHint(keyHint());
    box.setResponder(typed -> {
      if (!typed.isBlank()) {
        settings = settings.withKey(typed);
      }
    });
    return box;
  }

  private Component keyHint() {
    return settings.key().isEmpty()
        ? Component.translatable("sharedmap.key.hint").withStyle(ChatFormatting.DARK_GRAY)
        : Component.literal(Key.masked(settings.key())).withStyle(ChatFormatting.GRAY);
  }

  private void removeKey(EditBox box) {
    box.setValue("");
    settings = settings.withKey("");
    box.setHint(keyHint());
  }

  private CycleButton<Integer> uploadLimit(int x, int y) {
    return CycleButton.builder(SettingsScreen::uploadLimitText, settings.uploadLimitKb())
        .withValues(choices(UPLOAD_LIMITS, settings.uploadLimitKb()))
        .withTooltip(_ -> tooltip("sharedmap.upload_limit.why"))
        .create(
            x,
            y,
            HALF,
            ROW,
            Component.translatable("sharedmap.upload_limit"),
            (_, kb) -> settings = settings.withUploadLimitKb(kb));
  }

  private static Component uploadLimitText(int kb) {
    return kb == 0
        ? Component.translatable("sharedmap.upload_limit.none")
        : Component.literal(kb + " KB/s");
  }

  private CycleButton<Integer> diskLimit(int x, int y) {
    return CycleButton.<Integer>builder(mb -> Component.literal(mb + " MB"), settings.diskLimitMb())
        .withValues(choices(DISK_LIMITS, settings.diskLimitMb()))
        .withTooltip(_ -> tooltip("sharedmap.disk_limit.why"))
        .create(
            x,
            y,
            HALF,
            ROW,
            Component.translatable("sharedmap.disk_limit"),
            (_, mb) -> settings = settings.withDiskLimitMb(mb));
  }

  /** The usual choices, and the current one if someone wrote another in the file. */
  private static List<Integer> choices(List<Integer> usual, int current) {
    return Stream.concat(usual.stream(), Stream.of(current)).distinct().sorted().toList();
  }

  private static Tooltip tooltip(String text) {
    return Tooltip.create(Component.translatable(text));
  }

  private Component codeLine() {
    return server
        .map(w -> w.hex().substring(0, SHOWN_OF_CODE) + "…")
        .map(shown -> Component.translatable("sharedmap.server", shown))
        .orElse(Component.translatable("sharedmap.server.none"));
  }

  private CycleButton<Boolean> share(int x, int y) {
    boolean on = server.map(s -> !settings.switchedOff().contains(s)).orElse(false);
    return CycleButton.onOffBuilder(on)
        .withTooltip(_ ->
            tooltip(isAccepted() ? "sharedmap.server.share.why" : "sharedmap.server.share.none"))
        .create(
            x,
            y,
            HALF,
            ROW,
            Component.translatable("sharedmap.server.share"),
            (_, now) -> server.ifPresent(s -> settings = settings.withServer(s, now)));
  }

  private boolean isAccepted() {
    return server.filter(courier.status().servers()::containsKey).isPresent();
  }

  private Button allServers(int x, int y) {
    return Button.builder(
            Component.translatable("sharedmap.servers"),
            _ ->
                minecraft.gui.setScreen(
                    new ServersScreen(
                        this, courier.status().servers(), settings, s -> settings = s)))
        .bounds(x, y, HALF, ROW)
        .build();
  }

  private Button copyCode(int x, int y) {
    var b =
        Button.builder(
                Component.translatable("sharedmap.server.copy"),
                pressed -> {
                  server.ifPresent(w -> minecraft.keyboardHandler.setClipboard(w.hex()));
                  pressed.setMessage(Component.translatable("sharedmap.server.done"));
                })
            .bounds(x, y, HALF, ROW)
            .tooltip(tooltip("sharedmap.server.why"))
            .build();
    b.active = server.isPresent();
    return b;
  }

  private Button clear(int x, int y) {
    return Button.builder(Component.empty(), _ -> courier.clear())
        .bounds(x, y, HALF, ROW)
        .tooltip(tooltip("sharedmap.clear.why"))
        .build();
  }

  @Override
  public void tick() {
    Status now = courier.status();
    live.ifPresent(l -> {
      l.status.setMessage(StatusText.of(now));
      l.share.active = isAccepted();
      l.all.active = !now.servers().isEmpty();
      l.clear.setMessage(
          Component.translatable("sharedmap.clear", StatusText.megabytes(now.diskBytes())));
      l.clear.active = now.diskBytes() > 0 || now.waiting() > 0;
    });
  }

  private void done() {
    courier.configure(settings);
    onClose();
  }

  @Override
  public void onClose() {
    minecraft.gui.setScreen(parent);
  }
}
