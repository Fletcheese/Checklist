package com.fletcheese.checklist.data.shared

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.fletcheese.checklist.data.ChecklistItem
import com.fletcheese.checklist.data.ChecklistRepository
import com.fletcheese.checklist.data.InstanceManager
import com.fletcheese.checklist.data.ItemManager
import com.fletcheese.checklist.external.ExternalCommands
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Syncs ONE list (the grocery list Fletcher shares with Sarah) with the shared-list Worker. Every other list
 * stays local. Off unless files/shared-list/config.json exists (see [SharedListConfig]).
 *
 * How a local change gets out: every write goes through ChecklistRepository.save(), which calls [onSaved]; that
 * diffs the shared list against the last-synced view in files/shared-list/state.json, marks changed items dirty
 * with the edit time (offline edits queue there), and schedules a sync.
 * When a sync runs: on app open and every [SharedListConfig.pollSeconds] while it is in front, shortly after a
 * change, on a widget update, and before the TalkToMe provider reads or adds (so a voice add sees Sarah's items).
 * A sync pushes the dirty items, then pulls everything after the cursor, and applies what is newer to the list,
 * which saves and so refreshes the widget.
 *
 * Threading: the repository is Compose state, so all list and state access is on the main thread; only the
 * HTTP calls run on a background thread.
 */
object SharedListSync {
    private const val TAG = "SharedListSync"
    private const val DIR = "shared-list"
    private const val CONFIG = "config.json"
    private const val STATE = "state.json"

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    // Main thread only.
    private var appContext: Context? = null
    private var state: SharedListState? = null
    private var configCache: Pair<Long, SharedListConfig?>? = null
    private var running = false
    private var rerun = false
    private var applying = false
    private val waiters = ArrayList<() -> Unit>()
    private var polling = false

    private val runner = Runnable { startSync() }
    private val poller = object : Runnable {
        override fun run() {
            if (!polling) return
            startSync()
            val ctx = appContext ?: return
            main.postDelayed(this, (readConfig(ctx)?.pollSeconds ?: 30).coerceAtLeast(10) * 1000L)
        }
    }

    private fun dir(ctx: Context) = File(ctx.filesDir, DIR)
    private fun configFile(ctx: Context) = File(dir(ctx), CONFIG)
    private fun stateFile(ctx: Context) = File(dir(ctx), STATE)

    /** Cheap: is the config file there at all? Safe from any thread. */
    fun isEnabled(context: Context): Boolean = configFile(context).exists()

    private fun readConfig(ctx: Context): SharedListConfig? {
        val f = configFile(ctx)
        if (!f.exists()) return null
        val stamp = f.lastModified() xor f.length()
        configCache?.let { if (it.first == stamp) return it.second }
        val cfg = try {
            json.decodeFromString<SharedListConfig>(f.readText().trimStart('﻿')) // a BOM from a Windows writer is not JSON
                .takeIf { it.url.startsWith("https://") && it.token.isNotBlank() }
        } catch (e: Exception) {
            null
        }
        if (cfg == null) Log.w(TAG, "Ignoring $DIR/$CONFIG: it needs an https url and a token")
        configCache = stamp to cfg
        return cfg
    }

    private fun loadState(ctx: Context): SharedListState {
        state?.let { return it }
        val f = stateFile(ctx)
        val s = try {
            if (f.exists()) json.decodeFromString<SharedListState>(f.readText()) else SharedListState()
        } catch (e: Exception) {
            Log.w(TAG, "State file unreadable; starting over", e)
            SharedListState()
        }
        state = s
        return s
    }

    private fun saveState(ctx: Context, s: SharedListState) {
        state = s
        try {
            dir(ctx).mkdirs()
            val tmp = File(dir(ctx), "$STATE.tmp")
            tmp.writeText(json.encodeToString(s))
            if (!tmp.renameTo(stateFile(ctx))) {
                stateFile(ctx).delete()
                tmp.renameTo(stateFile(ctx))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not write the state file", e)
        }
    }

    /** Called by ChecklistRepository.save() on the main thread after every write. */
    fun onSaved(context: Context) {
        if (applying) return
        val ctx = context.applicationContext
        appContext = ctx
        readConfig(ctx) ?: return
        val st = loadState(ctx)
        if (!st.seeded) {
            requestSync(ctx, 300)
            return
        }
        val list = InstanceManager.instances.find { it.id == st.listId } ?: return
        val next = SharedListMerge.recordLocal(st, list.items, System.currentTimeMillis()) ?: return
        saveState(ctx, next)
        requestSync(ctx, 500)
    }

    /** Schedules a sync after [delayMs] (coalescing repeated requests); [onDone] runs on the main thread when it ends. */
    fun requestSync(context: Context, delayMs: Long = 0, onDone: (() -> Unit)? = null) {
        val ctx = context.applicationContext
        main.post {
            appContext = ctx
            if (onDone != null) waiters += onDone
            main.removeCallbacks(runner)
            main.postDelayed(runner, delayMs)
        }
    }

    /** Waits up to [timeoutMs] for a sync. For binder threads (the provider); returns at once on the main thread. */
    fun syncBlocking(context: Context, timeoutMs: Long): Boolean {
        if (!isEnabled(context) || Looper.myLooper() == Looper.getMainLooper()) return false
        val latch = CountDownLatch(1)
        requestSync(context, 0) { latch.countDown() }
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** The app is in front: sync now and then every pollSeconds until [onBackground]. */
    fun onForeground(context: Context) {
        val ctx = context.applicationContext
        main.post {
            appContext = ctx
            if (readConfig(ctx) == null) return@post
            polling = true
            main.removeCallbacks(poller)
            main.post(poller)
        }
    }

    fun onBackground() {
        main.post {
            polling = false
            main.removeCallbacks(poller)
        }
    }

    private fun finish() {
        val done = ArrayList(waiters)
        waiters.clear()
        done.forEach { runCatching(it) }
    }

    private fun startSync() {
        val ctx = appContext ?: return finish()
        if (running) {
            rerun = true
            return
        }
        val cfg = readConfig(ctx) ?: return finish()
        ChecklistRepository.initialize(ctx)

        var st = loadState(ctx)
        val listId = cfg.listId?.takeIf { it.isNotBlank() } ?: st.listId ?: ExternalCommands.primaryListId(ctx)
        if (st.listId != null && st.listId != listId) {
            Log.i(TAG, "Shared list changed from ${st.listId} to $listId; starting over")
            st = SharedListState()
        }
        val list = InstanceManager.instances.find { it.id == listId }
        if (listId == null || list == null) {
            saveState(ctx, st.copy(lastError = "list not found: $listId"))
            Log.w(TAG, "Shared list not found: $listId")
            return finish()
        }
        st = if (!st.seeded) {
            SharedListMerge.seed(listId, list.items)
        } else {
            SharedListMerge.recordLocal(st, list.items, System.currentTimeMillis()) ?: st
        }
        saveState(ctx, st)

        val toPush = SharedListMerge.dirtyItems(st)
        val since = st.seq
        running = true
        io.execute {
            val result = runCatching { exchange(cfg, toPush, since) }
            main.post { afterExchange(ctx, listId, toPush, result) }
        }
    }

    private fun exchange(cfg: SharedListConfig, toPush: List<WireItem>, since: Long): WireList {
        val base = cfg.url.trimEnd('/')
        if (toPush.isNotEmpty()) {
            val body = json.encodeToString(WirePush(toPush)).toRequestBody("application/json".toMediaType())
            val req = Request.Builder().url("$base/api/items").header("Authorization", "Bearer ${cfg.token}").post(body).build()
            http.newCall(req).execute().use { if (!it.isSuccessful) throw IOException("push HTTP ${it.code}") }
        }
        val req = Request.Builder().url("$base/api/items?since=$since").header("Authorization", "Bearer ${cfg.token}").get().build()
        http.newCall(req).execute().use {
            if (!it.isSuccessful) throw IOException("pull HTTP ${it.code}")
            return json.decodeFromString<WireList>(it.body?.string().orEmpty())
        }
    }

    private fun afterExchange(ctx: Context, listId: String, sent: List<WireItem>, result: Result<WireList>) {
        running = false
        val now = System.currentTimeMillis()
        result.onSuccess { pulled ->
            var st = SharedListMerge.ackPushed(loadState(ctx), sent)
            val remote = SharedListMerge.applyRemote(st, pulled.items, pulled.seq)
            st = remote.state.copy(lastSyncAt = now, lastError = null)
            // The state goes first, so the save() that applying causes finds nothing new to send.
            saveState(ctx, st)
            if (remote.toApply.isNotEmpty()) applyToList(listId, remote.toApply)
            Log.i(TAG, "Synced: pushed ${sent.size}, pulled ${pulled.items.size}, applied ${remote.toApply.size}, seq ${st.seq}")
            if (st.items.values.any { it.dirty }) rerun = true
        }.onFailure { e ->
            saveState(ctx, loadState(ctx).copy(lastError = "${e.javaClass.simpleName}: ${e.message}"))
            Log.w(TAG, "Sync failed (changes stay queued): ${e.javaClass.simpleName}: ${e.message}")
            rerun = false
        }
        finish()
        if (rerun) {
            rerun = false
            main.removeCallbacks(runner)
            main.postDelayed(runner, 200)
        }
    }

    private fun applyToList(listId: String, changes: List<WireItem>) {
        val idx = InstanceManager.instances.indexOfFirst { it.id == listId }
        if (idx == -1) return
        applying = true
        try {
            val inst = InstanceManager.instances[idx]
            val items = inst.items.toMutableList()
            for (r in changes) {
                val at = items.indexOfFirst { it.id == r.id }
                when {
                    r.deleted -> if (at >= 0) items.removeAt(at)
                    at >= 0 -> items[at] = items[at].copy(label = r.text, isChecked = r.checked)
                    else -> {
                        // Same as adding it here: the item library gives it its store order.
                        val def = ItemManager.getOrCreateDefinition(r.text)
                        val schemaId = inst.appliedSortSchemaId
                        items += ChecklistItem(
                            id = r.id,
                            label = r.text,
                            isChecked = r.checked,
                            sortString = if (schemaId != null) def.sortValues[schemaId] ?: "" else "",
                            definitionId = def.id,
                        )
                    }
                }
            }
            val sorted = items.sortedWith(
                compareBy<ChecklistItem> { it.isChecked }
                    .thenBy(Comparator { a, b -> ItemManager.compareSortStrings(a, b) }) { it.sortString }
                    .thenBy { ItemManager.getSortKey(it.label) }
            )
            InstanceManager.instances[idx] = inst.copy(
                items = sorted,
                // Something new to get brings an archived list back, as ticking an item off and on does.
                isArchived = inst.isArchived && sorted.none { !it.isChecked },
                lastModified = System.currentTimeMillis(),
            )
        } finally {
            applying = false
        }
        ChecklistRepository.save()
    }

    /** For the provider's shared_list_status call (adb). Main thread. Never includes the token. */
    fun status(context: Context): Bundle {
        val ctx = context.applicationContext
        val cfg = readConfig(ctx)
        val st = loadState(ctx)
        val list = InstanceManager.instances.find { it.id == (cfg?.listId ?: st.listId) }
        return Bundle().apply {
            putBoolean("enabled", cfg != null)
            putBoolean("config_file", isEnabled(ctx))
            putString("url", cfg?.url)
            putString("list_id", cfg?.listId ?: st.listId)
            putString("list_name", list?.name)
            putInt("list_items", list?.items?.size ?: -1)
            putLong("seq", st.seq)
            putInt("known", st.items.size)
            putInt("dirty", st.items.values.count { it.dirty })
            putLong("last_sync_at", st.lastSyncAt)
            putString("last_error", st.lastError)
        }
    }
}
