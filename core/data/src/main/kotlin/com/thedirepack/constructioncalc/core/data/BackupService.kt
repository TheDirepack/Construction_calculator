package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.model.BackupDocument
import com.thedirepack.constructioncalc.core.model.ProjectMergeMode
import com.thedirepack.constructioncalc.core.model.RecentResult
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/** Which sections go into, or come out of, a backup. */
data class BackupSections(
    val projects: Boolean = true,
    val settings: Boolean = true,
    val toolData: Boolean = true,
    val recents: Boolean = true,
) {
    companion object {
        val ALL = BackupSections()
        val PROJECTS_ONLY = BackupSections(projects = true, settings = false, toolData = false, recents = false)
    }
}

internal interface BackupSettingsPort {
    fun exportSettings(): JsonObject
    fun exportToolSettings(): Map<String, JsonObject>
    fun importSettings(json: JsonObject)
    fun importToolSettings(toolSettings: Map<String, JsonObject>, replace: Boolean)
    fun activeProjectId(): String?
    fun activeRunId(): String?
    fun restoreActiveTarget(projectId: String?, runId: String?)
    fun clearActiveTarget()
}

internal interface BackupRecentsPort {
    fun current(): List<RecentResult>
    fun importAll(results: List<RecentResult>, replace: Boolean)
}

/**
 * Builds and restores [BackupDocument]s: the "save/load everything" system. A backup can hold
 * every project, app and tool settings, tools' own data (via [ToolBackup]) and recent values.
 */
