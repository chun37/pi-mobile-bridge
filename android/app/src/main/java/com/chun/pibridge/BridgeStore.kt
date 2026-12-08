package com.chun.pibridge

import android.content.Context
import androidx.room.Room
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

class BridgeStore private constructor(val context: Context) {
    val profiles = Profiles(context)
    val identity = Identity(context)
    private val db = Room.databaseBuilder(context, CacheDb::class.java, "bridge.db").build()
    private val conversationCache = ConversationCache(java.io.File(context.filesDir, "conversations"), db.cache())
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(BridgeState())
    val state: StateFlow<BridgeState> = mutable.asStateFlow()
    private var client: BridgeClient? = null
    private var commandGeneration = 0L
    private val catalogGate = CatalogRefreshGate()
    private var sessionMetadataVersion = 0L
    private var connection: Job? = null
    private val cacheJobs = mutableMapOf<String, Job>()
    private val resyncJobs = mutableMapOf<String, Job>()
    private val resyncPending = mutableSetOf<String>()
    private var refreshEventJob: Job? = null
    private var refreshEventResync = false
    private var viewJob: Job? = null
    private val closingViews = mutableSetOf<String>()
    private val transitions = StateTransitions()
    private val terminalControl =
        TerminalControl(scope, { m, p -> request(m, p) }, ::error) { text ->
            mutable.value = mutable.value.copy(terminal = text)
        }
    private val reloadCapture = ReloadOutputCapture(scope)
    private val catalog = CommandCatalog(scope, catalogGate)

    private fun observeState(key: String, state: String) {
        if (transitions.changed(key, state)) notifyState(key, state)
    }

    private fun applySessionUi(key: String, value: SessionUiState) {
        mutable.value = mutable.value.withSessionUi(key, value)
        observeState(key, value.phase)
    }

    private fun applySessions(list: List<JSONObject>) {
        mutable.value = mutable.value.withSessionList(list)
        for ((key, value) in mutable.value.sessionStates) observeState(key, value.phase)
    }

    var notifyState: (String, String) -> Unit = { _, _ -> }

    fun clearError() {
        mutable.value = mutable.value.copy(error = "")
    }

    fun error(e: Throwable) {
        mutable.value = mutable.value.copy(error = e.message ?: e.javaClass.simpleName)
    }

    @Volatile private var connectionGeneration = 0L
    @Volatile var connectionTimings: Map<String, Long> = emptyMap()
        private set

    private var startupConnectionClaimed = false
    private var connectingProfile: Profile? = null

    fun isConnectingTo(profile: Profile): Boolean = connectionActive && connectingProfile == profile

    val connectionActive: Boolean
        get() = connection?.isActive == true

    fun claimStartupProfile(): Profile? {
        if (startupConnectionClaimed) return null
        startupConnectionClaimed = true
        if (!profiles.autoConnect || connectionActive) return null
        return startupProfile(profiles.all(), profiles.lastProfileId)
    }

