package com.thedirepack.constructioncalc.core.data

import com.thedirepack.constructioncalc.core.model.Project
import com.thedirepack.constructioncalc.core.model.ProjectItem
import com.thedirepack.constructioncalc.core.model.ProjectMerge
import com.thedirepack.constructioncalc.core.model.ProjectMergeMode
import com.thedirepack.constructioncalc.core.model.Run
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * All projects, kept in memory and written through to [store]. Every edit goes through [edit],
 * which applies a pure function from :core:model and persists the result.
 *
 * Writes are "sync this project id" jobs: each one takes the write lock and then saves whatever the
 * in-memory state holds for that id *at that moment* (or deletes the file if the project is gone).
 * Jobs may run in any order, but the last one always writes the latest state, so a slow write can
 * never overwrite a newer one, and delete-then-restore can never leave the file deleted.
 */
class ProjectRepository(
    private val store: ProjectStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    /** Where file reads and writes run (tests pass one that reorders tasks). */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val state = MutableStateFlow<List<Project>>(emptyList())
    private val _loaded = MutableStateFlow(false)
    private val stateLock = Any()
    private val writeLock = Mutex()
    private val pendingWrites = MutableStateFlow(0)
    private val dirtyIds = LinkedHashSet<String>()
    private val failedErrors = LinkedHashMap<String, String>()
    private val _saveError = MutableStateFlow<String?>(null)

    /** Most recently updated first. */
    val projects: StateFlow<List<Project>> = state.asStateFlow()
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()
    val saveError: StateFlow<String?> = _saveError.asStateFlow()
    val hasPendingWrites: Boolean get() = pendingWrites.value > 0

    private val _damaged = MutableStateFlow<List<String>>(emptyList())

    /** Project files that couldn't be read when the app started (set aside by the store). */
    val damaged: StateFlow<List<String>> = _damaged.asStateFlow()

    private var loadFailure: String? = null

    private val initialLoad: Job = scope.launch(io) {
        writeLock.withLock {
            try {
                val all = store.loadAll()
                _damaged.value = store.damaged()
                synchronized(stateLock) {
                    state.update { current -> (current + all).distinctBy { it.id }.sortedByDescending { it.updatedAt } }
                }
            } catch (_: OutOfMemoryError) {
                loadFailure = "Not enough memory to load saved projects."
                _saveError.value = loadFailure
            } catch (error: Exception) {
                loadFailure = error.message ?: "Couldn't load saved projects."
                _saveError.value = loadFailure
            } finally {
                _loaded.value = true
            }
        }
    }

    fun get(projectId: String?): Project? = projectId?.let { id -> state.value.firstOrNull { it.id == id } }

    fun create(name: String): Project {
        val project = Project.create(name.trim().ifEmpty { "Untitled project" }, clock())
        synchronized(stateLock) { putLocked(project) }
        sync(project.id)
        return project
    }

    /**
     * Applies [change] (given the current time) to a project and saves it. Archived projects are
     * read-only: the change is ignored and the project is returned unchanged.
     */
    fun edit(projectId: String, change: (Project, Long) -> Project): Project? {
        var shouldSync = false
        val result = synchronized(stateLock) {
            val current = get(projectId) ?: return null
            if (current.archived) return current
            val updated = change(current, clock())
            if (updated != current) {
                putLocked(updated)
                shouldSync = true
            }
            updated
        }
        if (shouldSync) sync(projectId)
        return result
    }

    /** Archives or unarchives a project (the only change allowed to an archived project). */
    fun setArchived(projectId: String, archived: Boolean): Project? {
        var shouldSync = false
        val result = synchronized(stateLock) {
            val current = get(projectId) ?: return null
            if (current.archived == archived) return current
            val now = clock()
            val updated = if (archived) current.archive(now) else current.unarchive(now)
            putLocked(updated)
            shouldSync = true
            updated
        }
        if (shouldSync) sync(projectId)
        return result
    }

    /** Deletes a project. Archived projects must be unarchived first; returns false if refused. */
    fun delete(projectId: String): Boolean {
        val deleted = synchronized(stateLock) {
            if (get(projectId)?.archived == true) return false
            deleteUncheckedLocked(projectId)
            true
        }
        if (deleted) sync(projectId)
        return deleted
    }

    private fun deleteUncheckedLocked(projectId: String) {
        state.update { list -> list.filterNot { it.id == projectId } }
        dirtyIds += projectId
    }

    /**
     * Adds a project read from a shared file. If a project with the same id is already here, the
     * import is kept as a separate copy so nothing is overwritten.
     */
    fun import(project: Project): Project {
        val now = clock()
        val incoming = synchronized(stateLock) {
            val target = if (get(project.id) != null) {
                project.duplicated(name = "${project.name} (imported)", now = now)
            } else {
                project
            }
            putLocked(target)
            target
        }
        sync(incoming.id)
        return incoming
    }

    /** Writes [project] as-is, replacing any project with the same id (e.g. "Replace mine" on import). */
    fun replace(project: Project) {
        synchronized(stateLock) { putLocked(project) }
        sync(project.id)
    }

    /**
     * Imports [project] as a new non-destructive revision with fresh IDs and an incremented
     * `(Rev N)` suffix that does not collide with existing project names.
     */
    fun importAsRevision(project: Project): Project {
        val now = clock()
        val revision = synchronized(stateLock) {
            val existingNames = state.value.mapTo(mutableSetOf()) { it.name }
            val created = project.asNewRevision(existingNames, now)
            putLocked(created)
            created
        }
        sync(revision.id)
        return revision
    }

    /**
     * Merges [incoming] into an existing project with the same id additively without deleting
     * existing projects or items. If no project with `incoming.id` exists yet, adds it; if the
     * existing project is archived, returns it unchanged.
     */
    fun mergeProject(incoming: Project): Project {
        var shouldSync = false
        val result = synchronized(stateLock) {
            val existing = get(incoming.id)
            if (existing == null) {
                putLocked(incoming)
                shouldSync = true
                incoming
            } else if (existing.archived) {
                existing
            } else {
                val merged = ProjectMerge.mergeSingleProject(existing, incoming, clock())
                putLocked(merged)
                shouldSync = true
                merged
            }
        }
        if (shouldSync) sync(result.id)
        return result
    }

    /** Commits a backup as one store transaction before publishing the restored projects. */
    internal suspend fun restore(incoming: List<Project>, mode: ProjectMergeMode): ProjectMerge.Plan {
        loaded.first { it }
        return withContext(io + NonCancellable) {
            writeLock.withLock {
                loadFailure?.let { throw java.io.IOException(it) }
                val before = synchronized(stateLock) { state.value }
                val plan = when (mode) {
                    ProjectMergeMode.MERGE -> ProjectMerge.plan(before, incoming)
                    ProjectMergeMode.REPLACE -> ProjectMerge.Plan(incoming, incoming.size, 0, 0)
                }
                val upserts = plan.toWrite.associateBy { it.id }
                val removals = if (mode == ProjectMergeMode.REPLACE) {
                    before.mapTo(mutableSetOf()) { it.id } - upserts.keys
                } else {
                    emptySet()
                }
                store.writeBatch(upserts.values.toList(), removals)

                // An edit made during the I/O already has a sync job queued. Keep that newer
                // in-memory state so the job can persist the edit when it acquires the same lock.
                val original = before.associateBy { it.id }
                synchronized(stateLock) {
                    state.update { current ->
                        val latest = current.associateBy { it.id }.toMutableMap()
                        for (id in removals) {
                            if (latest[id] == original[id]) {
                                latest.remove(id)
                                dirtyIds.remove(id)
                                failedErrors.remove(id)
                            }
                        }
                        for ((id, restored) in upserts) {
                            if (latest[id] == original[id]) {
                                latest[id] = restored
                                dirtyIds.remove(id)
                                failedErrors.remove(id)
                            }
                        }
                        latest.values.sortedByDescending { it.updatedAt }
                    }
                    _saveError.value = failedErrors.values.lastOrNull()
                }
                plan
            }
        }
    }

    /** Convenience for the common "Save to project" flow. Returns the saved item, or null if the target is gone or archived. */
    fun addItem(projectId: String, runId: String, item: ProjectItem): ProjectItem? {
        var saved: ProjectItem? = null
        synchronized(stateLock) {
            val current = get(projectId) ?: return null
            if (current.archived || current.run(runId) == null) return null
            saved = item
            val updated = current.addItem(runId, item, clock())
            if (updated != current) {
                putLocked(updated)
            } else {
                saved = null
            }
        }
        if (saved != null) sync(projectId)
        return saved
    }

    fun addRun(projectId: String, name: String): Run? {
        val run = Run(name = name.trim().ifEmpty { "Run" })
        var shouldSync = false
        val saved = synchronized(stateLock) {
            val current = get(projectId) ?: return null
            if (current.archived) return null
            val updated = current.addRun(run, clock())
            if (updated != current) {
                putLocked(updated)
                shouldSync = true
            }
            run
        }
        if (shouldSync) sync(projectId)
        return saved
    }

    /** Re-queues persistence for any edits whose store write previously failed or is still dirty. */
    fun retryPendingWrites() {
        val ids = synchronized(stateLock) { (dirtyIds + failedErrors.keys).toList() }
        for (id in ids) {
            sync(id)
        }
    }

    private fun putLocked(project: Project) {
        state.update { list ->
            (listOf(project) + list.filterNot { it.id == project.id }).sortedByDescending { it.updatedAt }
        }
        dirtyIds += project.id
    }

    /** Makes the file for [projectId] match the in-memory state, whenever this job gets the lock. */
    private fun sync(projectId: String) {
        pendingWrites.update { it + 1 }
        scope.launch(io) {
            try {
                withContext(NonCancellable) {
                    if (!initialLoad.isCompleted) initialLoad.join()
                    writeLock.withLock {
                        val latest = synchronized(stateLock) { get(projectId) }
                        try {
                            loadFailure?.let { throw java.io.IOException(it) }
                            if (latest == null) store.delete(projectId) else store.save(latest)
                            synchronized(stateLock) {
                                failedErrors.remove(projectId)
                                if (get(projectId) == latest) dirtyIds.remove(projectId)
                                _saveError.value = failedErrors.values.lastOrNull()
                            }
                        } catch (error: Exception) {
                            synchronized(stateLock) {
                                dirtyIds += projectId
                                failedErrors[projectId] = error.message ?: "Couldn't save project changes."
                                _saveError.value = failedErrors.values.lastOrNull()
                            }
                        }
                    }
                }
            } finally {
                pendingWrites.update { it - 1 }
            }
        }
    }

    internal suspend fun <T> withStableProjects(unavailable: T, action: (List<Project>) -> T): T =
        writeLock.withLock {
            synchronized(stateLock) {
                if (saveError.value != null || damaged.value.isNotEmpty() || hasPendingWrites || dirtyIds.isNotEmpty()) {
                    unavailable
                } else {
                    action(state.value)
                }
            }
        }

    /** Returns a storage failure for this project after its queued writes complete. */
    suspend fun awaitSave(projectId: String): String? {
        flush()
        return synchronized(stateLock) { failedErrors[projectId] }
    }

    /** Suspends until every write started so far has reached the store. */
    suspend fun flush() {
        pendingWrites.first { it == 0 }
    }
}
