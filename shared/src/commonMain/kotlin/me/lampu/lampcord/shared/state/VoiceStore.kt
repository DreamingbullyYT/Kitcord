package me.lampu.lampcord.shared.state

import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.serialization.json.*
import me.lampu.lampcord.shared.api.ChannelApi
import me.lampu.lampcord.shared.gateway.*
import me.lampu.lampcord.shared.model.*
import me.lampu.lampcord.shared.voice.notifyIncomingCall
import me.lampu.lampcord.shared.voice.startVoiceSession
import me.lampu.lampcord.shared.voice.stopVoiceSession
import me.lampu.lampcord.shared.sounds.AppSound
import me.lampu.lampcord.shared.sounds.playAppSound

class VoiceStore(
    private val gatewayManager: GatewayManager,
    private val voiceGatewayManager: VoiceGatewayManager,
    private val channelApi: ChannelApi,
    private val userStore: UserStore,
    private val guildStore: GuildStore,
    private val settingsStore: SettingsStore,
    private val json: Json,
    private val scope: CoroutineScope,
    private val readStateStore: ReadStateStore
) : GatewayEventHandler {
    override val supportedEvents = setOf("VOICE_STATE_UPDATE", "VOICE_SERVER_UPDATE", "CALL_CREATE", "CALL_UPDATE", "CALL_DELETE", "READY_SUPPLEMENTAL", "GUILD_CREATE", "GUILD_DELETE",
        "STREAM_CREATE", "STREAM_SERVER_UPDATE", "STREAM_UPDATE", "STREAM_DELETE")
    var currentVoiceState by mutableStateOf<VoiceState?>(null)
        private set
    var activeChannel by mutableStateOf<Channel?>(null)
        private set
    var connection by mutableStateOf(VoiceConnectionStatus())
        private set
    val isVoiceConnected get() = connection.phase == VoicePhase.CONNECTED || connection.phase == VoicePhase.SECURE
    var voiceConnectionDuration by mutableStateOf(0L)
        private set
    var error by mutableStateOf<String?>(null)
    var selfMuted by mutableStateOf(false)
        private set
    var selfDeafened by mutableStateOf(false)
        private set
    var speakerEnabled by mutableStateOf(false)
        private set
    var cameraEnabled by mutableStateOf(false)
        private set
    var isVoiceChatTextVisible by mutableStateOf(false)
    val voiceStates = mutableStateMapOf<String, SnapshotStateMap<String, VoiceState>>()
    val calls = mutableStateMapOf<String, List<String>>()
    var incomingChannelId by mutableStateOf<String?>(null)
        private set
    /** Latest camera frame per participant of the joined call. */
    val videoFrames get() = voiceGatewayManager.videoFrames
    /** Platform encoders listen for PLI requests from the active camera or Go Live RTC session. */
    val videoKeyframeRequests get() = voiceGatewayManager.videoKeyframeRequests
    /** Current publisher RTC status; separate from the parent voice connection. */
    val publisherStatus get() = voiceGatewayManager.publisherStatus
    val streamFrame get() = voiceGatewayManager.streamFrame
    /** Key of the Go Live stream being watched, see [streamKey]. */
    var watchedStream by mutableStateOf<String?>(null)
        private set
    var streamConnection by mutableStateOf(VoiceConnectionStatus())
        private set
    var streamPaused by mutableStateOf(false)
        private set
    private var streamServerId: String? = null
    private var streamRtcChannelId: String? = null
    private var streamServer: Pair<String, String>? = null
    private var connectedStream: Pair<String, String>? = null
    var screenShareEnabled by mutableStateOf(false)
        private set
    var screenShareConnection by mutableStateOf(VoiceConnectionStatus())
        private set
    private var publishingStreamKey: String? = null
    private var publishingServerId: String? = null
    private var publishingRtcChannelId: String? = null
    private var publishingServer: Pair<String, String>? = null
    private var connectedPublisher: Pair<String, String>? = null
    private var server: VoiceServerUpdate? = null
    private var connectedServer: VoiceServerUpdate? = null
    private var joinTimeout: Job? = null
    private var timer: Job? = null
    private var ringJob: Job? = null
    private var outgoing = false

    init {
        scope.launch {
            snapshotFlow { incomingChannelId }.collectLatest { channel ->
                runCatching { notifyIncomingCall(channel.takeUnless { settingsStore.userSettings?.status == "dnd" }) }
                if (channel != null) { delay(30_000); incomingChannelId = null }
            }
        }
        scope.launch {
            voiceGatewayManager.status.collect { status ->
                if (status.channelId != activeChannel?.id) return@collect
                connection = status
                if (status.phase == VoicePhase.FAILED) {
                    fail(status.error ?: "Voice connection failed")
                } else if (isVoiceConnected) {
                    joinTimeout?.cancel()
                    if (timer == null) timer = scope.launch {
                        val started = kotlin.time.TimeSource.Monotonic.markNow()
                        while (isActive) { voiceConnectionDuration = started.elapsedNow().inWholeSeconds; delay(1000) }
                    }
                }
            }
        }
        scope.launch {
            voiceGatewayManager.streamStatus.collect { status ->
                if (status.channelId != watchedStream) return@collect
                streamConnection = status
                if (status.phase == VoicePhase.FAILED) {
                    stopWatchingStream()
                    error = status.error ?: "Could not watch the stream."
                }
            }
        }
        scope.launch {
            voiceGatewayManager.publisherStatus.collect { status ->
                if (status.channelId != publishingStreamKey) return@collect
                screenShareConnection = status
                if (status.phase == VoicePhase.FAILED) {
                    stopScreenShareLocal()
                    error = status.error ?: "Could not start screen sharing."
                }
            }
        }
    }

    fun streamKey(channel: Channel, userId: String) =
        if (channel.guild_id != null) "guild:${channel.guild_id}:${channel.id}:$userId" else "call:${channel.id}:$userId"

    /** Starts watching [userId]'s Go Live stream in the joined call. */
    fun watchStream(userId: String) {
        val channel = activeChannel ?: return
        val key = streamKey(channel, userId)
        if (watchedStream == key) return
        stopWatchingStream()
        watchedStream = key
        streamConnection = VoiceConnectionStatus(key, VoicePhase.CONNECTING)
        scope.launch { gatewayManager.sendPayload(GatewayPayload(op = 20, d = buildJsonObject { put("stream_key", key) })) }
    }

    fun stopWatchingStream() {
        val key = watchedStream ?: return
        stopStreamLocal()
        scope.launch { gatewayManager.sendPayload(GatewayPayload(op = 19, d = buildJsonObject { put("stream_key", key) })) }
    }

    private fun stopStreamLocal() {
        watchedStream = null
        streamServerId = null
        streamRtcChannelId = null
        streamServer = null
        connectedStream = null
        streamPaused = false
        streamConnection = VoiceConnectionStatus()
        voiceGatewayManager.stopStream()
    }

    private fun connectStream() {
        val key = watchedStream ?: return
        val rtcServerId = streamServerId ?: return
        val rtcChannelId = streamRtcChannelId ?: return
        val (endpoint, token) = streamServer ?: return
        val state = currentVoiceState ?: return
        if (state.session_id.isEmpty() || connectedStream == streamServer) return
        connectedStream = streamServer
        voiceGatewayManager.watchStream(endpoint, rtcServerId, rtcChannelId, key, state.user_id, state.session_id, token)
    }

    /** Requests the separate Go Live RTC/DAVE session for our own screen. */
    fun startScreenShare() {
        val channel = activeChannel ?: return
        if (!isVoiceConnected) {
            error = "Join a voice call before sharing your screen."
            return
        }
        val userId = userStore.currentUser.value?.id ?: return
        val key = streamKey(channel, userId)
        if (screenShareEnabled && publishingStreamKey == key) return
        stopScreenShare()
        publishingStreamKey = key
        screenShareEnabled = true
        screenShareConnection = VoiceConnectionStatus(key, VoicePhase.CONNECTING)
        currentVoiceState = currentVoiceState?.copy(self_stream = true)
        scope.launch {
            gatewayManager.sendPayload(GatewayPayload(op = 18, d = buildJsonObject {
                put("type", if (channel.guild_id == null) "call" else "guild")
                put("guild_id", channel.guild_id)
                put("channel_id", channel.id)
            }))
        }
    }

    fun stopScreenShare() {
        val key = publishingStreamKey ?: return
        stopScreenShareLocal()
        scope.launch {
            gatewayManager.sendPayload(GatewayPayload(op = 19, d = buildJsonObject { put("stream_key", key) }))
        }
    }

    private fun stopScreenShareLocal() {
        publishingStreamKey = null
        publishingServerId = null
        publishingRtcChannelId = null
        publishingServer = null
        connectedPublisher = null
        screenShareEnabled = false
        screenShareConnection = VoiceConnectionStatus()
        voiceGatewayManager.stopScreenShare()
        currentVoiceState = currentVoiceState?.copy(self_stream = false)
    }

    fun sendScreenFrame(frame: ByteArray, timestamp90k: Int): Boolean =
        voiceGatewayManager.sendScreenFrame(frame, timestamp90k)

    fun sendScreenAudio(pcm: ShortArray): Boolean =
        voiceGatewayManager.sendScreenAudio(pcm)

    private fun connectPublisher() {
        val key = publishingStreamKey ?: return
        val rtcServerId = publishingServerId ?: return
        val rtcChannelId = publishingRtcChannelId ?: return
        val (endpoint, token) = publishingServer ?: return
        val state = currentVoiceState ?: return
        if (state.session_id.isEmpty() || connectedPublisher == publishingServer) return
        connectedPublisher = publishingServer
        voiceGatewayManager.startScreenShare(
            endpoint, rtcServerId, rtcChannelId, key, state.user_id, state.session_id, token
        )
    }

    fun connectToVoice(channel: Channel, ring: Boolean = false) {
        if (channel.type !in listOf(1, 2, 3)) {
            error = "Only server voice channels and DM calls support DAVE here. Stage channels are not supported."
            return
        }
        if (userStore.currentUser.value == null || channel.id.toULongOrNull() == null) return
        if (activeChannel?.id == channel.id) return
        disconnectFromVoice()
        error = null
        try { startVoiceSession() } catch (_: Exception) {
            error = "Microphone access is unavailable. Allow microphone permission and start the call while the app is open."
            return
        }
        activeChannel = channel
        readStateStore.setVoiceChannel(channel.id)
        currentVoiceState = null
        server = null
        connectedServer = null
        outgoing = ring && channel.guild_id == null
        awaitConnection(channel)
        voiceGatewayManager.setMuted(selfMuted, selfDeafened)
        voiceGatewayManager.setSpeaker(speakerEnabled)
        gatewayManager.sendVoiceStateUpdate(channel.guild_id, channel.id, selfMuted, selfDeafened)
        if (incomingChannelId == channel.id) {
            incomingChannelId = null
            scope.launch { channelApi.stopRinging(channel.id) }
        }
    }

    private fun awaitConnection(channel: Channel) {
        connection = VoiceConnectionStatus(channel.id, VoicePhase.CONNECTING)
        joinTimeout?.cancel()
        joinTimeout = scope.launch {
            delay(45_000)
            if (activeChannel?.id == channel.id && !isVoiceConnected) fail("Joining voice timed out. Check your channel permissions and network.")
        }
    }

    fun disconnectFromVoice(fallbackGuildId: String? = null) {
        val channel = activeChannel
        if (channel != null) {
            gatewayManager.sendVoiceStateUpdate(channel.guild_id ?: fallbackGuildId, null, true, true)
            if (outgoing && channel.guild_id == null) scope.launch { channelApi.stopRinging(channel.id, all = true) }
        }
        stopLocal()
    }

    private fun stopLocal() {
        cameraEnabled = false
        voiceGatewayManager.setCameraEnabled(false)
        stopScreenShareLocal()
        stopStreamLocal()
        activeChannel?.let { channel -> userStore.currentUser.value?.id?.let { voiceStates[channel.guild_id ?: "@me"]?.remove(it) } }
        activeChannel = null
        readStateStore.setVoiceChannel(null)
        currentVoiceState = null
        server = null
        connectedServer = null
        outgoing = false
        joinTimeout?.cancel(); joinTimeout = null
        ringJob?.cancel(); ringJob = null
        timer?.cancel(); timer = null
        voiceConnectionDuration = 0
        voiceGatewayManager.disconnect()
        stopVoiceSession()
        connection = VoiceConnectionStatus()
    }

    private fun fail(message: String) { disconnectFromVoice(); error = message }

    fun toggleVoiceMute() {
        selfMuted = !selfMuted
        updateMute()
    }

    fun toggleVoiceDeaf() {
        selfDeafened = !selfDeafened
        updateMute()
    }

    fun setCameraTransmissionEnabled(enabled: Boolean) {
        if (enabled && !isVoiceConnected) {
            error = "Join a voice call before enabling your camera."
            return
        }
        cameraEnabled = enabled
        voiceGatewayManager.setCameraEnabled(enabled)
        currentVoiceState = currentVoiceState?.copy(self_video = enabled)
        activeChannel?.let {
            gatewayManager.sendVoiceStateUpdate(it.guild_id, it.id, selfMuted, selfDeafened, enabled)
        }
    }

    fun sendCameraFrame(frame: ByteArray, timestamp90k: Int): Boolean =
        voiceGatewayManager.sendCameraFrame(frame, timestamp90k)

    private fun updateMute() {
        voiceGatewayManager.setMuted(selfMuted || currentVoiceState?.mute == true || currentVoiceState?.suppress == true,
            selfDeafened || currentVoiceState?.deaf == true)
        currentVoiceState = currentVoiceState?.copy(self_mute = selfMuted, self_deaf = selfDeafened, self_video = cameraEnabled)
        activeChannel?.let { gatewayManager.sendVoiceStateUpdate(it.guild_id, it.id, selfMuted, selfDeafened, cameraEnabled) }
    }

    fun toggleSpeaker() {
        speakerEnabled = !speakerEnabled
        voiceGatewayManager.setSpeaker(speakerEnabled)
    }

    fun declineCall(channelId: String) {
        if (incomingChannelId == channelId) incomingChannelId = null
        scope.launch { if (!channelApi.stopRinging(channelId)) error = "Could not decline the call. Please retry." }
    }

    fun requestCall(channel: Channel) {
        if (channel.type == 1 || channel.type == 3) scope.launch {
            gatewayManager.sendPayload(GatewayPayload(op = 13, d = buildJsonObject { put("channel_id", channel.id) }))
        }
    }

    override fun handleEvent(type: String, data: JsonElement?) {
        val value = data as? JsonObject ?: return
        when (type) {
            "VOICE_STATE_UPDATE" -> stateUpdate(json.decodeFromJsonElement(value))
            "VOICE_SERVER_UPDATE" -> {
                val update = json.decodeFromJsonElement<VoiceServerUpdate>(value)
                val channel = activeChannel ?: return
                if (update.guild_id != channel.guild_id || (update.channel_id != null && update.channel_id != channel.id)) return
                server = update
                if (update.endpoint == null) {
                    connectedServer = null
                    voiceGatewayManager.disconnect()
                    awaitConnection(channel)
                } else connectGateway()
            }
            "CALL_CREATE", "CALL_UPDATE" -> {
                val id = value["channel_id"]?.jsonPrimitive?.contentOrNull ?: return
                val ringing = value["ringing"]?.jsonArray?.map { it.jsonPrimitive.content } ?: calls[id].orEmpty()
                calls[id] = ringing
                value["voice_states"]?.jsonArray?.forEach { stateUpdate(json.decodeFromJsonElement(it), snapshot = true) }
                val self = userStore.currentUser.value?.id
                if (self in ringing && activeChannel?.id != id) incomingChannelId = id
                else if (incomingChannelId == id) incomingChannelId = null
            }
            "CALL_DELETE" -> {
                val id = value["channel_id"]?.jsonPrimitive?.contentOrNull ?: return
                calls.remove(id)
                if (incomingChannelId == id) incomingChannelId = null
                voiceStates["@me"]?.entries?.filter { it.value.channel_id == id }?.forEach { voiceStates["@me"]?.remove(it.key) }
                if (activeChannel?.id == id) stopLocal()
            }
            "STREAM_CREATE", "STREAM_UPDATE" -> {
                val key = value["stream_key"]?.jsonPrimitive?.contentOrNull ?: return
                if (key == watchedStream) {
                    streamPaused = value["paused"]?.jsonPrimitive?.booleanOrNull == true
                    value["rtc_server_id"]?.jsonPrimitive?.contentOrNull?.let { streamServerId = it }
                    value["rtc_channel_id"]?.jsonPrimitive?.contentOrNull?.let { streamRtcChannelId = it }
                    connectStream()
                }
                if (key == publishingStreamKey) {
                    value["rtc_server_id"]?.jsonPrimitive?.contentOrNull?.let { publishingServerId = it }
                    value["rtc_channel_id"]?.jsonPrimitive?.contentOrNull?.let { publishingRtcChannelId = it }
                    connectPublisher()
                }
            }
            "STREAM_SERVER_UPDATE" -> {
                val key = value["stream_key"]?.jsonPrimitive?.contentOrNull ?: return
                val endpoint = value["endpoint"]?.jsonPrimitive?.contentOrNull
                if (key == watchedStream) {
                    if (endpoint == null) {
                        streamServer = null
                        connectedStream = null
                        voiceGatewayManager.stopStream()
                    } else {
                        streamServer = endpoint to (value["token"]?.jsonPrimitive?.contentOrNull ?: return)
                        connectStream()
                    }
                }
                if (key == publishingStreamKey) {
                    if (endpoint == null) {
                        publishingServer = null
                        connectedPublisher = null
                        voiceGatewayManager.stopScreenShare()
                    } else {
                        publishingServer = endpoint to (value["token"]?.jsonPrimitive?.contentOrNull ?: return)
                        connectPublisher()
                    }
                }
            }
            "STREAM_DELETE" -> {
                val key = value["stream_key"]?.jsonPrimitive?.contentOrNull ?: return
                val reason = value["reason"]?.jsonPrimitive?.contentOrNull
                if (key == watchedStream) {
                    stopStreamLocal()
                    if (reason != null && reason != "user_requested" && reason != "stream_ended") {
                        error = "The stream is no longer available ($reason)."
                    }
                }
                if (key == publishingStreamKey) {
                    stopScreenShareLocal()
                    if (reason != null && reason != "user_requested" && reason != "stream_ended") {
                        error = "Screen sharing stopped ($reason)."
                    }
                }
            }
            "READY_SUPPLEMENTAL" -> seedGuilds(value)
            "GUILD_CREATE" -> seedGuild(value)
            "GUILD_DELETE" -> {
                val id = value["id"]?.jsonPrimitive?.contentOrNull ?: return
                voiceStates.remove(id)
                if (activeChannel?.guild_id == id) disconnectFromVoice()
            }
        }
    }

    fun handleReady(data: JsonObject) {
        stopLocal()
        voiceStates.clear(); calls.clear(); incomingChannelId = null
        seedGuilds(data)
    }

    private fun seedGuilds(data: JsonObject) {
        data["guilds"]?.jsonArray?.forEach { seedGuild(it.jsonObject) }
    }

    private fun seedGuild(guild: JsonObject) {
        val id = guild["id"]?.jsonPrimitive?.content ?: return
        guild["voice_states"]?.jsonArray?.forEach { raw ->
            val state = json.decodeFromJsonElement<VoiceState>(raw).copy(guild_id = id)
            stateUpdate(state, snapshot = true)
        }
    }

    private fun stateUpdate(state: VoiceState, snapshot: Boolean = false) {
        val map = voiceStates.getOrPut(state.guild_id ?: "@me") { mutableStateMapOf() }
        if (state.channel_id == null) map.remove(state.user_id) else map[state.user_id] = state
        state.member?.let { member -> state.guild_id?.let { userStore.cacheMember(it, state.user_id, member) } }
        if (snapshot || state.user_id != userStore.currentUser.value?.id) return
        val desired = activeChannel ?: return
        val previous = currentVoiceState
        if (state.channel_id == null) {
            if (previous != null && state.session_id == previous.session_id) stopLocal()
            return
        }
        if (previous != null && previous.session_id != state.session_id) {
            stopLocal(); error = "The call moved to another device."
            return
        }
        if (state.channel_id != desired.id) {
            // A move can arrive before the first self state was captured (e.g. when
            // the READY snapshot omitted self); still follow it instead of dropping it.
            val moved = guildStore.allGuildChannels.value[state.channel_id] ?: Channel(state.channel_id, 2, state.guild_id)
            activeChannel = moved
            readStateStore.setVoiceChannel(moved.id)
            stopScreenShareLocal()
            stopStreamLocal()
            connectedServer = null
            voiceGatewayManager.disconnect()
            awaitConnection(moved)
        }
        currentVoiceState = state
        selfMuted = state.self_mute
        selfDeafened = state.self_deaf
        voiceGatewayManager.setMuted(selfMuted || state.mute || state.suppress, selfDeafened || state.deaf)
        connectGateway()
        if (outgoing && ringJob == null) {
            val channelId = state.channel_id
            ringJob = scope.launch {
                if (!channelApi.ringCall(channelId)) {
                    error = "Connected, but could not ring the recipients. They can still join the call."
                }
                delay(30_000)
                if (activeChannel?.id == channelId) channelApi.stopRinging(channelId, all = true)
            }
        }
    }

    private fun connectGateway() {
        val channel = activeChannel ?: return
        val state = currentVoiceState ?: return
        val update = server ?: return
        val endpoint = update.endpoint ?: return
        if (state.channel_id != channel.id || state.session_id.isEmpty() || update == connectedServer) return
        connectedServer = update
        voiceGatewayManager.connect(endpoint, channel.guild_id ?: channel.id, channel.id, state.user_id, state.session_id, update.token)
    }

    fun clear() {
        stopLocal()
        voiceStates.clear(); calls.clear(); incomingChannelId = null; error = null
        selfMuted = false; selfDeafened = false; speakerEnabled = false
    }
}