class BackupService internal constructor(
    private val settings: BackupSettingsPort,
    private val projects: ProjectRepository,
    private val recents: BackupRecentsPort,
    private val toolBackups: Map<String, ToolBackup>,
    private val clock: () -> Long,
    /** Tool imports parse SVGs, delete and write files: never on the caller's (usually Main) thread. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(
        settings: SettingsRepository,
        projects: ProjectRepository,
        recents: RecentResultsRepository,
        toolBackups: Map<String, ToolBackup>,
        clock: () -> Long,
    ) : this(
        settings = object : BackupSettingsPort {
            override fun exportSettings() = settings.exportSettings()
            override fun exportToolSettings() = settings.exportToolSettings()
            override fun importSettings(json: JsonObject) = settings.importSettings(json, commit = true)
            override fun importToolSettings(toolSettings: Map<String, JsonObject>, replace: Boolean) =
                settings.importToolSettings(toolSettings, replace, commit = true)
            override fun activeProjectId() = settings.settings.value.activeProjectId
            override fun activeRunId() = settings.settings.value.activeRunId
            override fun restoreActiveTarget(projectId: String?, runId: String?) =
                settings.setActiveTarget(projectId, runId, commit = true)
            override fun clearActiveTarget() = settings.setActiveTarget(null, null, commit = true)
        },
        projects = projects,
        recents = object : BackupRecentsPort {
            override fun current() = recents.recents.value
            override fun importAll(results: List<RecentResult>, replace: Boolean) =
                recents.importAll(results, replace, commit = true)
        },
        toolBackups = toolBackups,
        clock = clock,
    )

    /** A backup of [sections]; [projectIds] limits which projects are included (null = all). */
    fun create(sections: BackupSections = BackupSections.ALL, projectIds: Set<String>? = null): BackupDocument =
        BackupDocument(
            exportedAt = clock(),
            settings = if (sections.settings) settings.exportSettings() else null,
            toolSettings = if (sections.settings) settings.exportToolSettings() else emptyMap(),
            projects = if (sections.projects) {
                projects.projects.value.filter { projectIds == null || it.id in projectIds }
            } else {
                emptyList()
            },
            toolData = if (sections.toolData) {
                // Export failures abort the backup instead of silently saving an incomplete one.
                toolBackups.mapNotNull { (id, backup) ->
                    try {
                        backup.export()?.let { id to it }
                    } catch (error: Exception) {
                        throw IOException("Couldn't export tool data for $id.", error)
                    }
                }.toMap()
            } else {
                emptyMap()
            },
            recents = if (sections.recents) recents.current() else emptyList(),
        )

    data class Report(val lines: List<String>) {
        override fun toString() = lines.joinToString(" · ").ifEmpty { "Nothing to restore" }
    }

    /** Applies the chosen [sections] of [backup]. Projects merge or replace per [mode]. */
    suspend fun restore(backup: BackupDocument, sections: BackupSections, mode: ProjectMergeMode): Report =
        withContext(io) { restoreOffMain(backup, sections, mode) }

    private suspend fun restoreOffMain(backup: BackupDocument, sections: BackupSections, mode: ProjectMergeMode): Report {
        if (sections.settings) SettingsRepository.validateBackup(backup.settings, backup.toolSettings)
        val lines = mutableListOf<String>()
        val replace = mode == ProjectMergeMode.REPLACE
        val touchesSettings = sections.settings && backup.hasSettings
        val touchesToolData = sections.toolData && backup.toolData.isNotEmpty()
        val touchesRecents = sections.recents && backup.recents.isNotEmpty()
        val touchesProjects = sections.projects && backup.projects.isNotEmpty()

        // Snapshot everything that may change before touching any store, so a failure in a later
        // section can roll the earlier sections back to their exact prior state.
        val oldSettings = if (touchesSettings) settings.exportSettings() else null
        val oldToolSettings = if (touchesSettings) settings.exportToolSettings() else emptyMap()
        val oldActiveProject = settings.activeProjectId()
        val oldActiveRun = settings.activeRunId()
        val oldRecents = if (touchesRecents) recents.current().toList() else emptyList()
        val oldProjects = if (touchesProjects) projects.projects.value else emptyList()
        val toolTargets = if (touchesToolData) {
            backup.toolData.mapNotNull { (id, data) -> toolBackups[id]?.let { id to (it to data) } }.toMap()
        } else {
            emptyMap()
        }
        // A tool's export can fail; surface that before restoring anything.
        val oldToolData = toolTargets.mapValues { (_, target) -> target.first.export() }

        var appSettingsApplied = false
        var toolSettingsApplied = false
        val toolsApplied = mutableListOf<String>()
        var recentsApplied = false
        var projectsApplied = false
        var activeCleared = false
        try {
            if (touchesSettings) {
                backup.settings?.let {
                    appSettingsApplied = true
                    settings.importSettings(it)
                }
                toolSettingsApplied = true
                settings.importToolSettings(backup.toolSettings, replace)
                lines += "Settings restored"
            }
            if (toolTargets.isNotEmpty()) {
                var restored = 0
                for ((id, target) in toolTargets) {
                    toolsApplied += id
                    target.first.import(target.second, replace)
                    restored++
                }
                if (restored > 0) lines += "Tool data restored"
            }
            if (touchesRecents) {
                recents.importAll(backup.recents, replace)
                recentsApplied = true
                lines += "Recent values restored"
            }
            if (touchesProjects) {
                val plan = projects.restore(backup.projects, mode)
                projectsApplied = true
                when (mode) {
                    ProjectMergeMode.REPLACE -> lines += "${backup.projects.size} projects restored"
                    ProjectMergeMode.MERGE -> {
                        lines += buildList {
                            if (plan.added > 0) add("${plan.added} added")
                            if (plan.updated > 0) add("${plan.updated} updated")
                            if (plan.unchanged > 0) add("${plan.unchanged} already up to date")
                        }.joinToString(", ", prefix = "Projects: ")
                    }
                }
            }
            // Drop an active project that no longer exists.
            val active = settings.activeProjectId()
            if (active != null && projects.get(active) == null) {
                activeCleared = true
                settings.clearActiveTarget()
            }
            return Report(lines)
        } catch (failure: Throwable) {
            val rollbackFailures = mutableListOf<String>()
            withContext(NonCancellable) {
                if (projectsApplied) {
                    try {
                        projects.restore(oldProjects, ProjectMergeMode.REPLACE)
                    } catch (rollback: Throwable) {
                        rollbackFailures += "projects: ${rollback.message ?: rollback::class.simpleName}"
                    }
                }
                if (recentsApplied) {
                    try {
                        recents.importAll(oldRecents, replace = true)
                    } catch (rollback: Throwable) {
                        rollbackFailures += "recent values: ${rollback.message ?: rollback::class.simpleName}"
                    }
                }
                for (id in toolsApplied.asReversed()) {
                    try {
                        val target = toolTargets.getValue(id).first
                        val previous = oldToolData[id]
                        if (previous == null) target.clear() else target.import(previous, replace = true)
                    } catch (rollback: Throwable) {
                        rollbackFailures += "tool data $id: ${rollback.message ?: rollback::class.simpleName}"
                    }
                }
                if (toolSettingsApplied) {
                    try {
                        settings.importToolSettings(oldToolSettings, replace = true)
                    } catch (rollback: Throwable) {
                        rollbackFailures += "tool settings: ${rollback.message ?: rollback::class.simpleName}"
                    }
                }
                if (appSettingsApplied) {
                    try {
                        settings.importSettings(oldSettings!!)
                    } catch (rollback: Throwable) {
                        rollbackFailures += "app settings: ${rollback.message ?: rollback::class.simpleName}"
                    }
                }
                if (appSettingsApplied || activeCleared) {
                    try {
                        settings.restoreActiveTarget(oldActiveProject, oldActiveRun)
                    } catch (rollback: Throwable) {
                        rollbackFailures += "active target: ${rollback.message ?: rollback::class.simpleName}"
                    }
                }
            }
            if (rollbackFailures.isEmpty()) throw failure
            throw IOException(
                "Restore failed and some previous data could not be recovered (${rollbackFailures.joinToString("; ")})" +
                    ": ${failure.message ?: failure::class.simpleName}",
                failure,
            )
        }
    }
}
