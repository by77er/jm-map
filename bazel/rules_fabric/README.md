# rules_fabric

Bazel rules for [Fabric](https://fabricmc.net) mods on Minecraft 26.1 and newer, where the game's own class names are readable
and a mod compiles straight against the game. No Gradle, no Loom.

```starlark
# MODULE.bazel
bazel_dep(name = "rules_fabric")
local_path_override(module_name = "rules_fabric", path = "bazel/rules_fabric")

fabric = use_extension("@rules_fabric//:extensions.bzl", "fabric")
fabric.game(
    name = "minecraft",
    minecraft = "26.4",
    loader = "0.20.0",
    api = "0.169.2+26.4",
    api_modules = ["fabric-lifecycle-events-v1"],
)
use_repo(fabric, "minecraft")
```

```starlark
# BUILD.bazel
load("@rules_fabric//:defs.bzl", "fabric_client", "fabric_client_test", "fabric_mod")

fabric_mod(
    name = "my_mod",
    srcs = glob(["*.java"]),
    game = "@minecraft",
    resources = ["my_mod.mixins.json"],
    version = "1.0.0",
)

fabric_client(name = "play", game = "@minecraft", mods = [":my_mod"])

fabric_client_test(name = "game_test", game = "@minecraft", mods = [":my_mod"])
```

- `bazel build //:my_mod` gives `my_mod-1.0.0.jar`, ready for a `mods` folder, and the same bytes each time. `fabric.mod.json` is an
  ordinary one with `"version": "${version}"`. The build fails if it names an entry point, mixin or icon that isn't in the jar.
- `bazel run //:play` starts a separate game with the mod, offline, in `~/.cache/rules_fabric/run/play`.
- `bazel test //:game_test` plays [Fabric's client game tests](https://docs.fabricmc.net/develop/automatic-testing) in a real game. It
  needs a display and is tagged `manual`. A mod with such tests adds `@minecraft//:gametest` to its `deps`.

A test that starts a server has to agree to [Minecraft's EULA](https://aka.ms/MinecraftEULA) itself, by writing `eula.txt`.

Add as many `fabric.game` tags as you like, to test one jar on several versions.

## What a game repository holds

| Target | |
|---|---|
| `//:minecraft` | the game and its libraries, to compile against |
| `//:loader`, `//:api` | Fabric Loader with mixin, and the chosen Fabric API modules |
| `//:gametest` | Fabric's client game tests |
| `//lib:gson` and so on | one library, for code that doesn't need the game |

`fabric_mod` adds the first three by itself.

## Downloads

Only from Mojang and Fabric. The first use of a version writes the address and SHA-256 of every file to `MODULE.bazel.lock`; commit that.
A file is downloaded when something that needs it is built, and never before.

## Java

Minecraft 26.x needs Java 25. Put this in `.bazelrc`:

```
common --java_language_version=25
common --java_runtime_version=remotejdk_25
common --tool_java_language_version=25
common --tool_java_runtime_version=remotejdk_25
```

## Left out

Minecraft before 26.1, which would need remapping; other loaders; dedicated server runs; and interface injection and access wideners
at compile time (an access widener for the running game works).

## Tests

`bazel test //...` in this folder, and `bazel test //tests:in_the_game_test` for the one that plays.
