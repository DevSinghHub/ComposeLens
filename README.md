# Compose Perf Companion

Right-click inside any `@Composable` function and run **Analyze Composable Performance** to get
a markdown report covering this composable and everything it calls — ready to paste into a PR.

This is **Phase 1** of the build plan: static analysis only, no AI, no runtime capture yet.
See "Roadmap" below for what's next.

## What it checks today

| Check | Severity | What it flags |
|---|---|---|
| `UNSTABLE_PARAMETER` | Medium | Raw `List`/`Map`/`Set`/`Array` parameters Compose can't prove are stable |
| `MISSING_LIST_KEY` | High | `items(...)` / `itemsIndexed(...)` calls with no `key =` |
| `UNMEMOIZED_COMPUTATION` | Medium | Sorting/filtering/mapping/regex/JSON-decode calls not wrapped in `remember`/`derivedStateOf` |
| `SIDE_EFFECT_OUTSIDE_HANDLER` | High | Calls that look like API/repository access, made directly during composition |

All four are **syntactic heuristics** over the PSI tree, not type-resolved checks — see the
"Known limitations" note in each check's KDoc. That's a deliberate tradeoff for Phase 1: no
dependency on the Kotlin Analysis API, so it's robust across IDE/Kotlin-plugin versions while
we get the pipeline working end to end.

## Running it

This needs to be opened in **IntelliJ IDEA Community Edition** (free, separate download from
Android Studio) with the bundled **Plugin DevKit** enabled — that's what gives you the Gradle
"Run Plugin" task. Android Studio itself doesn't ship Plugin DevKit, so plugin development
happens here; the *built* plugin can later be installed into Android Studio from disk.

1. Open this folder as a project in IntelliJ IDEA Community.
2. Let Gradle sync (first sync downloads the IntelliJ Platform SDK — can take a few minutes).
3. **Before first build**, open `build.gradle.kts` and update the `intellijIdea("...")` version
   to match either:
   - the IntelliJ Platform build your Android Studio is built on (Android Studio → Help → About
     shows something like `Build #AI-XXX.XXXXX`, strip the prefix), or
   - a current IntelliJ IDEA Community version, if you're just iterating here.
4. Run the **Run Plugin** configuration (`.run/Run Plugin.run.xml`, or `./gradlew runIde`).
   This launches a second, sandboxed IDE instance with the plugin installed.
5. In that sandbox instance, open or create a Kotlin file — the easiest is to copy
   `src/test/testData/sample/DemoScreen.kt` into a scratch file (`Tools → New Scratch File` →
   Kotlin) inside the sandbox project.
6. Place your caret inside `DemoShowRow`, right-click → **Analyze Composable Performance**.
   You should get a report with all four checks firing.

## Recomposition risk score (static estimate)

**Analyze Composable Performance** now also outputs a risk-ranked table, computed purely from
this same scan's findings — no device, no running app required. Each composable's own findings
get weighted (High = 3, Medium = 1) and summed into a score, then everything is ranked High →
Minimal so you can see at a glance which composables in the tree carry the most risk factors.

**This is explicitly a heuristic, not a measurement.** It cannot tell you how many times
anything actually recomposes — only a real device run via Inject Recomposition Tracking
produces an actual count. The report says this out loud too, so it can't get mistaken for
measured data if it ends up in a PR or a slide.

Scoring is computed per actual PSI function, not by grouping findings by name afterward —
two composables can share a name (overloads, or same name in different files), and a
name-based grouping would silently merge their scores together. Worth knowing if you extend
`RecompositionRiskScorer`.

## Instrumentation: getting real recomposition counts

This is separate from **Analyze Composable Performance** — it doesn't read data, it temporarily
*writes* `SideEffect` log counters into your source so you can capture real recomposition
counts from a running app. Right-click → **Compose Perf Companion** submenu:

