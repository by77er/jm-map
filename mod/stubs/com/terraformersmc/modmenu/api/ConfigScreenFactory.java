package com.terraformersmc.modmenu.api;

import net.minecraft.client.gui.screens.Screen;

/** Compile-time only. Mod Menu provides the real one. */
public interface ConfigScreenFactory<S extends Screen> {
  S create(Screen parent);
}
