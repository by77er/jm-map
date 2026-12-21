package com.terraformersmc.modmenu.api;

/** Compile-time only. Mod Menu provides the real one. */
public interface ModMenuApi {
  ConfigScreenFactory<?> getModConfigScreenFactory();
}
