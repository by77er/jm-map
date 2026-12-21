"""The `fabric` module extension: fetches Minecraft, Fabric Loader and Fabric API.

    fabric = use_extension("@rules_fabric//:extensions.bzl", "fabric")
    fabric.game(
        name = "minecraft",
        minecraft = "26.4",
        loader = "0.20.0",
        api = "0.169.2+26.4",
        api_modules = ["fabric-lifecycle-events-v1"],
    )
    use_repo(fabric, "minecraft")

The first time, it asks Mojang's version manifest and Fabric's Maven which files that means and what
their SHA-256 is. The answers are kept in MODULE.bazel.lock, so after that it asks nobody, and each
file is only downloaded when something that needs it is built.
"""

load("//private:repos.bzl", "game_repo", "jar_repo")

_MANIFEST = "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json"
_FABRIC_MAVEN = "https://maven.fabricmc.net/"
_FABRIC_META = "https://meta.fabricmc.net/v2/versions/loader/{}/{}"

# Runs tests in a real game. It isn't in the Fabric API jar that players have.
_GAMETEST = "fabric-client-gametest-api-v1"

def _maven_url(base, coordinate):
    """The address of a group:artifact:version[:classifier] jar."""
    parts = coordinate.split(":")
    file = "-".join(parts[1:]) + ".jar"
    return "/".join([base.rstrip("/"), parts[0].replace(".", "/"), parts[1], parts[2], file])

def _json(mctx, url):
    mctx.download(url, "answer.json")
    return json.decode(mctx.read("answer.json"))

def _minecraft(mctx, version):
    listed = [v for v in _json(mctx, _MANIFEST)["versions"] if v["id"] == version]
    if not listed:
        fail("Mojang doesn't list a Minecraft version '{}'".format(version))
    about = _json(mctx, listed[0]["url"])
    libraries = []
    for library in about["libraries"]:
        systems = [r["os"]["name"] for r in library.get("rules", []) if r["action"] == "allow" and "os" in r]
        libraries.append([library["name"], library["downloads"]["artifact"]["url"], systems[0] if systems else ""])
    return {
        "assets": [about["assetIndex"]["id"], about["assetIndex"]["url"]],
        "client": about["downloads"]["client"]["url"],
        "libraries": libraries,
    }

def _loader(mctx, minecraft, version):
    about = _json(mctx, _FABRIC_META.format(minecraft, version))
    libraries = about["launcherMeta"]["libraries"]
    return {
        "libraries": [_maven_url(l["url"], l["name"]) for l in libraries["common"] + libraries["client"]],
        "loader": _maven_url(_FABRIC_MAVEN, about["loader"]["maven"]),
        "main": about["launcherMeta"]["mainClass"]["client"],
    }

def _dependencies(mctx, coordinate):
    """The Fabric API modules a POM names, as {artifact: coordinate}."""
    mctx.download(_maven_url(_FABRIC_MAVEN, coordinate).removesuffix(".jar") + ".pom", "answer.pom")
    found = {}
    for block in mctx.read("answer.pom").split("<dependency>")[1:]:
        field = {k: block.split("<" + k + ">")[1].split("</")[0].strip() for k in ["groupId", "artifactId", "version"]}
        if field["groupId"] == "net.fabricmc.fabric-api":
            found[field["artifactId"]] = ":".join([field["groupId"], field["artifactId"], field["version"]])
    return found

def _api(mctx, version, modules):
    whole = "net.fabricmc.fabric-api:fabric-api:" + version
    offered = _dependencies(mctx, whole)
    chosen, todo = {}, list(modules)
    for _ in range(len(offered) + 1):
        more = []
        for module in todo:
            if module in chosen:
                continue
            if module not in offered:
                fail("Fabric API {} has no module '{}'. It has: {}".format(version, module, ", ".join(sorted(offered))))
            chosen[module] = _maven_url(_FABRIC_MAVEN, offered[module])
            more.extend(_dependencies(mctx, offered[module]).keys())
        todo = more
    return {
        "gametest": _maven_url(_FABRIC_MAVEN, offered[_GAMETEST]),
        "modules": chosen,
        "whole": _maven_url(_FABRIC_MAVEN, whole),
    }

