package com.perfcompanion.actions

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.util.PsiTreeUtil
import com.perfcompanion.analysis.ComposablePerfAnalyzer
import com.perfcompanion.instrumentation.GitCheckpointManager
import com.perfcompanion.instrumentation.InstrumentationStateService
import com.perfcompanion.instrumentation.RecompositionTagGenerator
import com.perfcompanion.instrumentation.SideEffectInjector
import com.perfcompanion.util.lineNumber
import org.jetbrains.kotlin.psi.KtNamedFunction
import java.io.File

class InjectRecompositionTrackingAction : AnAction() {

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val editor  = e.getData(CommonDataKeys.EDITOR) ?: return
        val psiFile = e.getData(CommonDataKeys.PSI_FILE) ?: return
        val state   = project.service<InstrumentationStateService>()

        if (state.isInstrumented) {
            Messages.showWarningDialog(
                project,
                "Instrumentation is already active. Run 'Revert Recomposition Tracking' first.",
                "Already instrumented"
            )
            return
        }

        val elementAtCaret = psiFile.findElementAt(editor.caretModel.offset)
        val function = PsiTreeUtil.getParentOfType(elementAtCaret, KtNamedFunction::class.java)
        val isComposable = function?.annotationEntries?.any { it.shortName?.asString() == "Composable" } == true
        if (function == null || !isComposable) {
            Messages.showWarningDialog(project, "Place your caret inside a @Composable function first.", "No composable found")
            return
        }

