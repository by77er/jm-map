"""The rules for this mod's Java, applied to all of it. See STYLE.md."""

load("@rules_java//java:java_library.bzl", "java_library")
load("@rules_java//java:java_test.bzl", "java_test")

JAVACOPTS = [
    # "processing" and "classfile" are about other people's jars, not this code.
    "-Xlint:all,-processing,-classfile",
    "-Werror",
    # The game's thread check is an assert, and asserts have no other use here.
    "-Xep:NullAway:ERROR",
    "-XepOpt:NullAway:OnlyNullMarked=true",
    "-XepOpt:NullAway:JSpecifyMode=true",
] + ["-Xep:%s:ERROR" % check for check in [
    "BadImport",
    "CanIgnoreReturnValueSuggester",
    "CatchAndPrintStackTrace",
    "ClassCanBeStatic",
    "DefaultCharset",
    "EmptyCatch",
    "EqualsGetClass",
    "FieldCanBeFinal",
    "FutureReturnValueIgnored",
    "InconsistentCapitalization",
    "IntLongMath",
    "InterruptedExceptionSwallowed",
    "MissingCasesInEnumSwitch",
    "MissingDefault",
    "MissingOverride",
    "MixedMutabilityReturnType",
    "MutableConstantField",
    "NarrowCalculation",
    "NonAtomicVolatileUpdate",
    "NonFinalStaticField",
    "OperatorPrecedence",
    "PatternMatchingInstanceof",
    "RemoveUnusedImports",
    "StatementSwitchToExpressionSwitch",
    "StaticAssignmentInConstructor",
    "SynchronizeOnNonFinalField",
    "ThreadLocalUsage",
    "UnnecessaryLambda",
    "UnnecessaryParentheses",
    "UnusedException",
    "UnusedMethod",
    "UnusedNestedClass",
    "UnusedVariable",
    "Varifier",
    "WaitNotInLoop",
]]

PLUGINS = ["//mod/tools:nullaway"]

STRICT = dict(
    javacopts = JAVACOPTS,
    plugins = PLUGINS,
)

def strict_java_library(name, deps = [], **kwargs):
    java_library(name = name, deps = deps + ["@jspecify//jar"], **(STRICT | kwargs))

def junit_test(name, srcs, deps, size = "small", data = [], jvm_flags = [], **kwargs):
    """Runs every JUnit test in srcs."""
    code = name + "_code"
    strict_java_library(
        name = code,
        testonly = True,
        srcs = srcs,
        deps = deps + ["@junit//jar"],
    )
    java_test(
        name = name,
        size = size,
        args = [
            "execute",
            "--scan-classpath=$(rootpath :lib%s.jar)" % code,
            "--include-classname=.*",
            "--fail-if-no-tests",
            "--disable-banner",
            "--details=tree",
        ],
        data = [":lib%s.jar" % code] + data,
        jvm_flags = ["-ea"] + jvm_flags,
        main_class = "org.junit.platform.console.ConsoleLauncher",
        runtime_deps = [code],
        use_testrunner = False,
        **kwargs
    )

def _formatted_impl(ctx):
    done = ctx.actions.declare_file(ctx.label.name + ".ok")
    ctx.actions.run_shell(
        command = """
            wrong=$("$1" --dry-run --set-exit-if-changed "${@:3}") && touch "$2" && exit
            echo "Not formatted: $wrong" >&2
            echo "Fix it with: bazel run //mod/tools:google_java_format -- --replace FILES" >&2
            exit 1
        """,
        arguments = [ctx.executable._format.path, done.path] + [f.path for f in ctx.files.srcs],
        inputs = ctx.files.srcs,
        tools = [ctx.attr._format[DefaultInfo].files_to_run],
        outputs = [done],
        mnemonic = "JavaFormatCheck",
        progress_message = "Checking Java format of %{label}",
    )
    return [DefaultInfo(files = depset([done]))]

formatted = rule(
    implementation = _formatted_impl,
    doc = "Fails the build if a file isn't formatted the way google-java-format does it.",
    attrs = {
        "srcs": attr.label_list(allow_files = [".java"]),
        "_format": attr.label(default = "//mod/tools:google_java_format", executable = True, cfg = "exec"),
    },
)
