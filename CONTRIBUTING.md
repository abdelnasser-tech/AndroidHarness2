# Contributing to AndroidHarness 2

Thanks for helping make AndroidHarness 2 better. Bug fixes, tests, UI improvements, and clearer documentation are all welcome. You don't need to know the whole app to make a useful change.

## Before you start

For a small fix, feel free to open a pull request. For a bigger feature or a change to how the agent behaves, open an issue first so we can talk through the approach before you spend time building it.

If you're reporting a bug, tell us what you tried, what you expected, and what happened instead. Your Android version, app version, and steps to reproduce help a lot. Screenshots or logs are useful too, but please remove tokens, private file paths, and other personal data before sharing them.

## Build and test

You'll need JDK 17 or newer (CI uses JDK 21) and the Android SDK with platform 37. The pinned NDK 27.2.12479018 builds the native local-model code; without that exact NDK the build configures without native code and the APK has no on-device model runtime. The app is a Kotlin and Jetpack Compose project with a single `app` module in the default distribution (the Play distribution adds a `:local_gpu` dynamic feature), arm64-v8a only, Android 8.0+ (minSdk 26).

```bash
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

Tests live under `app/src/test` and device tests under `app/src/androidTest`. If your change needs a real device to verify, say what you tested and what you couldn't test. GitHub Actions runs the unit tests and builds the debug APK on pull requests and nightly; the signed release APK and GPU runtime packages are built by manually dispatched workflows.

## Dependency updates

Direct dependency versions live in `gradle/libs.versions.toml` — add new
dependencies there, not as inline coordinates in a module build file. The
Gradle wrapper distribution is pinned by `distributionSha256Sum` in
`gradle/wrapper/gradle-wrapper.properties`. Repositories are declared only
in `settings.gradle.kts` (`FAIL_ON_PROJECT_REPOS`); JitPack stays scoped to
the libsu group, and the libsu artifacts are strictly pinned in
`app/build.gradle.kts` so no transitive request can move them off the
reviewed tag.

Dependency locking and checksum verification are **not active yet**: no
`gradle.lockfile` or `gradle/verification-metadata.xml` is committed, and
enabling `lockAllConfigurations()` before those generated files land would
fail every build for missing lock state. Generate them where a full Gradle
resolution exists — dispatch the **Dependency pins (generate)** workflow
(`.github/workflows/dependency-pins.yml`), download its `dependency-pins-<commit-sha>`
artifact, and review the diff before committing. The equivalent local
commands (JDK 21, Android SDK, pinned NDK) are:

```bash
./gradlew -Pah2.generatingDependencyPins=true -I .github/scripts/dependency-locking.init.gradle \
    :app:dependencies --write-locks --dependency-verification off
./gradlew -Pah2.generatingDependencyPins=true -I .github/scripts/dependency-locking.init.gradle \
    -Pdistribution=play :app:dependencies :local_gpu:dependencies \
    --write-locks --dependency-verification off
./gradlew -Pah2.generatingDependencyPins=true --write-verification-metadata sha256 \
    -I .github/scripts/unsigned-release.init.gradle \
    :app:assembleDebug :app:assembleUnsignedRelease :app:testDebugUnitTest
./gradlew -Pah2.generatingDependencyPins=true --write-verification-metadata sha256 \
    -Pah2.ciTestAbi=x86_64 :app:assembleDebugAndroidTest
./gradlew -Pah2.generatingDependencyPins=true -Pdistribution=play -PallowDebugSignedRelease \
    --write-verification-metadata sha256 \
    -I .github/scripts/unsigned-release.init.gradle \
    :app:assembleUnsignedRelease :local_gpu:assembleRelease
