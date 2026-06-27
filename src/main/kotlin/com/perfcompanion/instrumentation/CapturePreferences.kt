package com.perfcompanion.instrumentation

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.project.Project

object CapturePreferences {
    private const val TASK_KEY = "compose-perf-companion.installTask"

    fun installTask(project: Project): String? =
        PropertiesComponent.getInstance(project).getValue(TASK_KEY)

    fun setInstallTask(project: Project, task: String) {
        PropertiesComponent.getInstance(project).setValue(TASK_KEY, task)
    }
}
