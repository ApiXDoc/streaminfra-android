# streaminfra-android

Android SDK (Kotlin, Java-friendly) for StreamInfra — watch live streams, chat, audio rooms.

## Install (source module for now; Maven/JitPack coming)

```bash
git clone https://github.com/ApiXDoc/streaminfra-android.git
```
`settings.gradle`: `include(":streaminfra-android")` → `implementation(project(":streaminfra-android"))`
or copy `src/main/java/com/streaminfra/StreamInfraRoom.kt` into your app (only dep: OkHttp).

## Usage — Kotlin

```kotlin
val room = StreamInfraRoom(
    streamUrl = "https://YOUR-WORKER/stream/TENANT/CHANNEL",
    chatUrl   = "wss://YOUR-WORKER/chat/TENANT/CHANNEL",
    audioUrl  = "wss://YOUR-WORKER/audio/TENANT/CHANNEL", // audio rooms only
)
room.setListener(object : StreamInfraRoom.Listener() {
    override fun onChat(m: StreamInfraRoom.ChatMessage) { render(m) }
    override fun onViewers(n: Int) { counter.text = "$n" }
})
room.connect()
room.sendChat("hello", "mike")

// video — Media3 ExoPlayer plays the endless WebM stream
val player = ExoPlayer.Builder(context).build()
player.setMediaItem(MediaItem.fromUri(room.streamUrl!!))
player.prepare(); player.play()
```

## Usage — Java

```java
StreamInfraRoom room = new StreamInfraRoom(streamUrl, chatUrl, audioUrl);
room.setListener(new StreamInfraRoom.Listener() {
    @Override public void onChat(StreamInfraRoom.ChatMessage m) { render(m); }
});
room.connect();
```

## Audio room

```java
room.joinAudio("mike");            // speaker
room.sendAudioChunk(opusBytes);    // feed MediaRecorder/AudioRecord output
room.listenAudio();                // or listener only
// speaker audio arrives via onSpeakerAudio(speakerId, chunk) → decode/play
```

## Realtime bus (presence · DMs · custom events)

```java
room.connect("riya");                    // named presence
// callbacks: onUsers(roster), onJoin(id,user), onLeave(id), onDM(from,json), onEvent(type,json)
room.sendEvent("typing");                              // any custom type ≤32 chars
room.sendDM(otherClientId, new JSONObject().put("text","hi"));
```
