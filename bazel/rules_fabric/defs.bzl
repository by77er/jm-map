"""Rules for Fabric mods: fabric_mod, fabric_client and fabric_client_test."""

load("@rules_java//java:java_binary.bzl", "java_binary")
load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_test.bzl", "java_test")
load("@rules_java//java/common:java_info.bzl", "JavaInfo")

def _fabric_jar_impl(ctx):
    out = ctx.actions.declare_file(ctx.attr.jar_name + ".jar")
    jars = depset(transitive = [depset([j.class_jar for j in lib[JavaInfo].java_outputs]) for lib in ctx.attr.embed])
    args = ctx.actions.args()
    args.add("--out", out)
    args.add("--version", ctx.attr.version)
    args.add("--manifest", ctx.file.manifest)
    args.add_all(jars, before_each = "--jar")
    args.add_all(ctx.files.nested, before_each = "--nested")
    prefix = "/".join([p for p in [ctx.label.workspace_root, ctx.label.package, ctx.attr.resource_strip_prefix] if p]) + "/"
    for file in ctx.files.resources:
        if not file.path.startswith(prefix):
            fail("{} isn't under '{}'; see resource_strip_prefix".format(file.path, prefix))
        args.add("--resource", file.path[len(prefix):] + "=" + file.path)
    args.use_param_file("%s", use_always = True)
    args.set_param_file_format("multiline")
    ctx.actions.run(
        executable = ctx.executable._pack,
        arguments = [args],
        inputs = depset([ctx.file.manifest] + ctx.files.resources + ctx.files.nested, transitive = [jars]),
        outputs = [out],
        mnemonic = "FabricJar",
        progress_message = "Packing Fabric mod %{label}",
    )
    return [DefaultInfo(files = depset([out]))]

_fabric_jar = rule(
    implementation = _fabric_jar_impl,
    attrs = {
        "embed": attr.label_list(providers = [JavaInfo]),
        "jar_name": attr.string(mandatory = True),
        "manifest": attr.label(allow_single_file = [".json"], mandatory = True),
        "nested": attr.label_list(allow_files = [".jar"]),
        "resource_strip_prefix": attr.string(),
        "resources": attr.label_list(allow_files = True),
        "version": attr.string(mandatory = True),
        "_pack": attr.label(default = "//tools:pack_mod", executable = True, cfg = "exec"),
    },
)

def fabric_mod(
        name,
        game,
        version,
        srcs = [],
        manifest = "fabric.mod.json",
        jar_name = None,
        resources = [],
        resource_strip_prefix = "",
        deps = [],
        embed = [],
        nested = [],
        visibility = None,
        testonly = False,
        tags = [],
        **java):
    """A Fabric mod, as one jar for the mods folder.

    The build fails if fabric.mod.json names an entry point, mixin, icon or access widener that isn't in the jar.

    Args:
      name: The jar's target. The code alone is `<name>_java`, a java_library, for tests and editors.
      game: Label of a fabric.game repository, such as "@minecraft".
      version: The mod's version. It replaces "${version}" in fabric.mod.json.
      srcs: Java files. May be empty if all the code is in `embed`.
      manifest: fabric.mod.json, as usual for Fabric but without `jars`.
      jar_name: The jar's file name without .jar. `<name>-<version>` if not given.
      resources: Other files for the jar: mixin settings, assets, the licence.
      resource_strip_prefix: Folder within the package that the resources' paths start after.
      deps: What the code needs, besides the game, Fabric Loader and the chosen Fabric API modules. Not put in the jar.
      embed: java_library targets whose own classes go in the jar too. They are also deps.
      nested: Jars of other mods to carry inside this one. They need a fabric.mod.json of their own.
      visibility: As usual.
      testonly: As usual.
      tags: As usual.
      **java: Passed on to java_library: javacopts, plugins and so on.
    """
    code = list(embed)
    if srcs:
        java_library(
            name = name + "_java",
            srcs = srcs,
            deps = deps + embed + [game + "//:minecraft", game + "//:loader", game + "//:api"],
            visibility = visibility,
            testonly = testonly,
            tags = tags,
            **java
        )
        code.append(name + "_java")
    _fabric_jar(
        name = name,
        embed = code,
        jar_name = jar_name or "{}-{}".format(name, version),
        manifest = manifest,
        nested = nested,
        resource_strip_prefix = resource_strip_prefix,
        resources = resources,
        version = version,
        visibility = visibility,
        testonly = testonly,
        tags = tags,
    )

def _play(name, game, mods, jvm_flags, with_api, extra):
    if with_api:
        mods = [game + "//:api_jar"] + mods
    return dict(
        name = name,
        main_class = "rules_fabric.tools.PlayMinecraft",
        runtime_deps = [Label("//tools:play_minecraft")],
        data = [game + "//:" + f for f in ["game.properties", "client_jar", "asset_index", "runtime"]] + mods,
        args = extra + [
            "--game",
            "$(rootpath {}//:game.properties)".format(game),
            "--client",
            "$(rootpath {}//:client_jar)".format(game),
            "--assets",
            "$(rootpath {}//:asset_index)".format(game),
            "--classpath",
            "$(rootpaths {}//:runtime)".format(game),
            "--mods",
        ] + ["$(rootpaths {})".format(m) for m in mods] + ["--jvm"] + jvm_flags,
    )

def fabric_client(name, game, mods, jvm_flags = [], with_api = True, **kwargs):
    """`bazel run` starts a separate game with these mods, offline, in its own folder: ~/.cache/rules_fabric/run/<name>.

    Args:
      name: Also the name of its game folder.
      game: Label of a fabric.game repository.
      mods: fabric_mod targets, or jars.
      jvm_flags: For the game, such as -Xmx2G.
      with_api: Whether to add Fabric API.
      **kwargs: Passed on to java_binary.
    """
    java_binary(**(_play(name, game, mods, jvm_flags, with_api, ["--sounds", "--folder", name]) | kwargs))

def fabric_client_test(name, game, mods, jvm_flags = [], with_api = True, data = [], tags = [], **kwargs):
    """Plays Fabric's client game tests in a real game. One of the mods must have a `fabric-client-gametest` entry point.

    It needs a display and downloads the game's assets, so it is tagged manual: name it to run it.
      Its logs and screenshots are in the test's outputs folder.

    Args:
      name: As usual.
      game: Label of a fabric.game repository.
      mods: fabric_mod targets, or jars.
      jvm_flags: For the game, such as -Xmx2G.
      with_api: Whether to add Fabric API, which the game tests need.
      data: Files the tests need. Name one in jvm_flags with $(rootpath LABEL).
      tags: Besides manual, local, no-sandbox and requires-network.
      **kwargs: Passed on to java_test.
    """
    play = _play(name, game, [game + "//:gametest_jar"] + mods, ["-Dfabric.client.gametest"] + jvm_flags, with_api, [])
    java_test(**(play | dict(
        data = play["data"] + data,
        use_testrunner = False,
        tags = tags + ["manual", "local", "no-sandbox", "requires-network"],
        env_inherit = ["DISPLAY", "HOME", "WAYLAND_DISPLAY", "XAUTHORITY", "XDG_RUNTIME_DIR"],
    ) | kwargs))
