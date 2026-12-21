# How this mod's Java is written

Java 25, strict, and no preview features. `bazel test //mod/...` checks everything here that a tool can
check, and fails on any warning.

## Checked by the build

- **Formatting** by google-java-format. To fix it: `bazel run //mod/tools:google_java_format -- --replace FILES`
- **All of javac's warnings**, as errors.
- **Error Prone**, with the extra checks listed in [java.bzl](java.bzl), as errors.
- **NullAway.** Every package is `@NullMarked`. Our own code gives and takes `Optional`, never null. The
  game's own nulls are turned into that, or into a sealed type, where they come in.
- **Layers.** `format`, `threads` and `upload` are built without Minecraft or Fabric on the class path,
  so they can't use them.
- A `@SuppressWarnings` needs a comment that says why.

## Checked by people

- Data is a **record** that can't be changed, and its compact constructor refuses what makes no sense.
- A choice between things is a **sealed interface** with records. Switch over it without a `default`, so
  that adding one fails the build wherever it is forgotten.
- **Failures that are expected are values**: `Answer`, `Link`, `Standing`. Exceptions are for bugs and
  for the disk.
- Each piece of state that changes has **one owner**, which is one thread:
  - the game thread decides what to copy, and copies it (`Capture`, `Snapshot`);
  - the scanner turns copies into chunks for the map (`Scanner`);
  - the courier owns the settings, the files and the talking to the server (`Courier`).

  They hand each other finished, unchangeable values through short queues that can fill up. Nobody else
  gets to see their state; a `Status` is published instead.
- **Slow work starts with `OffGameThread.check()`**: scanning, packing, the disk, the network. The tests
  in the game switch that assert on, and it fails if it ever finds itself on the game thread.
- The game thread has a **budget** in each tick, and what doesn't fit waits as a position, not as data.
- **New arrays every time.** No pools, no reuse, no thread-locals. An array is filled by one thread,
  handed over once, and never written again.
- Primitive arrays and plain loops are for the scans, which look at every block. Elsewhere, whatever
  reads best.
- Files are written beside the old one and then renamed, with a checksum. A damaged one is skipped.
- **Package-private** unless another package needs it. No singletons: only the entry point, because
  the mixins can't be handed anything.
- Comments say why. The code says what.

## Tests

| | |
| --- | --- |
| `bazel test //mod/...` | the format, the queue, uploads against a pretend server, the cave search, the colour table; and a run with four threads, random delays and sudden deaths in the middle of every step |
| `bazel test //mod/gametests:basics_on_newest` | the real game, joined to a real server. Needs a screen. The other scenarios are in [gametests/BUILD.bazel](gametests/BUILD.bazel) |
