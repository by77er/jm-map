# Shared Map, a Fabric mod

It sends the land you see in Minecraft to a map that you share with friends. Nothing is recorded or sent
until you paste the group's code, and only on servers and Realms that the map accepts.

## What you need

- Minecraft Java 26.4 or 26.4.1
- [Fabric Loader](https://fabricmc.net/use/installer/) 0.20.0 or newer
- [Fabric API](https://modrinth.com/mod/fabric-api) for your version, 0.167.1 or newer
- `shared-map-1.4.6.jar`, and the group's code, from the person who runs the map

Java comes with Minecraft. Mod Menu, JourneyMap, Sodium and Iris are fine to have and aren't needed.

## Setting it up

1. Put the two jars, this one and Fabric API, in your `mods` folder and start the game.
2. Open the settings: type `/sharedmap` in chat, or use Mod Menu.
3. Paste the code. The screen tries it at once and says whether it works.
4. Play. When you join, the chat says whether the map accepts that server or Realm. `/sharedmap status`
   says how it's going.

If the map doesn't accept it, press **Copy server code** and give that to the person who runs the map. To
keep a server off the map yourself, switch off **Share this server**. **Share my location** puts a marker
with your name where you are on the map, which anyone who opens the map can see; it's on to begin with.

On slow or metered internet, set an **upload limit**. Everything that is kept on your computer is in the
`sharedmap` folder beside `mods`. You can delete that folder whenever the game is closed; you only lose
land that wasn't sent yet.

The first time you join a world after starting the game, the mod asks GitHub whether a newer version is
out. If one is, the chat says so with a link to it, and so does the settings screen. Nothing about you is
in that request.

## What was tried

In the real game, on Linux with Minecraft 26.4 (Loader 0.20.0) and 26.4.1, and on Windows with 26.4.1. It
should work on a Mac too, but nobody tried that yet, nor a real Realm: the tests use a made-up one.

## Building it

```sh
bazel build //mod:shared_map    # the jar, in bazel-bin/mod
bazel test //mod/...            # its tests
bazel run //mod:play            # the game with the mod in it, with a made-up player
bazel build //mod/colors:table  # the colours the map draws with
```

Bazel gets the game, Fabric and the libraries from Mojang, Fabric and Maven Central, and checks each file
against a fixed SHA-256. None of them are in this repository or in our jar. The rules for that are in
[bazel/rules_fabric](../bazel/rules_fabric). The version number is in [version.bzl](version.bzl).

How the code is written: [STYLE.md](STYLE.md).
