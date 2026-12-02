package com.fletcheese.checklist.data.shared

import com.fletcheese.checklist.data.ChecklistItem
import kotlinx.serialization.Serializable

/**
 * The hidden config that turns shared-list sync on: files/shared-list/config.json in the app's private storage.
 * Sync is off while the file does not exist. Written over adb (README "Shared list"); never in the UI or in backups.
 *
 *   {"url": "https://shared-list.example.workers.dev", "token": "...", "listId": "<optional list UUID>"}
 *
 * Without `listId`, the list is the primary list at the moment sync is first enabled (the one pinned to the
 * home-screen widget, see VoiceMatch.primaryList), remembered in the state file from then on.
 */
@Serializable
data class SharedListConfig(
    val url: String = "",
    val token: String = "",
    val listId: String? = null,
    val pollSeconds: Int = 30,
)

/** One item as last agreed with the server, or as changed here and not yet acknowledged (`dirty`). */
@Serializable
data class SyncedItem(
    val text: String,
    val checked: Boolean,
    val deleted: Boolean = false,
    val updatedAt: Long,
    val sort: String? = null,
    val dirty: Boolean = false,
)

/** files/shared-list/state.json: the shared list's id, the server cursor, and the per-item view. No secrets. */
@Serializable
data class SharedListState(
    val listId: String? = null,
    val seeded: Boolean = false,
    val seq: Long = 0,
    val items: Map<String, SyncedItem> = emptyMap(),
    val lastSyncAt: Long = 0,
    val lastError: String? = null,
)

@Serializable
data class WireItem(
    val id: String,
    val text: String = "",
    val checked: Boolean = false,
    val deleted: Boolean = false,
    val updatedAt: Long = 0,
    val sort: String? = null,
)

@Serializable
data class WireList(val seq: Long = 0, val items: List<WireItem> = emptyList())

@Serializable
data class WirePush(val items: List<WireItem>)

/**
 * The merge rules, kept free of Android so they are unit tested (SharedListMergeTest).
 * Last write wins per item, by updatedAt. A local edit is stamped with the time it was made (or one past the
 * stored time, if this device's clock is behind), so an offline edit keeps its place in the order.
 */
object SharedListMerge {
    /** Seeds the first sync from the list as it is. Time 1 means: anything already on the server wins. */
    fun seed(listId: String, current: List<ChecklistItem>): SharedListState =
        SharedListState(
            listId = listId,
            seeded = true,
            items = current.associate {
                it.id to SyncedItem(it.label, it.isChecked, false, SEED_TIME, it.sortString.ifEmpty { null }, dirty = true)
            },
        )

    /** Records what changed in the list since the state was last written. Null when nothing did. */
    fun recordLocal(state: SharedListState, current: List<ChecklistItem>, now: Long): SharedListState? {
        val items = state.items.toMutableMap()
        var changed = false
        val currentIds = HashSet<String>()
        for (c in current) {
            currentIds += c.id
            val known = items[c.id]
            if (known == null || known.deleted || known.text != c.label || known.checked != c.isChecked) {
                val at = maxOf(now, (known?.updatedAt ?: 0) + 1)
                items[c.id] = SyncedItem(c.label, c.isChecked, false, at, c.sortString.ifEmpty { null }, dirty = true)
                changed = true
            }
        }
        for ((id, known) in state.items) {
            if (!known.deleted && id !in currentIds) {
                items[id] = known.copy(deleted = true, updatedAt = maxOf(now, known.updatedAt + 1), dirty = true)
                changed = true
            }
        }
        return if (changed) state.copy(items = items) else null
    }

    fun dirtyItems(state: SharedListState): List<WireItem> =
        state.items.filter { it.value.dirty }.map { (id, s) -> WireItem(id, s.text, s.checked, s.deleted, s.updatedAt, s.sort) }

    /** After a push: an item is clean again if it has not changed since it was sent. */
    fun ackPushed(state: SharedListState, sent: List<WireItem>): SharedListState {
        if (sent.isEmpty()) return state
        val items = state.items.toMutableMap()
        for (s in sent) {
            val known = items[s.id] ?: continue
            if (known.dirty && known.updatedAt == s.updatedAt) items[s.id] = known.copy(dirty = false)
        }
        return state.copy(items = items)
    }

    class RemoteResult(val state: SharedListState, val toApply: List<WireItem>)

    /** Takes the server's rows: newer ones win; a local edit newer than the server's row is kept to push. */
    fun applyRemote(state: SharedListState, remote: List<WireItem>, seq: Long): RemoteResult {
        val items = state.items.toMutableMap()
        val toApply = ArrayList<WireItem>()
        for (r in remote) {
            val known = items[r.id]
            if (known != null && known.dirty && known.updatedAt > r.updatedAt) continue
            val visible = when {
                known == null -> !r.deleted
                known.deleted != r.deleted -> true
                else -> !r.deleted && (known.text != r.text || known.checked != r.checked)
            }
            items[r.id] = SyncedItem(r.text, r.checked, r.deleted, r.updatedAt, r.sort, dirty = false)
            if (visible) toApply += r
        }
        return RemoteResult(state.copy(items = items, seq = maxOf(state.seq, seq)), toApply)
    }

    const val SEED_TIME = 1L
}