def _repo_name(url):
    folder, _, file = url.rpartition("/")
    folder = folder.rpartition("/")[2]

    # Mojang's jars are all called client.jar, each in a folder named by its SHA-1.
    name = "file_" + (folder[:8] + "_" if len(folder) == 40 else "") + file
    return "".join([c if c.isalnum() or c in "._-" else "_" for c in name.elems()])

def _resolve(mctx, game, facts):
    """What a set of versions consists of. Each key names everything its answer depends on."""
    parts = {
        "api": "api {} {}".format(game.api, " ".join(sorted(game.api_modules))),
        "loader": "loader {} for {}".format(game.loader, game.minecraft),
        "minecraft": "minecraft " + game.minecraft,
    }
    known = {part: facts.get(key) or mctx.facts.get(key) for part, key in parts.items()}
    if not known["minecraft"]:
        known["minecraft"] = _minecraft(mctx, game.minecraft)
    if not known["loader"]:
        known["loader"] = _loader(mctx, game.minecraft, game.loader)
    if not known["api"]:
        known["api"] = _api(mctx, game.api, game.api_modules)
    for part, key in parts.items():
        facts[key] = known[part]
    return struct(tag = game, **known)

def _fabric_impl(mctx):
    facts = {}
    games = {}
    for module in mctx.modules:
        for game in module.tags.game:
            if game.name in games:
                fail("two fabric.game tags are named '{}'".format(game.name))
            games[game.name] = _resolve(mctx, game, facts)

    repos = {}
    for game in games.values():
        for url in ([game.minecraft["client"], game.minecraft["assets"][1], game.loader["loader"], game.api["whole"], game.api["gametest"]] +
                    [l[1] for l in game.minecraft["libraries"]] + game.loader["libraries"] + list(game.api["modules"].values())):
            repos[url] = _repo_name(url)

    # Mojang only publishes SHA-1, so a file seen for the first time is downloaded once to learn its SHA-256.
    known = mctx.facts.get("sha256") or {}
    waiting = {
        url: mctx.download(url, "files/{}".format(i), block = False)
        for i, url in enumerate(repos)
        if url not in known
    }
    facts["sha256"] = {url: known[url] if url in known else waiting[url].wait().sha256 for url in repos}

    for url, name in repos.items():
        jar_repo(name = name, sha256 = facts["sha256"][url], url = url)
    for name, game in games.items():
        game_repo(
            name = name,
            api_jar = repos[game.api["whole"]],
            api_modules = [repos[u] for u in game.api["modules"].values()],
            asset_index = game.minecraft["assets"][0],
            asset_index_file = repos[game.minecraft["assets"][1]],
            client = repos[game.minecraft["client"]],
            gametest = repos[game.api["gametest"]],
            libraries = {l[0]: "{} {}".format(repos[l[1]], l[2]) for l in game.minecraft["libraries"]},
            loader = [repos[u] for u in [game.loader["loader"]] + game.loader["libraries"]],
            main_class = game.loader["main"],
            minecraft = game.tag.minecraft,
        )
    return mctx.extension_metadata(reproducible = True, facts = facts)

_game = tag_class(
    doc = "One set of versions, as a repository with that name.",
    attrs = {
        "api": attr.string(mandatory = True, doc = "Fabric API version, such as 0.169.2+26.4."),
        "api_modules": attr.string_list(doc = "The Fabric API modules the mod compiles against. What they need comes along."),
        "loader": attr.string(mandatory = True, doc = "Fabric Loader version."),
        "minecraft": attr.string(mandatory = True, doc = "Minecraft version, 26.1 or newer."),
        "name": attr.string(mandatory = True, doc = "Name of the repository."),
    },
)

fabric = module_extension(
    implementation = _fabric_impl,
    tag_classes = {"game": _game},
)