```

(Every command carries `-Pah2.generatingDependencyPins=true`:
generation passes through partial pin states — lockfiles written
before the verification metadata exists — which the root build
gate otherwise rejects at configuration time; the property also
keeps regeneration from resolving against the old committed pins.
Never pass it outside pin generation. The lockfile tasks are
project-qualified because unqualified `dependencies` runs only on the root project, which has no project
dependencies to lock; `--dependency-verification off` keeps
regeneration after activation from failing against the old
committed metadata before it is rewritten. Each distribution has
its own app lockfile — `gradle.lockfile` for github,
`gradle-play.lockfile` for play, selected by both the init script
and the root build gate — because the play graph adds
feature-delivery and lock entries must match the resolved graph.
`:app:assembleRelease` is deliberately not used: it fails without the
production keystore by design; `assembleUnsignedRelease` resolves the
identical release graph. The play command still needs
`-PallowDebugSignedRelease`: `:local_gpu:assembleRelease` puts the bare
name `assembleRelease` in the task list, which trips the app module's
missing-keystore signing gate at configuration time even though `:app`
only runs `assembleUnsignedRelease` (workflow run 51609617724); the
property only lets configuration proceed, and the generated APKs are
discarded. The androidTest step is separate because
device-smoke runs `connectedDebugAndroidTest` with
`-Pah2.ciTestAbi=x86_64`, and that property refuses release packaging
in the same invocation; an artifact generated before that step existed
is stale — regenerate it, never commit it.) In the generated diff, new artifacts and version
bumps are expected; a changed checksum for an artifact whose version did
not change is a red flag — stop and investigate before committing.

Activation is already wired in the root `build.gradle.kts`, gated
all-or-nothing on the four pin files (`app/gradle.lockfile`,
`app/gradle-play.lockfile`, `local_gpu/gradle-play.lockfile`,
`gradle/verification-metadata.xml`): none present keeps locking off, all
four present turns `lockAllConfigurations()` on for every project in
`LockMode.STRICT` (a locked configuration with no lock state fails
instead of resolving unlocked; note the opt-in `cardBenchmark`
build type is not in the generated lock state, so that local-only
build needs a regeneration that includes it) (and
Gradle activates checksum verification from the metadata file itself),
and a partial set fails configuration naming the missing files. So the
integrator steps to activate are exactly:

1. Dispatch **Dependency pins (generate)** on the target commit; wait
   for its libsu check step (libsu core and service must appear in
   both app lockfiles and in `gradle/verification-metadata.xml`, and
   feature-delivery must be in the play lockfile only).
2. Download the `dependency-pins-<commit-sha>` artifact for that
   exact commit (never an older run's artifact, and never a
   `dependency-pins-failed-<commit-sha>` diagnostics artifact from a
   red run — that one exists only so a failed generation/check step
   is inspectable); review the diff as above,
   especially the JitPack libsu entries. Never hand-edit the files.
3. Commit all four files together, in one commit, with no other
   dependency change. Check `git status` shows exactly those four
   new files and each is non-empty (an empty pin file counts as
   missing and fails configuration as a partial set). Rollback, if
   ever needed, is deleting all four together in one commit —
   deleting some of them trips the same partial-set failure. Do not delete
   `.github/scripts/dependency-locking.init.gradle` in that commit —
   the workflow still references it (it is harmless once locking is
   active; removing it means updating the workflow in the same commit).
4. Let CI prove it: the PR build (assembleDebug + unit tests) and the
   release workflow (assembleUnsignedRelease) must pass with the pins
   committed, and dispatch **Device smoke tests (emulator)** once —
   it is the only workflow resolving the androidTest graph, so it is
   the only proof those checksums landed. No workflow assembles the
   play distribution, so the play lockfile is exercised only by the
   pins workflow's own play steps; treat a play build as unproven
   until one actually runs with the pins committed. A missing-lock-state or checksum failure means the
   generation did not cover a configuration CI resolves — regenerate
   with that task added to the workflow, do not weaken the pins.
5. From then on, regenerate and commit the pins with every version
   change, and update the "not active yet" wording above and in
   `DependencyPinsTest` in the activation commit. When
upgrading the Gradle wrapper itself, update `distributionSha256Sum` from
the official
`https://services.gradle.org/distributions/gradle-<version>-bin.zip.sha256`
(or `./gradlew wrapper --gradle-distribution-sha256-sum <sum>`).

## Translations

You don't need to write code to help with translations. The app's text is translated on POEditor:

**https://poeditor.com/join/project/ZPbHNa9WWc**

Join the project, pick a language, and translate as much or as little as you like. A few phrases are genuinely useful; you don't have to finish a whole language.

- English, in `app/src/main/res/values/`, is the source of truth. Missing translations fall back to English at runtime.
- Existing translations live in `app/src/main/res/values-<locale>/`, for example `values-zh-rCN` for Simplified Chinese.
- English strings are split across many files in `app/src/main/res/values/` (for example `strings.xml`, `ui_extra_strings.xml`, `workspace_project_strings.xml`); each locale mirrors the same file names. Add a new string to every locale file too (English text is acceptable as a placeholder) so locales stay in step.
- Keep placeholders such as `%1$s` and `%d` exactly as they are, and keep XML escaping (for example `\'`). Changing them breaks formatted text.
- Community translations are reviewed before they ship in a release.
- To see your work in the app, open **Settings → Language → App language** and choose the language; the system language is also honored.

New languages are welcome. If yours isn't in the in-app picker yet, translate it on POEditor and mention it in your pull request or issue so it gets added.

## Pull requests

Keep the change focused and explain why it matters. If it fixes an issue, link it. Add or update tests when you change behavior. For visible UI changes, a screenshot helps reviewers see the difference.

Please don't commit API keys, signing keys, `local.properties`, or personal workspace data. Before opening the pull request, check the diff for anything you didn't mean to include.

Be decent to other people here. Taking part in this project means following the [Code of Conduct](CODE_OF_CONDUCT.md).

The project is MIT licensed; see the LICENSE file.