    fun connect(profile: Profile) {
        if (profiles.lastProfileId != profile.id) profiles.lastProfileId = profile.id
        val previous = mutable.value
        val sameProfile = previous.profileId == profile.id
        val generation = ++connectionGeneration
        val trace = ConnectionTrace { if (connectionGeneration == generation) connectionTimings = it }
        trace.mark("start")
        val selected = mutable.value.selected.takeIf { mutable.value.profileId == profile.id } ?: ""
        val candidates = profile.connectionHosts
        require(candidates.isNotEmpty()) { "接続先を登録してください" }
        disconnect()
        connectingProfile = profile
        transitions.clear()
        mutable.value =
            BridgeState(
                status = "接続中",
                profileId = profile.id,
                selected = selected,
                endpoint = candidates.first(),
                sessions = if (sameProfile) previous.sessions else emptyList(),
                chats = if (sameProfile) previous.chats else emptyMap(),
            )
        connection =
            scope.launch {
                // Only the small session index gates SSH. Full conversations are loaded on demand.
                val sessions = withContext(Dispatchers.IO) {
                    try {
                        db.cache().row(profile.id, "sessions")?.let { JSONArray(it.json).objects() }
                            ?: emptyList()
                    } catch (e: CancellationException) { throw e
                    } catch (_: Exception) { emptyList() }
                }
                trace.mark("cache_read")
                if (mutable.value.sessions.isEmpty()) {
                    mutable.value = mutable.value.copy(sessions = sessions)
                }
                trace.mark("cache_parsed")
                val reconnect = ReconnectPolicy(candidates.size)
                while (isActive) {
                    val endpoint = candidates[reconnect.candidate]
                    var established = false
                    mutable.value =
                        mutable.value.copy(
                            endpoint = endpoint,
                            status = "${addressLabel(endpoint)}に接続中",
                            connected = false,
                        )
                    val c = BridgeClient(trace::mark)
                    trace.mark("client_ready")
                    client = c
                    c.events = { p ->
                        withContext(Dispatchers.Main.immediate) {
                            if (client === c) {
                                try { onEvent(p)
                                } catch (e: CancellationException) { throw e
                                } catch (e: Exception) { error(e) }
                            }
                        }
                    }
                    try {
                        val pem = withContext(Dispatchers.IO) { identity.privatePem() }
                        trace.mark("key_ready")
                        c.connect(
                            profile.copy(host = endpoint),
                            pem,
                            connectTimeoutMs =
                                if (profile.autoSelect && candidates.size > 1) 3000 else 10000,
                        )
                        coroutineScope {
                            val reader = async(Dispatchers.IO) { c.readLoop() }
                            try {
                                val hello =
                                    c.request(
                                        "hello",
                                        JSONObject()
                                            .put("protocol", 1)
                                            .put("client", "android/${BuildConfig.VERSION_NAME}"),
                                    )
                                check(hello.optInt("protocol") == 1) {
                                    "Unsupported relay protocol"
                                }
                                trace.mark("hello")
                                established = true
                                mutable.value =
                                    mutable.value.copy(
                                        status = "接続済み",
                                        connected = true,
                                        connectionInfo = debugConnectionInfo(hello),
                                        canTerminateSession = hello.optJSONArray("capabilities")?.let { caps ->
                                            (0 until caps.length()).any { caps.optString(it) == "sessionTerminate" }
                                        } == true,
                                        error = "",
                                        offeredPin = "",
                                    )
                                reconnect.connected()
                                refresh()
                                trace.mark("sessions_ready")
                                val selected = mutable.value.selected
                                if (selected.isNotEmpty()) open(selected)
                                val ping = launch {
                                    while (isActive) {
                                        delay(30000)
                                        c.request("ping")
                                    }
                                }
                                try {
                                    reader.await()
                                } finally {
                                    ping.cancel()
                                }
                            } finally {
                                // Closing the socket must precede waiting for a cancelled blocking
                                // reader.
                                withContext(NonCancellable + Dispatchers.IO) { c.close() }
                                reader.cancel()
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: UntrustedHost) {
                        mutable.value =
                            mutable.value.copy(
                                status = "ホスト鍵の確認待ち",
                                connected = false,
                                offeredPin = e.fingerprint,
                            )
                        return@launch
                    } catch (e: HostKeyChanged) {
                        mutable.value =
                            mutable.value.copy(
                                status = "接続拒否",
                                connected = false,
                                error = e.message ?: "",
                            )
                        return@launch
                    } catch (e: Exception) {
                        val backoff = reconnect.failed(established)
                        if (backoff == 0) {
                            mutable.value = mutable.value.copy(connected = false, error = "")
                        } else {
                            mutable.value =
                                mutable.value.copy(
                                    status = "${backoff}秒後に再接続",
                                    connected = false,
                                    error = "${addressLabel(endpoint)}: ${e.message ?: "切断"}",
                                )
                            delay(backoff * 1000L)
                        }
                    } finally {
                        withContext(NonCancellable + Dispatchers.IO) { c.close() }
                    }
                }
            }
    }

    fun disconnect() {
        viewJob?.cancel()
        viewJob = null
        closingViews.clear()
        refreshEventJob?.cancel()
        refreshEventJob = null
        refreshEventResync = false
        val synchronizing = resyncJobs.values.toList()
        resyncJobs.clear()
        resyncPending.clear()
        synchronizing.forEach { it.cancel() }
        connection?.cancel()
        connection = null
        val c = client
        client = null
        scope.launch(Dispatchers.IO) { c?.close() }
        for ((key, value) in mutable.value.sessionStates) applySessionUi(key, SessionUiReducer.unavailable(value))
        mutable.value = mutable.value.copy(connected = false, status = "未接続")
    }

    suspend fun request(method: String, p: JSONObject = JSONObject()): JSONObject =
        (client ?: error("未接続")).request(method, p)

    suspend fun refresh() = withContext(Dispatchers.Main.immediate) { refreshOnMain() }

    private suspend fun refreshOnMain() {
        val c = client ?: return
        val profile = mutable.value.profileId
        val observedVersion = sessionMetadataVersion
        val list = c.request("sessions.list").optJSONArray("sessions").objects()
        if (client !== c || mutable.value.profileId != profile) return
        // A sessions.changed delta received during this RPC is newer than its list snapshot.
        if (observedVersion == sessionMetadataVersion) applySessions(list)
        val cached = JSONArray(mutable.value.sessions).toString()
        withContext(Dispatchers.IO) {
            db.cache().put(CacheRow(profile, "sessions", cached))
        }
    }

    suspend fun sessionDebug(key: String, sid: String, instance: String): JSONObject {
        val c = client ?: error("PCに接続してください")
        val profile = mutable.value.profileId
        fun current() = client === c && mutable.value.connected && mutable.value.profileId == profile &&
            mutable.value.selected == key && mutable.value.sessions.any {
                it.optString("sessionKey") == key && it.optString("sessionId") == sid && it.optString("instanceId") == instance
            }
        check(current()) { "接続先またはセッションが変わりました" }
        val result = c.request("session.debug", JSONObject().put("sessionKey", key)
            .put("expectedSessionId", sid).put("expectedInstanceId", instance), timeoutMs = 15000)
        check(current()) { "接続先またはセッションが変わりました" }
        return result
    }

    suspend fun terminateSession(target: SessionTerminationTarget) {
        val c = client ?: error("未接続")
        val current = mutable.value
        check(current.connected && current.canTerminateSession) { "PCへ再接続してください" }
        check(current.profileId == target.profileId && current.sessions.any { target.matches(it) }) {
            "対象のセッションが変わりました。一覧から確認し直してください"
        }
        val result = c.request("session.terminate", target.params(), timeoutMs = 15000)
        check(result.optBoolean("closed")) { "終了結果を確認できませんでした。一覧を更新してください" }
        if (client !== c || mutable.value.profileId != target.profileId) return
        if (mutable.value.selected == target.sessionKey) select("")
        applySessions(mutable.value.sessions.filterNot { target.matches(it) })
        refreshOnMain()
    }

    suspend fun createSession(workspaceId: String, requestId: String) {
        val c = client ?: error("未接続")
        check(mutable.value.connected) { "PCに接続してください" }
        val created = c.request(
            "session.create",
            JSONObject().put("workspaceId", workspaceId).put("requestId", requestId),
            timeoutMs = 60000,
        )
        val pane = created.getString("sessionKey")
        var found = false
        for (attempt in 0 until 30) {
            check(client === c && mutable.value.connected) {
                "接続が変わりました。新しいタブの作成結果を再確認してください"
            }
            refresh()
            val session = mutable.value.sessions.find { it.optString("sessionKey") == pane }
            found = session != null
            if (session?.optBoolean("bridge") == true ||
                (found && !created.optBoolean("started"))) break
            delay(500)
        }
        check(found) { "作成したタブが一覧にありません。PC側のタブを確認してください" }
        select(pane)
        if (created.has("startupError")) {
            error(IllegalStateException("タブは作成済みです。Piの起動を確認してください: " +
                created.optString("startupError")))
        }
    }

    fun select(key: String) {
        if (key.isNotEmpty()) {
            mutable.value.sessions.find { it.optString("sessionKey") == key }?.let {
                profiles.recordOpened(mutable.value.profileId, it)
            }
        }
        val old = mutable.value.selected
        if (old.isNotEmpty() && old != key) {
            applySessionUi(old, SessionUiReducer.viewClosed(mutable.value.sessionUi(old)))
        }
        commandGeneration++
        viewJob?.cancel()
        for (unselected in resyncJobs.keys.filter { it != key }) {
            resyncPending.remove(unselected)
            resyncJobs.remove(unselected)?.cancel()
        }
        if (old.isNotEmpty() && old != key) closingViews.add(old)
        val profile = mutable.value.profileId
        mutable.value = mutable.value.copy(selected = key, terminal = "", slashCatalog = null,
            slashLoading = false, slashError = "", commandNotice = "").retainingViewedChat(key)
        viewJob = scope.launch {
            try {
                // End old detail subscriptions first. Keep unacknowledged closes for the
                // next selection if this read-only transition is cancelled by another tap.
                for (closing in closingViews.toList()) {
                    if (closing != key && mutable.value.connected)
                        request("session.close", JSONObject().put("sessionKey", closing))
                    closingViews.remove(closing)
                }
                // Let old snapshot writers release their histories before loading another.
                cacheJobs.values.toList().forEach { it.join() }
                yield()
                if (mutable.value.profileId != profile || mutable.value.selected != key) return@launch
                if (key.isNotEmpty()) loadCachedChat(key)
                if (mutable.value.connected) {
                    open(key)
                    if (key.isNotEmpty()) refreshCommands(key)
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                if (mutable.value.profileId == profile && mutable.value.selected == key) error(e)
            }
        }
    }

    private suspend fun loadCachedChat(key: String) {
        if (key.isEmpty() || mutable.value.chats[key].hasLoadedHistory()) return
        val profile = mutable.value.profileId
        val cached = withContext(Dispatchers.IO) {
            try { conversationCache.read(profile, key)
            } catch (e: CancellationException) { throw e
            } catch (_: Exception) { null }
        } ?: return
        if (mutable.value.profileId == profile && mutable.value.selected == key &&
            !mutable.value.chats[key].hasLoadedHistory()) {
            val pending = mutable.value.chats[key]?.pending.orEmpty()
            mutable.value = mutable.value.copy(chats = mutable.value.chats + (key to cached.copy(pending = pending)))
        }
    }

    suspend fun open(key: String, full: Boolean = false) =
        withContext(Dispatchers.Main.immediate) { openOnMain(key, full) }

    private suspend fun openOnMain(key: String, full: Boolean) {
        if (full && mutable.value.selected == key) {
            commandGeneration++
            mutable.value = mutable.value.copy(slashCatalog = null, slashLoading = false, slashError = "")
        }
        val activeClient = client ?: return
        val profile = mutable.value.profileId
        loadCachedChat(key)
        if (client !== activeClient || mutable.value.profileId != profile ||
            mutable.value.selected != key || !mutable.value.connected) return
        val session = mutable.value.sessions.find { it.optString("sessionKey") == key } ?: return
        if (!session.optBoolean("bridge")) return
        val old = mutable.value.chats[key] ?: Conversation()
        val p = JSONObject().put("sessionKey", key)
        if (!full && old.leaf.isNotEmpty() && old.sessionId == session.optString("sessionId") &&
            old.instanceId == session.optString("instanceId")) p.put("since", old.leaf)
        val h = activeClient.request("session.open", p)
        if (client !== activeClient || mutable.value.profileId != profile ||
            mutable.value.selected != key) return
        val info = h.optJSONObject("info")
        if (info != null) {
            val current = mutable.value.sessionUi(key)
            val identity = "${info.optString("sessionId")}|${info.optString("instanceId")}"
            if (identity in current.retired) return
            applySessionUi(key, SessionUiReducer.snapshot(current, info, h.optLong("seq")))
        }
        val latest = mutable.value.chats[key] ?: old
        if (full || !p.has("since")) h.put("reset", true)
        updateChat(key, Reducer.history(latest, h))
    }

    private fun updateChat(key: String, chat: Conversation) {
        mutable.value = mutable.value.copy(chats = mutable.value.chats + (key to chat))
        cacheJobs[key]?.cancel()
        val host = mutable.value.profileId
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                delay(700)
                withContext(Dispatchers.IO) { conversationCache.write(host, key, chat) }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                // A disk failure must not terminate the application or its SSH connection.
                if (mutable.value.profileId == host) error(e)
            } finally {
                if (cacheJobs[key] === currentCoroutineContext().job) cacheJobs.remove(key)
            }
        }
        cacheJobs[key] = job
        job.start()
    }

    private fun resync(key: String) {
        if (key != mutable.value.selected) return
        if (resyncJobs[key]?.isActive == true) {
            resyncPending.add(key)
            return
        }
        val c = client ?: return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                open(key, true)
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { if (client === c) error(e)
            } finally {
                if (resyncJobs[key] === currentCoroutineContext().job) {
                    resyncJobs.remove(key)
                    if (resyncPending.remove(key)) resync(key)
                }
            }
        }
        resyncJobs[key] = job
        job.start()
    }

