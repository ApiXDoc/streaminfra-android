package com.streaminfra

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * StreamInfra Android SDK — watch live streams + chat + audio rooms.
 *
 * Video playback: feed [streamUrl] into Media3 ExoPlayer:
 *   player.setMediaItem(MediaItem.fromUri(room.streamUrl))
 *
 * Chat + presence + audio rooms use a lightweight WebSocket.
 * Java-friendly: no coroutines — plain listener callbacks on the main dispatcher.
 *
 * ```java
 * StreamInfraRoom room = new StreamInfraRoom(streamUrl, chatUrl, audioUrl);
 * room.setListener(new StreamInfraRoom.Listener() { ... });
 * room.connect();
 * room.sendChat("hi", "mike");
 * ```
 */
class StreamInfraRoom(
    /** GET endless WebM live stream — feed to ExoPlayer. Null for audio-only rooms. */
    @JvmField val streamUrl: String?,
    /** WSS chat+presence endpoint (/chat/t/c). */
    @JvmField val chatUrl: String,
    /** WSS audio room endpoint (/audio/t/c). Null if not an audio room. */
    @JvmField val audioUrl: String? = null,
) {

    data class ChatMessage(val user: String, val text: String, val ts: Long)
    data class Speaker(val id: String, val name: String)
    data class RosterUser(val id: String, val user: String)

    interface Listener {
        fun onChat(msg: ChatMessage) {}
        fun onViewers(n: Int) {}
        fun onLive(live: Boolean) {}
        fun onHistory(msgs: List<ChatMessage>) {}
        fun onSpeakers(list: List<Speaker>) {}
        fun onSpeakerJoin(s: Speaker) {}
        fun onSpeakerLeave(id: String) {}
        fun onJoinedAudio(speakerId: String) {}
        /** Audio frame from a remote speaker: speakerId + WebM/Opus bytes. Feed to your player. */
        fun onSpeakerAudio(speakerId: String, chunk: ByteArray) {}
        // ---- realtime bus ----
        /** Full presence roster (from hello) + your own clientId on [StreamInfraRoom.clientId]. */
        fun onUsers(list: List<RosterUser>) {}
        fun onJoin(id: String, user: String) {}
        fun onLeave(id: String) {}
        /** Private message addressed to you. */
        fun onDM(from: String?, json: JSONObject) {}
        /** Any custom event type sent via sendEvent — typing, gifts, game state… */
        fun onEvent(type: String, json: JSONObject) {}
        fun onError(t: Throwable) {}
    }

    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var ws: WebSocket? = null
    private var audioWs: WebSocket? = null
    @Volatile private var closed = false

    /** Your client id — set after connect/hello. */
    @Volatile var clientId: String? = null
        private set
    /** Current presence roster — updated by join/leave events. */
    val users = CopyOnWriteArrayList<RosterUser>()
    private var chatUser = "anon"

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)
    fun setListener(l: Listener) { listeners.clear(); listeners.add(l) }

    private fun emit(f: (Listener) -> Unit) =
        listeners.forEach { runCatching { f(it) } }

    // ---------------- realtime bus: chat + presence + DMs + custom events ----------------
    @JvmOverloads
    fun connect(user: String = "anon") {
        if (closed) return
        chatUser = user
        val sep = if (chatUrl.contains('?')) '&' else '?' // private urls carry ?exp&sig
        val url = "$chatUrl${sep}user=${java.net.URLEncoder.encode(user, "UTF-8")}"
        ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handleJson(text)
            override fun onFailure(webSocket: WebSocket, t: Throwable, r: Response?) = scheduleReconnect { connect(chatUser) }
            override fun onClosed(webSocket: WebSocket, c: Int, r: String) { if (!closed) scheduleReconnect { connect(chatUser) } }
        })
    }

    @JvmOverloads
    fun sendChat(text: String, user: String = "anon") {
        ws?.send(JSONObject().put("type", "chat").put("user", user).put("text", text).toString())
    }

    /** Broadcast a custom event — all sockets get it via [Listener.onEvent] with from+ts added. Type ≤32 chars. */
    @JvmOverloads
    fun sendEvent(type: String, data: JSONObject = JSONObject()) {
        data.put("type", type)
        ws?.send(data.toString())
    }

    /** Private message to one client id (see [users] roster). */
    @JvmOverloads
    fun sendDM(to: String, data: JSONObject = JSONObject()) {
        data.put("to", to)
        sendEvent("dm", data)
    }

    // ---------------- audio room ----------------
    /** Join audio room as listener. */
    fun listenAudio() = connectAudio("listener", "listener")

    /** Join audio room as speaker. Call [sendAudioChunk] with recorder output. */
    fun joinAudio(name: String) = connectAudio("speaker", name)

    private fun connectAudio(role: String, name: String) {
        val base = audioUrl ?: return
        if (closed) return
        audioWs = client.newWebSocket(
            Request.Builder().url("$base?role=$role&name=${java.net.URLEncoder.encode(name, "UTF-8")}").build(),
            object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) = handleJson(text)
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val b = bytes.toByteArray()
                    if (b.size <= 16) return
                    val id = String(b, 0, 16)
                    emit { it.onSpeakerAudio(id, b.copyOfRange(16, b.size)) }
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, r: Response?) = scheduleReconnect { connectAudio(role, name) }
                override fun onClosed(webSocket: WebSocket, c: Int, r: String) { if (!closed) scheduleReconnect { connectAudio(role, name) } }
            })
    }

    /** Send a raw Opus/WebM chunk (e.g. from MediaRecorder/AudioRecord pipeline). */
    fun sendAudioChunk(chunk: ByteArray) { audioWs?.send(ByteString.of(*chunk)) }

    fun sendAudioChat(text: String, user: String = "anon") {
        audioWs?.send(JSONObject().put("type", "chat").put("user", user).put("text", text).toString())
    }

    // ---------------- protocol ----------------
    private fun handleJson(raw: String) {
        runCatching {
            val m = JSONObject(raw)
            when (m.optString("type")) {
                "hello" -> {
                    clientId = m.optString("id", null)
                    emit { it.onLive(m.optBoolean("live")) }
                    emit { it.onViewers(m.optInt("viewers")) }
                    m.optJSONArray("users")?.let { arr ->
                        users.clear()
                        (0 until arr.length()).forEach { i ->
                            val u = arr.getJSONObject(i)
                            users.add(RosterUser(u.optString("id"), u.optString("user")))
                        }
                        emit { it.onUsers(users.toList()) }
                    }
                    val h = m.optJSONArray("history")?.let { arr ->
                        (0 until arr.length()).map { i ->
                            val c = arr.getJSONObject(i)
                            ChatMessage(c.optString("user"), c.optString("text"), c.optLong("ts"))
                        }
                    } ?: emptyList()
                    emit { it.onHistory(h) }
                    val sp = m.optJSONArray("speakers")?.let { arr ->
                        (0 until arr.length()).map { i ->
                            val s = arr.getJSONObject(i)
                            Speaker(s.optString("id"), s.optString("name"))
                        }
                    } ?: emptyList()
                    if (sp.isNotEmpty()) emit { it.onSpeakers(sp) }
                }
                "chat" -> emit { it.onChat(ChatMessage(m.optString("user"), m.optString("text"), m.optLong("ts"))) }
                "viewers" -> emit { it.onViewers(m.optInt("n")) }
                "live" -> emit { it.onLive(true) }
                "end" -> emit { it.onLive(false) }
                "joined" -> emit { it.onJoinedAudio(m.optString("speakerId")) }
                "speaker_join" -> emit { it.onSpeakerJoin(Speaker(m.optString("id"), m.optString("name"))) }
                "speaker_leave" -> emit { it.onSpeakerLeave(m.optString("id")) }
                "join" -> {
                    users.add(RosterUser(m.optString("id"), m.optString("user")))
                    emit { it.onJoin(m.optString("id"), m.optString("user")) }
                }
                "leave" -> {
                    users.removeAll { u -> u.id == m.optString("id") }
                    emit { it.onLeave(m.optString("id")) }
                }
                "dm" -> emit { it.onDM(m.optString("from", null), m) }
                "error" -> emit { it.onError(Exception(m.optString("error"))) }
                else -> {
                    val t = m.optString("type")
                    if (t.isNotEmpty()) emit { it.onEvent(t, m) }
                }
            }
        }
    }

    private fun scheduleReconnect(f: () -> Unit) {
        if (!closed) executor.schedule(f, 2, TimeUnit.SECONDS)
    }

    fun close() {
        closed = true
        ws?.close(1000, "bye"); audioWs?.close(1000, "bye")
        executor.shutdown()
    }
}
