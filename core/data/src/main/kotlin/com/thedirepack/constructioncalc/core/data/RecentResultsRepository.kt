package com.thedirepack.constructioncalc.core.data

import android.content.Context
import com.thedirepack.constructioncalc.core.model.ProjectCodec
import com.thedirepack.constructioncalc.core.model.RecentResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.builtins.ListSerializer

/**
 * Results recently produced by any tool, newest first. Tools [publish] when they finish a
 * calculation; input fields everywhere offer these as one-tap values.
 */
class RecentResultsRepository(context: Context) {
    private val prefs = context.getSharedPreferences("recent_results", Context.MODE_PRIVATE)
    private val serializer = ListSerializer(RecentResult.serializer())
    private val stateLock = Any()
    private val state = MutableStateFlow(load())
    val recents: StateFlow<List<RecentResult>> = state.asStateFlow()

    fun publish(results: List<RecentResult>) {
        if (results.isEmpty()) return
        synchronized(stateLock) {
            // Drop older copies of the same value from the same tool, newest first, keep the list short.
            val incoming = results.map { it.identity }.toSet()
            state.update { current -> (results + current.filterNot { it.identity in incoming }).take(MAX) }
            persist(commit = false)
        }
    }

    /** Restores recents from a backup: replaces, or merges keeping the newest of each value. */
    fun importAll(results: List<RecentResult>, replace: Boolean, commit: Boolean = false) = synchronized(stateLock) {
        val all = if (replace) results else results + state.value
        val next = all.sortedByDescending { it.at }.distinctBy { it.identity }.take(MAX)
        persist(commit = commit, results = next)
        state.value = next
    }

    fun clear() = synchronized(stateLock) {
        state.value = emptyList()
        persist(commit = false)
    }

    private fun persist(commit: Boolean = false, results: List<RecentResult> = state.value) =
        prefs.persistEdit(commit = commit) {
            putString(KEY, ProjectCodec.json.encodeToString(serializer, results))
        }

    private fun load(): List<RecentResult> = prefs.getString(KEY, null)
        ?.let { runCatching { ProjectCodec.json.decodeFromString(serializer, it) }.getOrNull() }
        .orEmpty()

    private val RecentResult.identity get() = Triple(toolId, value.key, value.exact ?: value.text)

    private companion object {
        const val KEY = "recent"
        const val MAX = 40
    }
}