        // Safety warning — shown on the EDT before the background task starts
        val confirmed = Messages.showYesNoDialog(
            project,
            "Compose Perf Companion is about to inject recomposition logs into your source files.\n\n" +
                "We will automatically stash all your uncommitted changes before adding the logs, " +
                "and restore them when you revert. However, as an extra safety net:\n\n" +
                "  • Please make sure any critical uncommitted work is already committed or\n" +
                "    stashed by you before proceeding.\n\n" +
                "We do our best to protect your changes, but we cannot be held responsible for " +
                "any work lost due to unexpected IDE crashes or git conflicts during this session.\n\n" +
                "Proceed?",
            "Back up your changes first",
            Messages.getQuestionIcon()
        )
        if (confirmed != Messages.YES) return

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Injecting recomposition tracking", false) {
            override fun run(indicator: ProgressIndicator) {
                indicator.text = "Finding composables to instrument"
                val composables = ApplicationManager.getApplication().runReadAction<List<KtNamedFunction>> {
                    ComposablePerfAnalyzer().findReachableComposables(function, project)
                }

                val touchedFiles = composables.mapNotNull { it.containingFile?.virtualFile }.distinct()

                // Every distinct git repo that has at least one touched file — includes both
                // iptv-home and airtel-unified-sdk (or any other composite SDK repos).
                val allTouchedRepos: List<File> = touchedFiles
                    .mapNotNull { GitCheckpointManager.findGitRoot(File(it.path)) }
                    .distinctBy { it.canonicalPath }

                // Auto-stash dirty changes in every touched repo BEFORE writing anything,
                // so the stash captures only the user's changes and the patch we generate
                // afterwards contains only our log additions.
                indicator.text = "Stashing your changes"
                val stashRefByRepo = mutableMapOf<File, String?>() // null = repo was clean

                for (repo in allTouchedRepos) {
                    val isDirty = git(repo, "diff", "--quiet") != 0 ||
                                  git(repo, "diff", "--cached", "--quiet") != 0

                    if (!isDirty) {
                        stashRefByRepo[repo] = null // clean — nothing to stash
                        continue
                    }

                    val stashExit = git(
                        repo, "stash", "push", "--include-untracked",
                        "-m", "compose-perf-companion: pre-instrumentation stash (auto)"
                    )
                    if (stashExit != 0) {
                        notifyOnEdt(project) {
                            Messages.showErrorDialog(
                                project,
                                "Could not auto-stash changes in '${repo.name}'. " +
                                    "Please stash or commit manually in that repo and try again.",
                                "Stash failed"
                            )
                        }
                        // Roll back any stashes already created in this run
                        stashRefByRepo.forEach { (r, ref) -> if (ref != null) git(r, "stash", "pop") }
                        return
                    }

                    val ref = gitOutput(repo, "stash", "list", "--format=%gd", "-1")?.trim()
                    stashRefByRepo[repo] = ref ?: "stash@{0}"
                }

                indicator.text = "Injecting SideEffect logs"
                ApplicationManager.getApplication().invokeAndWait {
                    performInjection(project, composables, allTouchedRepos, stashRefByRepo)
                }
            }
        })
    }

    private fun performInjection(
        project: Project,
        composables: List<KtNamedFunction>,
        allTouchedRepos: List<File>,
        stashRefByRepo: Map<File, String?>
    ) {
        val fdm          = FileDocumentManager.getInstance()
        val snapshots    = mutableMapOf<VirtualFile, String>()
        val instrumented = mutableListOf<InstrumentationStateService.InstrumentedFunction>()

        val rootName     = composables.firstOrNull()?.name ?: "unknown"
        val staticReport = ComposablePerfAnalyzer().buildReport(rootName, composables)

        WriteCommandAction.runWriteCommandAction(project) {
            composables.mapNotNull { it.containingFile?.virtualFile }.distinct().forEach { vf ->
                fdm.getDocument(vf)?.let { snapshots[vf] = it.text }
            }
            for (composable in composables) {
                val tag = RecompositionTagGenerator.tagFor(composable)
                SideEffectInjector.inject(composable, tag)
                instrumented += InstrumentationStateService.InstrumentedFunction(
                    name       = composable.name ?: "unknown",
                    logTag     = tag,
                    filePath   = composable.containingFile?.virtualFile?.path ?: "",
                    lineNumber = composable.lineNumber()
                )
            }
        }
        fdm.saveAllDocuments()

        // Generate recompositionLogs.patch per repo — git diff at this point contains only
        // our SideEffect additions since the user's changes are safely in the stash.
        val repoStates = mutableListOf<InstrumentationStateService.RepoGitState>()

        for (repo in allTouchedRepos) {
            val patchFile = File(repo, "recompositionLogs.patch")
            val diff      = gitOutput(repo, "diff") ?: ""
            if (diff.isNotBlank()) patchFile.writeText(diff)
            repoStates += InstrumentationStateService.RepoGitState(
                repoRoot  = repo.canonicalPath,
                stashRef  = stashRefByRepo[repo],
                patchPath = patchFile.absolutePath
            )
        }

        val state = project.service<InstrumentationStateService>()
        state.record(snapshots, instrumented)
        state.recordStaticReport(staticReport)
        state.recordGitState(repoStates)

        val tagList   = instrumented.joinToString("\n") { "  ${it.logTag}  ->  ${it.name}" }
        val repoNotes = repoStates.joinToString("\n") { rs ->
            val stashNote = if (rs.stashRef != null) "your changes stashed as ${rs.stashRef}" else "repo was clean"
            "  ${File(rs.repoRoot).name}: $stashNote"
        }

        Messages.showInfoMessage(
            project,
            "Injected recomposition logs into ${instrumented.size} composable(s) across ${snapshots.size} file(s):\n\n" +
                "$tagList\n\n" +
                "$repoNotes\n\n" +
                "Run 'Start Performance Capture' to build, install, and capture logcat.\n" +
                "Run 'Revert Recomposition Tracking' when done — it will remove the logs and restore your stash.",
            "Instrumentation injected"
        )
    }

    private fun git(workDir: File, vararg args: String): Int = try {
        ProcessBuilder("git", *args).directory(workDir).redirectErrorStream(true).start().waitFor()
    } catch (_: Exception) { -1 }

    private fun gitOutput(workDir: File, vararg args: String): String? = try {
        val p   = ProcessBuilder("git", *args).directory(workDir).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        if (p.waitFor() == 0) out else null
    } catch (_: Exception) { null }

    private fun notifyOnEdt(project: Project, block: () -> Unit) {
        ApplicationManager.getApplication().invokeLater(block)
    }
}
