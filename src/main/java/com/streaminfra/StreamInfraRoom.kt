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
        fun onError(t: Throwable) {}
    }

    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val listeners = CopyOnWriteArrayList<Listener>()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private var ws: WebSocket? = null
    private var audioWs: WebSocket? = null
    @Volatile private var closed = false

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)
    fun setListener(l: Listener) { listeners.clear(); listeners.add(l) }

    private fun emit(f: (Listener) -> Unit) =
        listeners.forEach { runCatching { f(it) } }

    // ---------------- chat + presence ----------------
    fun connect() {
        if (closed) return
        ws = client.newWebSocket(Request.Builder().url(chatUrl).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handleJson(text)
            override fun onFailure(webSocket: WebSocket, t: Throwable, r: Response?) = scheduleReconnect { connect() }
            override fun onClosed(webSocket: WebSocket, c: Int, r: String) { if (!closed) scheduleReconnect { connect() } }
        })
    }

    fun sendChat(text: String, user: String = "anon") {
        ws?.send(JSONObject().put("type", "chat").put("user", user).put("text", text).toString())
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
                    emit { it.onLive(m.optBoolean("live")) }
                    emit { it.onViewers(m.optInt("viewers")) }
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
                "error" -> emit { it.onError(Exception(m.optString("error"))) }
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
