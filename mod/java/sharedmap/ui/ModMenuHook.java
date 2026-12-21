package sharedmap.ui;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import sharedmap.SharedMapMod;

/** Puts the settings screen behind Mod Menu's button. Only loaded if Mod Menu is there. */
public final class ModMenuHook implements ModMenuApi {
  @Override
  public ConfigScreenFactory<?> getModConfigScreenFactory() {
    return parent -> SharedMapMod.started().map(mod -> mod.settingsScreen(parent)).orElse(parent);
  }
}
