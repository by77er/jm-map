package sharedmap.ui;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Stream;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.MultiLineTextWidget;
import net.minecraft.client.gui.components.OptionsList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import org.jspecify.annotations.Nullable;
import sharedmap.format.WorldCode;
import sharedmap.upload.Courier;
import sharedmap.upload.Key;
import sharedmap.upload.Releases;
import sharedmap.upload.Settings;
import sharedmap.upload.Standing;
import sharedmap.upload.Status;

/**
 * The mod's only screen, laid out like the game's own options. A change counts a moment after the
 * player stops typing, so a pasted key is tried at once, without a button for it.
 */
public final class SettingsScreen extends OptionsSubScreen {
  private static final int BIG = 310;
  private static final int SMALL = 150;
  private static final int ROW = 20;
  private static final int LONGEST_TEXT = 200;
  private static final int SHOWN_OF_CODE = 16;
  private static final int FOOTER = 56;
  private static final long QUIET_NANOS = 800_000_000L;
  private static final List<Integer> DISK_LIMITS = List.of(16, 32, 64, 128, 256);
  private static final List<Integer> UPLOAD_LIMITS = List.of(0, 10, 25, 50, 100, 250);

  private final Courier courier;
  private final Optional<WorldCode> server;
  private final Optional<Releases.Newer> newer;
  private Settings settings;
  private Settings applied;
  private long changedAt;
  private Optional<Live> live = Optional.empty();

  /** The widgets that show how things stand right now. */
  private record Live(
      MultiLineTextWidget status, CycleButton<Boolean> share, Button clear, Button signIn) {}

  /**
   * @param parent the screen to go back to, or null for the game
   * @param server the code of the server or Realm the player is on, if land from there can be
   *     shared
   * @param newer a newer version of the mod, if there is one
   */
  @SuppressWarnings("NullAway") // the game takes no screen to go back to as "back to the game"
  public SettingsScreen(
      @Nullable Screen parent,
      Courier courier,
      Optional<WorldCode> server,
      Optional<Releases.Newer> newer) {
    super(parent, Minecraft.getInstance().options, Component.translatable("sharedmap.title"));
    this.courier = courier;
    this.server = server;
    this.newer = newer;
    settings = courier.status().settings();
    applied = settings;
  }

  @Override
  protected void addOptions() {
    OptionsList list = Objects.requireNonNull(this.list);
    newer.ifPresent(n -> list.addBig(getNewer(n)));
    list.addHeader(Component.translatable("sharedmap.section.map"));
    list.addBig(address());
    EditBox key = key();
    list.addSmall(key, removeKey(key));
    Button signIn = signIn();
    list.addSmall(signIn, openMap());
    list.addHeader(serverHeading());
    CycleButton<Boolean> share = share();
    list.addSmall(share, copyCode());
    Button clear = clear();
    list.addSmall(location(), clear);
    list.addHeader(
        Component.translatable("sharedmap.location.public").withStyle(ChatFormatting.GRAY));
    list.addSmall(uploadLimit(), diskLimit());
    live = Optional.of(new Live(statusText(), share, clear, signIn));
    tick();
  }

  @Override
  protected void addFooter() {
    layout.setFooterHeight(FOOTER);
    var footer = LinearLayout.vertical().spacing(4);
    footer.defaultCellSetting().alignHorizontallyCenter();
    live.ifPresent(l -> footer.addChild(l.status));
    footer.addChild(Button.builder(CommonComponents.GUI_DONE, _ -> onClose()).width(200).build());
    layout.addToFooter(footer);
  }

  private MultiLineTextWidget statusText() {
    return new MultiLineTextWidget(Component.empty(), font).setMaxWidth(BIG).setCentered(true);
  }

  private Component serverHeading() {
    return switch (courier.status().standing()) {
      case Standing.Accepted(String name) when !name.isEmpty() ->
          Component.translatable("sharedmap.section.server_named", name);
      case Standing.SwitchedOff(String name) when !name.isEmpty() ->
          Component.translatable("sharedmap.section.server_named", name);
      default -> Component.translatable("sharedmap.section.server");
    };
  }

  private void changed(Settings s) {
    settings = s;
    changedAt = System.nanoTime();
  }

  private EditBox address() {
    var box = new EditBox(font, BIG, ROW, Component.translatable("sharedmap.address"));
    box.setMaxLength(LONGEST_TEXT);
    box.setValue(settings.address());
    box.setTooltip(tooltip("sharedmap.address"));
    box.setResponder(typed -> changed(settings.withAddress(typed)));
    return box;
  }

