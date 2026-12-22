"""The scenarios that run in a real game. They need a display, so they only run when asked for by name."""

load("@rules_fabric//:defs.bzl", "fabric_client_test")

def game_test(name, scenario, game, port = None, mods = [], jvm_flags = [], **kwargs):
    fabric_client_test(
        name = name,
        game = game,
        jvm_flags = [
            "-Dsharedmap.scenario=" + scenario,
            # Each its own, so that several can run at once.
            "-Dsharedmap.port=%d" % (port or 25610 + abs(hash(name)) % 1000),
            # Fails loudly if any slow step runs on the game's own thread.
            "-ea:sharedmap...",
            # No asking GitHub for newer versions, except where a test names its own list.
            "-Dsharedmap.releases=off",
        ] + jvm_flags,
        mods = [
            "//mod:shared_map",
            ":tests",
        ] + mods,
        timeout = "long",
        **kwargs
    )
