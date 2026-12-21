package sharedmap.ui;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import sharedmap.format.WorldCode;
import sharedmap.upload.Settings;

/** Every server and Realm the map accepts, each with its own switch. */
final class ServersScreen extends Screen {
  private static final int WIDTH = 300;
  private static final int GAP = 4;
  private static final int ROW = 20;
  private static final int LINE = 10;
  private static final int AROUND = 2 * (ROW + GAP) + LINE + 2 * GAP;
  private static final int SHOWN_OF_CODE = 8;

  private final Screen parent;
  private final List<Map.Entry<WorldCode, String>> servers;
  private final Consumer<Settings> changed;
  private Settings settings;
  private int page;

  /**
   * @param changed gets the settings after each change
   */
  ServersScreen(
      Screen parent,
      Map<WorldCode, String> servers,
      Settings settings,
      Consumer<Settings> changed) {
    super(Component.translatable("sharedmap.servers.title"));
    this.parent = parent;
    this.servers =
        servers.entrySet().stream()
            .sorted(
                Map.Entry.<WorldCode, String>comparingByValue(String.CASE_INSENSITIVE_ORDER)
                    .thenComparing(e -> e.getKey().hex(), Comparator.naturalOrder()))
            .toList();
    this.settings = settings;
    this.changed = changed;
  }

  @Override
  protected void init() {
    int onePage = Math.max(1, (height - AROUND) / (ROW + GAP));
    int pages = Math.max(1, Math.ceilDiv(servers.size(), onePage));
    page %= pages;
    int x = (width - WIDTH) / 2;
    int y = GAP;
    addRenderableWidget(new StringWidget(x, y, WIDTH, LINE, title, font));
    y += LINE + GAP;
    for (var server : servers.stream().skip((long) page * onePage).limit(onePage).toList()) {
      addRenderableWidget(share(x, y, server.getKey(), server.getValue()));
      y += ROW + GAP;
    }
    if (pages > 1) {
      addRenderableWidget(
          Button.builder(
                  Component.translatable("spectatorMenu.next_page"),
                  _ -> {
                    page++;
                    rebuildWidgets();
                  })
              .bounds(x, y, WIDTH, ROW)
              .build());
    }
    addRenderableWidget(
        Button.builder(CommonComponents.GUI_DONE, _ -> onClose())
            .bounds(x, height - ROW - GAP, WIDTH, ROW)
            .build());
  }

  private CycleButton<Boolean> share(int x, int y, WorldCode code, String name) {
    Component label =
        name.isEmpty()
            ? Component.translatable(
                "sharedmap.servers.unnamed", code.hex().substring(0, SHOWN_OF_CODE))
            : Component.literal(name);
    return CycleButton.onOffBuilder(!settings.switchedOff().contains(code))
        .create(
            x,
            y,
            WIDTH,
            ROW,
            label,
            (_, on) -> {
              settings = settings.withServer(code, on);
              changed.accept(settings);
            });
  }

  @Override
  public void onClose() {
    minecraft.gui.setScreen(parent);
  }
}