    // Never await RPCs here: the same reader must deliver their replies.
    private fun onEvent(p: JSONObject) {
        val key = p.optString("sessionKey")
        when (p.optString("event")) {
            "sessions.changed" -> {
                sessionMetadataVersion++
                val before = mutable.value.sessions.mergeSessionDelta(
                    p.optJSONArray("added"), p.optJSONArray("updated"), p.optJSONArray("removed"))
                val selected = mutable.value.selected
                val previous =
                    mutable.value.sessions.find { it.optString("sessionKey") == selected }
                applySessions(before.values.toList())
                val current = before[selected]
                if (
                    selected.isNotEmpty() &&
                        current?.optBoolean("bridge") == true &&
                        (previous?.optBoolean("bridge") != true ||
                            previous?.optString("sessionId") != current.optString("sessionId") ||
                            previous?.optString("instanceId") != current.optString("instanceId"))
                )
                    resync(selected)
            }
            "agent.state" -> {
                applySessionUi(key, SessionUiReducer.fallback(mutable.value.sessionUi(key), p.optString("state")))
            }
            "session.event" -> {
                val before = mutable.value
                val result = before.reduceSessionPacket(key, p)
                mutable.value = result.state
                observeState(key, result.state.sessionUi(key).phase)
                if (result.resync) resync(key)
                else result.state.chats[key]?.takeIf { it != before.chats[key] }?.let { updateChat(key, it) }
                if (p.optString("kind") in listOf("session_tree", "session_compact")) resync(key)
            }
            "session.reset" -> {
                val previous = mutable.value.sessionUi(key)
                val identity = JSONObject().put("sessionId", p.opt("sessionId"))
                    .put("instanceId", p.opt("instanceId")).put("bridge", true)
                if (!SessionUiReducer.accepts(previous, identity)) return
                applySessionUi(key, SessionUiReducer.unavailable(SessionUiReducer.metadata(previous, identity)))
                if (key == mutable.value.selected) {
                    if (p.optString("reason") == "reload")
                        captureReloadOutput(key, p.optString("sessionId"), p.optString("instanceId"))
                    resync(key)
                }
            }
            "resync" -> refreshFromEvent(key)
        }
    }

