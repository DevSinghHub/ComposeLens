# ComposeLens

**Find Jetpack Compose performance problems and back them up with real device data, without leaving Android Studio.** Built for Android TV and mobile.

[Get it on the JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32546-composelens)

<!-- Add a screenshot of a finished report, then uncomment the next line:
![ComposeLens report](docs/report.png)
-->

Right-click inside any `@Composable` and ComposeLens gives you the full picture of its performance risk:

- **Static analysis** across the whole call tree
- **Live recomposition counts** from a real device
- **GPU overdraw measurement** with screenshots
- **One shareable HTML/PDF report** to attach to your pull request

It works on physical set-top boxes and TVs, where Layout Inspector can't attach over adb.

## What it does

### Static analysis: the whole call tree, not just the function you click

The analyzer walks the real call graph from your caret, follows references across files and modules, and runs five independent checks on every composable it reaches.

| Check | What it flags |
| --- | --- |
| **Unstable parameters** | Raw `List`, `Map`, `Set`, and `Array` parameters that stop Compose from skipping recomposition. Suggests `ImmutableList` or `@Stable` wrappers, and skips parameters already using `kotlinx.collections.immutable` types. |
| **Missing list keys** | `items()` and `itemsIndexed()` without `key = { }`, which makes Compose recompose every item on any list change. |
| **Unmemoized computation** | `Regex()`, `filter()`, `sortedBy()`, `map()`, and `groupBy()` running unwrapped in a composable body, so they re-run on every recomposition. Trivial literal chains like `listOf(1, 2, 3).map { }` are not flagged. |
| **Inline data-layer construction** | `UserRepository().getUser()` creates a new object on every recomposition. Only constructor-then-chain patterns are flagged, never stored references like `viewModel.load()`. |
| **GPU overdraw risk** | Chained `.background().background()`, `background()` mixed with `drawBehind { }` on one element, and backgrounds inside lazy-list item scopes. |

### Risk scoring

Every composable gets a weighted score (HIGH finding = 3 points, MEDIUM = 1) and the tree is ranked, so you know where to start. This is a static estimate. It is not a measurement. Only a real device run gives actual recomposition counts.

### Runtime overdraw capture

ComposeLens turns on Android's GPU overdraw visualization, takes a screenshot with `adb exec-out screencap`, and scores every pixel by overdraw depth:

| Color | Meaning |
| --- | --- |
| True color | 1x draw, no overdraw |
| Blue | 2x, acceptable |
| Green | 3x, investigate |
| Light red | 4x, problematic |
| Dark red | 5x or more, fix urgently |

You get a weighted overdraw score and the pixel breakdown, cross-referenced with the static overdraw findings for the same composable. Overdraw visualization is always switched off after the capture, so the device is never left in debug mode.

### Live recomposition counting

ComposeLens adds `SideEffect { println("RECOMP_...") }` to every composable in the call tree, commits your pending changes as a git checkpoint so everything is reversible, runs the app on a device, then reads logcat and counts recompositions per composable. Results are matched against the static findings:

- **Confirmed hotspot:** high count and static findings. Fix these first.
- **Hidden hotspot:** high count but no static findings, for example state read in a parent scope.

Git safety: per-repo checkpoint commits with hooks skipped, multi-repo support, and rollback if any repo's checkpoint fails.

## Menu actions

All actions live under **ComposeLens** in the editor right-click menu. Put your caret inside a `@Composable` body first.

| Action | What it does |
| --- | --- |
| **Analyze Composable Performance** | Runs all five checks across the call tree, opens an inline report with check, severity, file, line, and a fix suggestion, plus the risk ranking. Scans are capped at 150 composables. Run this first on any new screen or before a PR. |
| **Analyze Overdraw Risks** | Runs only the three overdraw checks and opens a dedicated report. Use it after jank reports on TV or when auditing list-heavy screens. |
| **Capture Overdraw Screenshot** | Two steps. Run it once to detect `adb`, pick a device, and enable overdraw visualization. Open the screen you want to measure, then run it again to take the screenshot, score it, switch visualization off, and open a report with the annotated screenshot, pixel breakdown, GPU layer data, and matching static findings. |
| **Inject Recomposition Tracking** | Adds the counters to every composable in the tree after a git checkpoint. |
| **Start Performance Capture** | Clears logcat, optionally runs a Gradle install task (`installDebug` or custom), and remembers the device for later steps. |
| **Stop Capture & Show Report** | Reads logcat, counts `RECOMP_*` tags per composable, and opens a combined report with confirmed and hidden hotspots. |
| **Revert Recomposition Tracking** | Removes all counters and restores your files, using in-memory snapshots and a git soft-reset to the pre-inject commit, so it still works after an IDE crash. Always revert before committing. |
| **Generate PR Report (HTML/PDF)** | Builds one self-contained HTML report: findings table, risk ranking, top-15 recomposition chart, overdraw screenshots with pixel breakdowns, and the full findings list with file paths and line numbers. It opens in your browser. Press `Cmd+P` or `Ctrl+P` and choose **Save as PDF** to attach it to a pull request. |
| **Manage Reports** | Lists every report cached in the session. Remove any you don't want in the final PDF, such as a capture taken on the wrong screen. Source files and git history are never touched. |

## Typical workflow

1. Open the file with the screen-level composable and put your caret inside it.
2. **Analyze Composable Performance** and review the findings.
3. **Inject Recomposition Tracking**, then **Start Performance Capture**.
4. Use the screen on the device: scroll, interact, trigger the states you care about.
5. **Stop Capture & Show Report** to see recomposition counts.
6. **Capture Overdraw Screenshot** on the screens you want to check.
7. **Revert Recomposition Tracking** to restore your source.
8. **Manage Reports** to prune anything irrelevant, then **Generate PR Report** and save it as a PDF for your pull request.

## Install

1. In Android Studio, open **Settings → Plugins → Marketplace**.
2. Search for **ComposeLens**, click **Install**, and restart the IDE.

### Requirements

- Android Studio Hedgehog (2023.1) or newer, or IntelliJ IDEA with the Kotlin plugin
- For runtime features: `adb` on your PATH or `ANDROID_HOME` set
- For recomposition tracking: the project must be in a git repository

## Known limitations

- The static checks are heuristics based on syntax and name patterns, not full type resolution. Expect occasional false positives and treat findings as "worth a second look."
- The scan stops at library boundaries and is capped at 150 composables. The report tells you if the cap was hit.
- A hidden hotspot can't yet be traced to a specific cause, because call-graph edges aren't tracked. The report points at candidates and doesn't claim a link it can't verify.
- The recomposition instrumentation snapshot lives in memory. After an IDE crash, the git checkpoint commits are the fallback: run **Revert Recomposition Tracking** again, or `git reset --soft <preCheckpointSha>` in the affected repo.

## Build from source

You need **IntelliJ IDEA Community Edition** with the bundled **Plugin DevKit**. Android Studio doesn't ship Plugin DevKit, so plugin development happens in IntelliJ and the built plugin can then be installed into Android Studio.

1. Open this folder in IntelliJ IDEA Community and let Gradle sync.
2. In `build.gradle.kts`, set the `intellijIdea("...")` version to match your Android Studio build (**Help → About**) or a current IDEA Community version.
3. Run the **Run Plugin** configuration, or `./gradlew runIde`, to launch a sandboxed IDE with the plugin installed.
4. Open `src/test/testData/sample/DemoScreen.kt` in the sandbox, put the caret inside `DemoShowRow`, and run **Analyze Composable Performance**.

## License

Apache-2.0. See [LICENSE](LICENSE).
