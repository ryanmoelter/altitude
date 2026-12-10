# Altitude

A code visualization tool for high-level reviews. Altitude reads a Kotlin project, works out how values flow through it, and exports that as data a viewer can draw: the whole house blueprint instead of each brick.

It is deterministic. No AI model is anywhere in the pipeline, so the same code always gives the same output, and the output can be used to check what an agent claims about a change.

Altitude is early and exploratory. Today it is a Kotlin analyzer built on the Kotlin Analysis API, a solver, a JSON export and a prototype web viewer. It started inside [Plume](https://github.com/ryanmoelter/plume) and moved here on its own.

## Building

Altitude needs JDK 21. Gradle runs through the wrapper.

```
./gradlew build
```

The extractor depends on Kotlin Analysis API and IntelliJ Platform artifacts that are published only to JetBrains' repositories (`packages.jetbrains.team` and `www.jetbrains.com/intellij-repository`), so a build needs to reach those hosts as well as Maven Central and the Gradle Plugin Portal.

The modules:

- `manifest/`: the compilation manifest schema.
- `solver/`: the fact store, the solver, the library models and the export.
- `extractor/`: the Analysis API session that writes facts, and the `extractor` command.
- `gradle/altitude.init.gradle`: the init script that exports a manifest from a target build.
- `models/`: what library calls do with their arguments, as YAML.
- `prototypes/stack/`: the stacked-layers viewer prototype.

## Trying it on Magellan X

[Magellan X](https://github.com/ryanmoelter/magellanx), an open-source Android navigation library, is the test target for now. CI runs the whole pipeline on it in the `magellanx` job. To do the same locally, with an Android SDK at `ANDROID_HOME`:

```
git clone https://github.com/ryanmoelter/magellanx ../magellanx
bin/altitude-manifest ../magellanx out/magellanx
./gradlew :extractor:installDist
extractor/build/install/extractor/bin/extractor facts --manifest out/magellanx/manifest.json --out out/magellanx/facts
extractor/build/install/extractor/bin/extractor export --facts out/magellanx/facts --out out/magellanx/export --target magellanx
```

`out/` is ignored by git.

## Compilation manifest

The extractor reads a JSON manifest that describes each Kotlin compilation of the target build: source files and roots (generated ones included), classpath, compiler options, compiler plugins and JDK. `manifest/` holds the schema (`Manifest.read(path)`), and `gradle/altitude.init.gradle` exports it without changing a file in the target repository.

```
bin/altitude-manifest <target-worktree> <out-dir> [gradle args...]
```

The wrapper picks the JDK from the target's `.sdkmanrc`, sets `ANDROID_HOME` for an Android build when it is unset, and runs:

```
./gradlew -I <altitude>/gradle/altitude.init.gradle altitudeManifest -Paltitude.out=<out-dir>
```

It writes `<out-dir>/manifest.json`. The output is byte-identical across runs of the same checkout.

- **Selection.** The script takes every compilation on a `jvm` target named `main`. For each `androidJvm` target it takes the first of these: the compilation named exactly `-Paltitude.androidVariant` (default `debug`); the longest compilation name the variant ends with (a suffix match: `stagingDebug` selects `debug` in a project without flavors); the compilation named `main`, as in an Android library of a multiplatform project. The script skips a project with none of them. One run therefore covers projects with and without product flavors. The script skips test, metadata and native compilations.
- **Report.** At the end the script prints how many Android projects matched exactly, by suffix match, by `main`, or not at all. It lists up to 20 projects with no match and their compilation names. If more projects have no match than were selected, it warns and names the most common compilation names among them; pass one as `-Paltitude.androidVariant`. The run still succeeds.
- **Explicit list.** `-Paltitude.compileTasks=:app:compileDebugKotlin,:compileKotlin` replaces the rule with an explicit list, and fails on a name that matches no compilation.
- **What runs.** The export depends on what each selected compile task depends on, minus Kotlin compile tasks of the same project: KSP, Apollo, SQLDelight, BuildConfig and R generation, and the jars of other projects on the classpath. A project-to-project dependency therefore still compiles the producing project (`:app` compiles `:shared`).
- **Source sets.** `sourceSet` is the source set that declares the file's root. `fragment` is the K2 multiplatform fragment, which puts all platform source sets (`androidMain`, `androidDebug`) into the compilation's default one. A file no source set declares, such as AGP's `BuildConfig.java`, has no source set; its root is inferred from its `package` line.
- **Generated.** A path is generated when it lies under any project's build directory. A classpath entry under a build directory carries that project as `moduleRef`, including the compilation's own project (its `R.jar`, for instance).
- **Configuration cache.** Each project gets an `altitudeCompilations` task that writes a part file, and the root `altitudeManifest` merges them, because a task may only serialize file collections its own project owns.

## Facts, solver and trace

`extractor facts --manifest <manifest.json> --out <dir>` resolves the sources with the Analysis API and writes one sorted JSON Lines file per relation: declarations, calls, arguments and value-flow edges. It then runs the solver, which tracks function values to the calls that invoke them and resolves virtual calls by class hierarchy. `extractor trace` prints a call path between two declarations as text a reader can check against the source, and `trace --value` prints the path a value takes. `docs/facts.md` is the reference for the schema, the identifiers, the approximations and the trace format.

`resolve` and `facts` run the compiler plugins each compilation names, so declarations a plugin generates (a `serializer()`, Parcelize's `writeToParcel`) resolve. `--no-compiler-plugins` turns them off. The extractor leaves out the Compose and scripting plugins, which generate nothing a call resolves to. A build names serialization and Parcelize jars that are built for the relocated `kotlin-compiler-embeddable`. The extractor runs its own unrelocated build of the same plugin instead, at the extractor's Kotlin version, whatever version the build names.

Before the session opens, the extractor loads each plugin on its own and configures its FIR extensions. If a plugin fails there, the extractor skips it and the run goes on:

- The extractor prints one `compiler plugin skipped` line per jar: the jar, how many compilations name it, and the error class and message.
- `resolve-report.txt` repeats that line, and `meta.json` records the jar, the count and the error class.
- The compilations that name the plugin are analysed without it.
- Only a failure to load or register is skipped. A plugin that fails later, during analysis, still stops the run, and so does a VM error such as `OutOfMemoryError` while a plugin loads.

Library behavior comes from the models under `models/`: what `map`, `launch` or `MutableStateFlow.update` do with their arguments. `docs/models.md` is the reference.

Build the command with `./gradlew :extractor:installDist`; it lands in `extractor/build/install/extractor/bin/extractor`.

`bin/altitude-golden` regenerates the traces and branch trees under `golden/` from each target's manifest and diffs them. It skips a target whose manifest is absent. This repository is public, so the goldens of a private target stay out of it; keep them on a private branch or outside the checkout.

## Export

`extractor export --facts <dir> --out <dir> --target <name> [--golden golden/<target>]` writes `altitude.json`: containers, features, nodes placed in layers with roles and evidence, aggregated edges, cells, bundles, pattern vectors and the golden traces as node and edge references. A large export moves node detail into `altitude-nodes.json`. `altitude-members.json` holds the members inside each node and the edges between them, and `altitude-variables.json` the variables inside each member. `altitude-branches.json` holds branch trees: from every cell, boundary and golden trace end, every path `trace --value` would print to each boundary, cell, composable, entry point or library sink the value reaches, merged into one tree, with the sink terminals in `altitude-branch-sinks.json`. `extractor branches --facts <dir> (--from <value> | --to <value>) [--through-cells] [--clean] [--json]` prints the tree of any value `trace` can name. `docs/export.md` is the reference, and `viewer-smoke/` is a static page that loads it.

## Private targets

This repository is public. Never commit an export, a built `altitude-stack.html`, or goldens of a private project. Keep them outside the checkout or on a private remote.

## License

Altitude is licensed under the [Apache License, Version 2.0](LICENSE).