  /**
   * Never shows a key: dots for one that is being typed or pasted, a hint for one that is saved.
   */
  private EditBox key() {
    var box =
        new EditBox(font, SMALL, ROW, Component.translatable("sharedmap.key")) {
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
        changed(settings.withKey(typed));
      }
    });
    return box;
  }

  private Component keyHint() {
    return settings.key().isEmpty()
        ? Component.translatable("sharedmap.key.hint").withStyle(ChatFormatting.DARK_GRAY)
        : Component.literal(Key.masked(settings.key())).withStyle(ChatFormatting.GRAY);
  }

  private Button removeKey(EditBox box) {
    return Button.builder(
            Component.translatable("sharedmap.key.remove"),
            _ -> {
              box.setValue("");
              changed(settings.withKey(""));
              box.setHint(keyHint());
            })
        .width(SMALL)
        .build();
  }

  private Button signIn() {
    return Button.builder(
            Component.translatable("sharedmap.sign_in"),
            pressed -> {
              apply();
              pressed.setMessage(Component.translatable("sharedmap.sign_in.asking"));
              SignInFlow.start(
                  minecraft,
                  this,
                  courier,
                  why -> {
                    pressed.setMessage(Component.translatable("sharedmap.sign_in"));
                    pressed.setTooltip(Tooltip.create(why));
                  });
            })
        .width(SMALL)
        .tooltip(tooltip("sharedmap.sign_in.why"))
        .build();
  }

  /** Opens the page of the newer version, after the game's usual question about links. */
  private Button getNewer(Releases.Newer n) {
    return Button.builder(
            Component.translatable("sharedmap.newer.button", n.version()),
            _ ->
                minecraft.gui.setScreen(
                    new ConfirmLinkScreen(
                        yes -> {
                          if (yes) {
                            Browser.open(n.page());
                          }
                          minecraft.gui.setScreen(this);
                        },
                        n.page(),
                        true)))
        .width(BIG)
        .build();
  }

  /** The map itself, as anyone sees it. */
  private Button openMap() {
    var b =
        Button.builder(
                Component.translatable("sharedmap.open_map"),
                _ ->
                    settings
                        .parsedAddress()
                        .ifPresent(a ->
                            minecraft.gui.setScreen(
                                new ConfirmLinkScreen(
                                    yes -> {
                                      if (yes) {
                                        Browser.open(a.uri());
                                      }
                                      minecraft.gui.setScreen(this);
                                    },
                                    a.uri(),
                                    true))))
            .width(SMALL)
            .build();
    b.active = settings.parsedAddress().isPresent();
    return b;
  }

  private CycleButton<Boolean> share() {
    boolean on = server.map(s -> !settings.switchedOff().contains(s)).orElse(false);
    return CycleButton.onOffBuilder(on)
        .withTooltip(_ -> tooltip("sharedmap.server.share.why"))
        .create(
            0,
            0,
            SMALL,
            ROW,
            Component.translatable("sharedmap.server.share"),
            (_, now) -> server.ifPresent(s -> changed(settings.withServer(s, now))));
  }

  private Button copyCode() {
    var why =
        Tooltip.create(
            server
                .map(w -> w.hex().substring(0, SHOWN_OF_CODE) + "…")
                .map(shown -> Component.translatable("sharedmap.server.why", shown))
                .orElse(Component.translatable("sharedmap.server.none")));
    var b =
        Button.builder(
                Component.translatable("sharedmap.server.copy"),
                pressed -> {
                  server.ifPresent(w -> minecraft.keyboardHandler.setClipboard(w.hex()));
                  pressed.setMessage(Component.translatable("sharedmap.server.done"));
                })
            .width(SMALL)
            .tooltip(why)
            .build();
    b.active = server.isPresent();
    return b;
  }

  private CycleButton<Boolean> location() {
    return CycleButton.onOffBuilder(settings.shareLocation())
        .withTooltip(_ ->
            tooltip(
                courier.status().markers()
                        || !(courier.status().standing() instanceof Standing.Accepted)
                    ? "sharedmap.location.why"
                    : "sharedmap.location.not_yet"))
        .create(
            0,
            0,
            SMALL,
            ROW,
            Component.translatable("sharedmap.location"),
            (_, on) -> changed(settings.withShareLocation(on)));
  }

  private CycleButton<Integer> uploadLimit() {
    return CycleButton.builder(SettingsScreen::uploadLimitText, settings.uploadLimitKb())
        .withValues(choices(UPLOAD_LIMITS, settings.uploadLimitKb()))
        .withTooltip(_ -> tooltip("sharedmap.upload_limit.why"))
        .create(
            0,
            0,
            SMALL,
            ROW,
            Component.translatable("sharedmap.upload_limit"),
            (_, kb) -> changed(settings.withUploadLimitKb(kb)));
  }

  private static Component uploadLimitText(int kb) {
    return kb == 0
        ? Component.translatable("sharedmap.upload_limit.none")
        : Component.literal(kb + " KB/s");
  }

  private CycleButton<Integer> diskLimit() {
    return CycleButton.<Integer>builder(mb -> Component.literal(mb + " MB"), settings.diskLimitMb())
        .withValues(choices(DISK_LIMITS, settings.diskLimitMb()))
        .withTooltip(_ -> tooltip("sharedmap.disk_limit.why"))
        .create(
            0,
            0,
            SMALL,
            ROW,
            Component.translatable("sharedmap.disk_limit"),
            (_, mb) -> changed(settings.withDiskLimitMb(mb)));
  }

  /** The usual choices, and the current one if someone wrote another in the file. */
  private static List<Integer> choices(List<Integer> usual, int current) {
    return Stream.concat(usual.stream(), Stream.of(current)).distinct().sorted().toList();
  }

  private static Tooltip tooltip(String text) {
    return Tooltip.create(Component.translatable(text));
  }

  private Button clear() {
    return Button.builder(Component.empty(), _ -> courier.clear())
        .width(SMALL)
        .tooltip(tooltip("sharedmap.clear.why"))
        .build();
  }

  @Override
  public void tick() {
    if (!settings.equals(applied) && System.nanoTime() - changedAt > QUIET_NANOS) {
      apply();
    }
    Status now = courier.status();
    live.ifPresent(l -> {
      l.status.setMessage(StatusText.of(now));
      l.share.active = server.filter(now.servers()::containsKey).isPresent();
      l.clear.setMessage(
          Component.translatable("sharedmap.clear", StatusText.megabytes(now.diskBytes())));
      l.clear.active = now.diskBytes() > 0 || now.waiting() > 0;
      l.signIn.active = now.signIn();
    });
    repositionElements();
  }

  private void apply() {
    courier.configure(settings);
    applied = settings;
  }

  @Override
  public void removed() {
    super.removed();
    if (!settings.equals(applied)) {
      apply();
    }
  }
}