1. **Inject Recomposition Tracking** — walks the same reachable-composable set as the analyzer,
   computes and stashes a static report from it (for the combined report later), snapshots every
   touched file's original text in memory, then inserts
   `SideEffect { android.util.Log.d("RECOMP_<name>_<hash>", "recomposed") }` as the first
   statement of each composable's body, adding the `SideEffect` import if needed. A dialog lists
   every tag it created.

   **Per-repository git handling.** Touched composables can span more than one git repository
   (e.g. a shared design-system module checked out separately from the app) — each file's git
   root is detected independently rather than assuming the whole project is one repo. For each
   *distinct* repo with uncommitted changes to tracked files, you're asked once (listing every
   affected repo) whether to use the checkpoint flow there: your pending changes get committed as
   a checkpoint (hooks skipped — it's an internal safety snapshot, not a real commit), then
   instrumentation lands as its own separate commit on top, scoped to that repo. A repo that's
   already clean gets no commits at all — that path is untouched. Files outside any git repo are
   still instrumented and still revert correctly from the in-memory snapshot; they just don't get
   the checkpoint-commit safety net, and the dialog tells you if that happened.

2. **Start Performance Capture** — auto-detects `adb` (via `ANDROID_HOME`/`ANDROID_SDK_ROOT`,
   the common macOS SDK path, or PATH). If multiple devices/emulators are connected, asks which
   one to use. Clears logcat on the selected device, then shows a dialog with build requirements:
   - **All builds (debug, profile, release):** the plugin injects `SideEffect { println("RECOMP_...") }`.
     `println` routes to `logcat` as `I/System.out: RECOMP_...` and is a standard JVM call — ProGuard
     and R8 never strip it, regardless of your minification config. No ProGuard rules needed, no build
     variant restrictions.
3. **Run your app yourself** and perform the journey you want to measure. The plugin doesn't
   drive the build or install — your project's Gradle/flavor setup stays entirely yours.
4. **Stop Capture & Show Report** — dumps logcat, counts occurrences per `RECOMP_` tag, and opens
   a **combined report** with three parts:
   - **Key takeaways** — auto-lists "hidden hotspots" (high measured count, zero static findings
     of their own — invisible to static analysis alone) and "confirmed hotspots" (high count
     *with* findings that plausibly explain it).
   - **Suggested fixes** — for every composable worth a look (has its own findings, or a notable
     measured count), the specific finding + fix for composables that have findings, or a
     generic "likely culprit" checklist (missing list keys, unstable params passed down,
     un-remembered lambdas, over-broad state reads) for hidden hotspots — plus, if there's a
     `MISSING_LIST_KEY`/`UNSTABLE_PARAMETER` finding elsewhere in the same tree, it's listed as a
     *possible, unconfirmed* related cause rather than stated as the answer (this report doesn't
     trace call-graph edges yet, so it won't claim a causal link it didn't verify).
   - **Full breakdown** — the complete ranked table, for reference.
5. **Revert Recomposition Tracking** — restores every touched file from the in-memory snapshot
   (this is the actual content-restore mechanism regardless of which repos used the checkpoint
   flow). Then, per repo that used the checkpoint flow: unwinds both commits via
   `git reset --soft`, **but only if nothing else was committed in that repo in the meantime** —
   if you committed real work there during the capture window, that repo's unwind is skipped
   automatically rather than risk destroying it, and you're told to drop the instrumentation
   commit manually instead. Repos that were already clean just get a plain `git status` check,
   same as before. In the happy path across all repos, this means everything ends up looking
   exactly as it did before you ran Inject — no new commits anywhere, pending changes back to
   uncommitted.

You can repeat steps 2–4 multiple times against the same instrumentation (e.g. comparing two
different journeys) before reverting — Start Capture just clears logcat again each time.

If the IDE crashes mid-instrumentation, the in-memory snapshot is gone — but for any repo that
used the checkpoint flow, its checkpoint and instrumentation commits are sitting safely in that
repo's `git log` either way (a durability upgrade over pure in-memory state: a crash can't lose
committed work). Recovery is `git log` in the affected repo to find the commits, then
`git reset --soft <preCheckpointSha>` yourself, or `git checkout -- .` for repos that didn't use
the checkpoint flow.

## Known limitations

- **Heuristic checks, not resolved.** The four checks themselves still match on text/name
  patterns (e.g. a function literally named `filter`, a type literally starting with `List<`).
  Expect occasional false positives; treat findings as "worth a second look," not an automatic
  verdict.
- **`SIDE_EFFECT_OUTSIDE_HANDLER` matches the call name, not the receiver.** `UserRepository().getUser()`
  gets flagged because the matched text is `UserRepository`. A correctly-injected
  `userRepository.getUser()` or `viewModel.loadUser()` won't be flagged — which is often the
  right call (that's normal MVVM), but means this check can't catch a leaky abstraction with an
  innocuous-looking name.
- **The combined report flags hidden hotspots but can't trace them to a specific cause.** It can
  tell you a composable recomposes a lot with no static findings of its own, and it can point at
  *candidate* findings elsewhere in the tree, but it can't yet confirm which upstream composable
  is the actual cause — that needs call-graph edge tracking, which isn't built.
- **Capture doesn't auto-launch the app.** Start Performance Capture builds, installs, and
  clears logcat, but you still tap the app icon (or hit Run in Android Studio separately)
  yourself — auto-launching the right activity reliably across arbitrary manifest/flavor setups
  was judged not worth the fragility for v1.
- **No overdraw capture yet.** Recomposition counts are wired in; overdraw screenshot + color-bucket
  scoring is still on the roadmap.
- **Checkpoint flow assumes nothing else touches tracked files in that repo during the brief
  inject window** (e.g. another process modifying a tracked config file between the checkpoint
  and instrumentation commits). Low-probability in normal single-developer use; not specifically
  guarded against.
- **Instrumentation snapshot is session-only, in memory** — the actual content-restore mechanism,
  regardless of which repos used the checkpoint flow. Restart the IDE mid-instrumentation and you
  lose that bookkeeping; any repo's git commits (if the checkpoint flow ran there) are the
  durable fallback.
- **Soft cap at 150 composables per scan**, as a safety valve against pathologically deep/wide
  call trees. The report flags it with `wasTruncated` if you hit it.

## Roadmap

1. ✅ Foundation — plugin skeleton, composable picker, static checks, markdown report
2. ✅ Cross-file resolution — the call graph now follows real PSI references across the whole
   project (any module, any file), not just same-file name matching
3. ✅ Instrumentation — safe auto-inject/auto-revert of `SideEffect` recomposition counters,
   with a checkpoint-commit flow for dirty trees (no manual stash required) and snapshot-based
   revert with git verification
4. ✅ Static risk score — no-device-needed heuristic ranking, computed from the same findings
5. ✅ Runtime capture (recomposition) — Start/Stop Performance Capture drives the Gradle
   build/install, auto-detects adb, clears + dumps + counts logcat tags automatically
6. ✅ Combined report — static findings + measured counts cross-referenced in one report, with
   automatic "hidden hotspot" / "confirmed hotspot" takeaways
7. Overdraw screenshot capture + color-bucket scoring — not yet started
8. AI layer — pluggable suggestion provider (OpenAI/Anthropic/Gemini/local), `PasswordSafe`-backed
   key storage, findings-only payload (no raw source sent unless explicitly opted in)
9. Marketplace polish — packaging, licensing, configurable rule set, docs

## Extending checks

Add a new check by implementing `PerfCheck` in `checks/` and registering the instance in
`ComposablePerfAnalyzer.checks`. Nothing else needs to change — the action, the report
generator, and the call-graph walk are all check-agnostic.
# ComposeLens