    private fun refreshFromEvent(key: String) {
        val c = client ?: return
        if (key.isEmpty() || key == mutable.value.selected) refreshEventResync = true
        if (refreshEventJob?.isActive == true) return
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                refresh()
                if (client === c && refreshEventResync) {
                    refreshEventResync = false
                    mutable.value.selected.takeIf { it.isNotEmpty() }?.let(::resync)
                }
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) { if (client === c) error(e)
            } finally {
                if (refreshEventJob === currentCoroutineContext().job) refreshEventJob = null
            }
        }
        refreshEventJob = job
        job.start()
    }

    fun dismissReloadOutput(key: String) {
        mutable.value = mutable.value.copy(reloadOutputs = mutable.value.reloadOutputs - key)
    }

    private fun captureReloadOutput(key: String, sessionId: String, instanceId: String) {
        val c = client ?: return
        val profile = mutable.value.profileId
        // The reset identity arrives before sessions.changed. During socket replacement
        // the list may still describe a temporarily unavailable bridge without IDs.
        if (!reloadIdentityMatches(mutable.value.sessionUi(key), sessionId, instanceId)) return
        val token = UUID.randomUUID().toString()
        reloadCapture.capture(key, c, sessionId, token, current = {
            client === c && mutable.value.profileId == profile &&
                mutable.value.reloadOutputs[key]?.requestId == token &&
                reloadIdentityMatches(mutable.value.sessionUi(key), sessionId, instanceId)
        }) { phase, text ->
            mutable.value = mutable.value.copy(reloadOutputs = mutable.value.reloadOutputs +
                (key to ReloadOutput(sessionId, token, phase, text)))
        }
    }

    fun refreshCommands(key: String) {
        val activeClient = client ?: return
        val profile = mutable.value.profileId
        val generation = commandGeneration
        val session = mutable.value.sessions.find { it.optString("sessionKey") == key }
        val sessionId = session?.optString("sessionId")
        val instanceId = session?.optString("instanceId")
        fun current() = commandGeneration == generation && client === activeClient && mutable.value.profileId == profile &&
            mutable.value.selected == key && mutable.value.sessions.find {
                it.optString("sessionKey") == key }?.let {
                    it.optString("sessionId") == sessionId && it.optString("instanceId") == instanceId } == true
        catalog.refresh(activeClient, CatalogTarget(activeClient, profile, generation, key, sessionId, instanceId),
            supportsSlash(session), ::current, { update ->
                mutable.value = when (update) {
                    CommandCatalog.Update.Unsupported -> mutable.value.copy(slashError = "PCのこのPiで /reload を1回実行してください")
                    CommandCatalog.Update.Loading -> mutable.value.copy(slashLoading = true, slashError = "")
                    is CommandCatalog.Update.Loaded -> mutable.value.copy(slashCatalog = update.catalog)
                    CommandCatalog.Update.Failed -> mutable.value.copy(slashError = "候補を更新できません。「再取得」で試してください")
                    CommandCatalog.Update.Finished -> mutable.value.copy(slashLoading = false)
                }
            }) { refreshCommands(key) }
    }

    fun send(key: String, text: String, images: List<JSONObject>, delivery: String): Boolean {
        val sendingClient = client ?: return false
        val sendingProfile = mutable.value.profileId
        val session = mutable.value.sessions.find { it.optString("sessionKey") == key }
        val command = text.startsWith("/")
        if (command) {
            val reason = when {
                !supportsSlash(session) -> "PCのこのPiで /reload を1回実行してください"
                images.isNotEmpty() -> "コマンドに画像は添付できません"
                mutable.value.sessionUi(key).working ->
                    "コマンドは実行が完了してから送信してください"
                else -> null
            }
            if (reason != null) { error(IllegalStateException(reason)); return false }
        }
        val id = UUID.randomUUID().toString()
        val old = mutable.value.chats[key] ?: Conversation()
        val draft = JSONObject().put("clientMsgId", id).put("text", text).put("status", "送信中")
        if (!command) updateChat(key, old.copy(pending = old.pending + draft))
        else mutable.value = mutable.value.copy(commandNotice = "コマンドを送信中…")
        scope.launch {
            try {
                val response = sendingClient.request(
                    "session.send",
                    JSONObject()
                        .put("sessionKey", key)
                        .put("text", text)
                        .put("images", JSONArray(images))
                        .put("deliverAs", delivery)
                        .put("clientMsgId", id)
                        .put("expectedSessionId", mutable.value.sessionUi(key).sessionId.takeIf { it.isNotEmpty() }),
                )
                if (client !== sendingClient || mutable.value.profileId != sendingProfile) return@launch
                if (command) {
                    if (mutable.value.selected == key) mutable.value = mutable.value.copy(
                        commandNotice = response.optString("message", "コマンドを受け付けました"))
                    refresh()
                    return@launch
                }
                val now = mutable.value.chats[key] ?: old
                updateChat(key, now.withPendingStatus(id, "受付済み"))
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                if (client !== sendingClient || mutable.value.profileId != sendingProfile) return@launch
                error(e)
                if (command) {
                    if (mutable.value.selected == key) mutable.value = mutable.value.copy(
                        commandNotice = "コマンドの完了を確認できません。自動では再送しません")
                    return@launch
                }
                val now = mutable.value.chats[key] ?: old
                updateChat(key, now.withPendingStatus(id, "未確認: 自動再送しません"))
            }
        }
        return true
    }

    fun abort(key: String) {
        val c = client ?: return
        val execution = mutable.value.sessionUi(key)
        if (!execution.canAbort) return
        scope.launch {
            if (client !== c || !mutable.value.sessionUi(key).canAbort) return@launch
            runCatching { c.request("session.abort", JSONObject().put("sessionKey", key)
                .put("expectedSessionId", execution.sessionId)) }
                .onFailure { error(it) }
        }
    }

    suspend fun terminalRead(key: String) = terminalControl.read(key)

    fun terminalKeys(key: String, keys: List<String>) = terminalControl.keys(key, keys)

    fun terminalInput(key: String, text: String) = terminalControl.input(key, text)

    companion object {
        @Volatile private var instance: BridgeStore? = null

        fun get(context: Context): BridgeStore =
            instance
                ?: synchronized(this) {
                    instance ?: BridgeStore(context.applicationContext).also { instance = it }
                }
    }
}
