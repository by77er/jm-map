"""The repositories the extension makes: one for each file, and one that ties a game version together."""

def _jar_repo_impl(rctx):
    file = rctx.attr.url.rsplit("/", 1)[1]
    rctx.download(rctx.attr.url, file, sha256 = rctx.attr.sha256)
    lines = ["package(default_visibility = [\"//visibility:public\"])"]
    if file.endswith(".jar"):
        lines = ["load(\"@rules_java//java:java_import.bzl\", \"java_import\")"] + lines + [
            "java_import(name = \"jar\", jars = [\"{}\"])".format(file),
        ]
    lines.append("filegroup(name = \"file\", srcs = [\"{}\"])".format(file))
    rctx.file("BUILD.bazel", "\n".join(lines) + "\n")
    return rctx.repo_metadata(reproducible = True)

jar_repo = repository_rule(
    implementation = _jar_repo_impl,
    attrs = {
        "sha256": attr.string(mandatory = True),
        "url": attr.string(mandatory = True),
    },
)

_GAME = """load("@rules_java//java:java_library.bzl", "java_library")

package(default_visibility = ["//visibility:public"])

# The game with the libraries it comes with, to compile against.
java_library(name = "minecraft", exports = {minecraft})

# Fabric Loader and mixin.
java_library(name = "loader", exports = {loader})

# The Fabric API modules this version was asked for.
java_library(name = "api", exports = {api})

# Fabric's client game tests, for a mod with a `fabric-client-gametest` entry point.
alias(name = "gametest", actual = "@{gametest}//:jar")
alias(name = "gametest_jar", actual = "@{gametest}//:file")

# What it takes to run the game: see fabric_client.
exports_files(["game.properties"])
alias(name = "client_jar", actual = "@{client}//:file")
alias(name = "api_jar", actual = "@{api_jar}//:file")
alias(name = "asset_index", actual = "@{asset_index_file}//:file")
filegroup(
    name = "runtime",
    srcs = {runtime} + select({{
        "@platforms//os:linux": {linux},
        "@platforms//os:osx": {osx},
        "@platforms//os:windows": {windows},
    }}),
)
"""

def _game_repo_impl(rctx):
    files = {"": [], "linux": [], "osx": [], "windows": []}
    libraries = {}
    for coordinate, value in rctx.attr.libraries.items():
        repo, _, system = value.partition(" ")
        files[system].append("@{}//:file".format(repo))
        parts = coordinate.split(":")
        if not system and len(parts) == 3:
            libraries[parts[1]] = "@{}//:jar".format(repo)

    rctx.file("BUILD.bazel", _GAME.format(
        api = ["@{}//:jar".format(r) for r in rctx.attr.api_modules],
        api_jar = rctx.attr.api_jar,
        asset_index_file = rctx.attr.asset_index_file,
        client = rctx.attr.client,
        gametest = rctx.attr.gametest,
        linux = files["linux"],
        loader = ["@{}//:jar".format(r) for r in rctx.attr.loader],
        minecraft = ["@{}//:jar".format(rctx.attr.client)] + list(libraries.values()),
        osx = files["osx"],
        runtime = ["@{}//:file".format(r) for r in rctx.attr.loader] + files[""],
        windows = files["windows"],
    ))
    rctx.file("lib/BUILD.bazel", "".join(
        ["# Single libraries, for code that doesn't need the game itself.\npackage(default_visibility = [\"//visibility:public\"])\n"] +
        ["alias(name = \"{}\", actual = \"{}\")\n".format(name, label) for name, label in libraries.items()],
    ))
    rctx.file("game.properties", "minecraft={}\nmain={}\nassets={}\n".format(rctx.attr.minecraft, rctx.attr.main_class, rctx.attr.asset_index))
    return rctx.repo_metadata(reproducible = True)

game_repo = repository_rule(
    implementation = _game_repo_impl,
    attrs = {
        "api_jar": attr.string(mandatory = True),
        "api_modules": attr.string_list(),
        "asset_index": attr.string(mandatory = True),
        "asset_index_file": attr.string(mandatory = True),
        "client": attr.string(mandatory = True),
        "gametest": attr.string(mandatory = True),
        "libraries": attr.string_dict(doc = "Maven coordinate to 'repository system', where system is linux, osx, windows or empty."),
        "loader": attr.string_list(mandatory = True, doc = "Fabric Loader, then its libraries."),
        "main_class": attr.string(mandatory = True),
        "minecraft": attr.string(mandatory = True),
    },
)
