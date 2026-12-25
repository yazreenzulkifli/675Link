package dev.zanderp.opencfmoto

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Log
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.util.concurrent.ConcurrentHashMap

/**
 * Group voice intercom over Nearby Connections (Bluetooth, P2P_CLUSTER, no internet).
 *
 * Every phone advertises and discovers the same session code, connects to up to 3 (4 in room-test mode)
 * neighbours, and while push-to-talk is held sends 8 kHz mono PCM16 in 20 ms frames.
 * Frames carry (origin id, sequence, hop count) so each phone can relay them onward exactly once,
 * which is how a column of riders reaches further than one Bluetooth hop.
 */
class IntercomManager(context: Context, private val listener: Listener) {

    interface Listener {
        fun onRiders(names: List<String>)
        fun onStatus(text: String)
        fun onTalking(names: Set<String>)
    }

    private val app = context.applicationContext
    private val client: ConnectionsClient = Nearby.getConnectionsClient(app)

    private var serviceId = ""
    private var myName = "Rider"
    private val myId = (System.nanoTime() and 0x7fffffff).toInt()
    private var running = false
    val isRunning: Boolean get() = running

    /** endpointId -> display name (only fully connected neighbours). */
    private val neighbours = ConcurrentHashMap<String, String>()
    private val pending = ConcurrentHashMap<String, String>()
    /** origin id -> display name, last time heard. */
    private val talkers = ConcurrentHashMap<Int, Pair<String, Long>>()
    /** origin id -> last sequence seen, for duplicate suppression. */
    private val lastSeq = ConcurrentHashMap<Int, Int>()

    @Volatile private var pttDown = false
    @Volatile private var seq = 0
    @Volatile private var txCount = 0L
    @Volatile private var rxCount = 0L
    @Volatile private var relayCount = 0L
    @Volatile private var dupCount = 0L
    private var idleTx = 0
    @Volatile private var vadMode = false
    @Volatile private var lowPower = true
    /** Direct links per phone: 3 normally, 4 in room-test mode (5 phones all linked to each other). */
    @Volatile private var maxLinks = DEFAULT_LINKS
    /** Advertised name carries a unique id so two riders with the same name never clash. */
    private val advName get() = "$myName|$myId"
    private fun disp(adv: String) = adv.substringBeforeLast('|')
    private fun idOf(adv: String) = adv.substringAfterLast('|', "0").toIntOrNull() ?: 0
    /** Wind/noise filter (phone DSP + 300 Hz high-pass). Can be flipped live from the screen. */
    @Volatile var windFilter = true
        set(v) { if (field != v) IntercomLog.log("WIND FILTER ${if (v) "ON" else "OFF"} (raw mic when off)"); field = v }
    private var scheduler: java.util.concurrent.ScheduledExecutorService? = null
    private var batteryStartPct = -1
    private var batteryStartAt = 0L
    /** endpointId -> recent round-trip times (ms) from ping/pong. */
    private val rtt = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private var recThread: Thread? = null
    private var track: AudioTrack? = null

    /** @param wifiBoost false = Bluetooth only (low power); true = let Nearby upgrade links to Wi-Fi. */
    fun start(sessionCode: String, name: String, wifiBoost: Boolean = false, roomTest: Boolean = false) {
        if (running) return
        running = true
        lowPower = !wifiBoost
        maxLinks = if (roomTest) ROOM_TEST_LINKS else DEFAULT_LINKS
        IntercomLog.log("LINK LIMIT $maxLinks direct links${if (roomTest) " (room test: 5 phones can all connect)" else ""}")
        serviceId = "dev.zanderp.opencfmoto.intercom." + sessionCode.trim().lowercase()
        myName = name.trim().ifEmpty { "Rider" }.take(MAX_NAME)
        IntercomLog.init(app)
        IntercomLog.log("START name=$myName id=$myId session=$serviceId sdk=${android.os.Build.VERSION.SDK_INT} device=${android.os.Build.MODEL}")
        IntercomLog.log("LINK MODE ${if (wifiBoost) "AUTO (Bluetooth + Wi-Fi upgrade allowed)" else "BLUETOOTH ONLY (low power)"}")
        startPlayback()
        startAdvertising()
        startDiscovery()
        startHousekeeping()
        listener.onStatus("Looking for riders…")
        publishRiders()
    }

    fun stop() {
        IntercomLog.log("STOP links=${neighbours.size} txFrames=$txCount rxFrames=$rxCount relayed=$relayCount dupDropped=$dupCount")
        logBattery("stop")
        scheduler?.shutdownNow(); scheduler = null
        running = false
        pttDown = false
        runCatching { client.stopAdvertising() }
        runCatching { client.stopDiscovery() }
        runCatching { client.stopAllEndpoints() }
        neighbours.clear(); pending.clear(); talkers.clear(); lastSeq.clear()
        recThread?.interrupt(); recThread = null
        runCatching { track?.stop(); track?.release() }
        track = null
        listener.onStatus("Stopped")
        publishRiders()
    }

    /**
     * @param voiceActivated true for open mic: the mic stays on but frames are only sent while
     *   someone is speaking (saves radio/battery in silence). false = hold-to-talk, send everything.
     */
    fun setTalking(down: Boolean, voiceActivated: Boolean = false) {
        if (!running || down == pttDown) return
        vadMode = voiceActivated
        pttDown = down
        IntercomLog.log("${if (voiceActivated) "OPEN MIC" else "PTT"} ${if (down) "DOWN" else "UP"} links=${neighbours.size}")
        if (down) startCapture()
    }

    // ---- Nearby ---------------------------------------------------------------------------

    private fun startAdvertising() {
        val opts = AdvertisingOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .setLowPower(lowPower)
            .build()
        client.startAdvertising(advName, serviceId, lifecycle, opts)
            .addOnSuccessListener { IntercomLog.log("ADVERTISE ok") }
            .addOnFailureListener {
                IntercomLog.log("ADVERTISE FAILED: ${it.message}")
                listener.onStatus("Advertise failed: ${it.message}")
            }
    }

    private fun startDiscovery() {
        val opts = DiscoveryOptions.Builder()
            .setStrategy(Strategy.P2P_CLUSTER)
            .setLowPower(lowPower)
            .build()
        client.startDiscovery(serviceId, discovery, opts)
            .addOnSuccessListener { IntercomLog.log("DISCOVERY ok") }
            .addOnFailureListener {
                IntercomLog.log("DISCOVERY FAILED: ${it.message}")
                listener.onStatus("Scan failed: ${it.message}")
            }
    }

    private val discovery = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(id: String, info: DiscoveredEndpointInfo) {
            if (!running || neighbours.containsKey(id) || pending.containsKey(id)) return
            if (neighbours.size + pending.size >= maxLinks) {
                IntercomLog.log("FOUND ${disp(info.endpointName)} ($id) ignored: link limit $maxLinks")
                return
            }
            // Only the side with the lower name initiates, to avoid both sides requesting at once.
            val initiate = myId > idOf(info.endpointName)
            IntercomLog.log("FOUND ${disp(info.endpointName)} ($id) -> ${if (initiate) "requesting connection" else "waiting for them to connect"}")
            if (initiate) {
                pending[id] = disp(info.endpointName)
                client.requestConnection(advName, id, lifecycle)
                    .addOnFailureListener {
                        pending.remove(id)
                        IntercomLog.log("REQUEST to $id FAILED: ${it.message}")
                    }
            }
        }

        override fun onEndpointLost(id: String) {
            pending.remove(id)
            IntercomLog.log("LOST endpoint $id")
        }
    }

    private val lifecycle = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(id: String, info: ConnectionInfo) {
            if (!running || neighbours.size >= maxLinks) {
                IntercomLog.log("CONNECTION from ${disp(info.endpointName)} ($id) rejected (link limit $maxLinks)")
                client.rejectConnection(id); return
            }
            IntercomLog.log("CONNECTION initiated with ${disp(info.endpointName)} ($id), accepting")
            pending[id] = disp(info.endpointName)
            client.acceptConnection(id, payloads)
        }

        override fun onConnectionResult(id: String, result: ConnectionResolution) {
            val name = pending.remove(id) ?: "Rider"
            IntercomLog.log("CONNECTION result $name ($id): code=${result.status.statusCode} ${result.status.statusMessage ?: ""}")
            if (result.status.statusCode == ConnectionsStatusCodes.STATUS_OK) {
                neighbours[id] = name
                val dropped = lastDropAt.remove(name)
                if (dropped != null) {
                    IntercomLog.log("RECONNECTED $name ($id) after ${(System.currentTimeMillis() - dropped) / 1000}s out of range")
                }
                listener.onStatus("Connected")
                publishRiders()
            } else {
                // Failed attempt (e.g. just out of range): scan again so we retry when they reappear.
                refreshDiscoverySoon(3)
            }
        }

        override fun onBandwidthChanged(id: String, info: com.google.android.gms.nearby.connection.BandwidthInfo) {
            val q = when (info.quality) {
                com.google.android.gms.nearby.connection.BandwidthInfo.Quality.LOW -> "LOW (Bluetooth-class)"
                com.google.android.gms.nearby.connection.BandwidthInfo.Quality.MEDIUM -> "MEDIUM"
                com.google.android.gms.nearby.connection.BandwidthInfo.Quality.HIGH -> "HIGH (Wi-Fi-class)"
                else -> info.quality.toString()
            }
            IntercomLog.log("LINK QUALITY ${neighbours[id] ?: id} ($id): $q")
        }

        override fun onDisconnected(id: String) {
            val gone = neighbours.remove(id)
            rtt.remove(id)
            pending.remove(id)
            IntercomLog.log("DISCONNECTED ${gone ?: "?"} ($id) links left=${neighbours.size} — will search for them again")
            if (gone != null) lastDropAt[gone] = System.currentTimeMillis()
            publishRiders()
            // Discovery keeps running, so the rider is picked up again when back in range. Nearby can
            // keep reporting an old endpoint as "already found", so also restart the scan shortly.
            if (neighbours.isEmpty() && running) listener.onStatus("Looking for riders…")
            refreshDiscoverySoon(2)
        }
    }

    private val payloads = object : PayloadCallback() {
        override fun onPayloadReceived(id: String, payload: Payload) {
            val b = payload.asBytes() ?: return
            if (b.isNotEmpty() && b[0] == CTRL) { handleControl(id, b); return }
            if (b.size < HEADER + 1) return
            val origin = readInt(b, 0)
            val s = readInt(b, 4)
            val hops = b[8].toInt() and 0xff
            if (origin == myId) return
            val prev = lastSeq[origin]
            if (prev != null && s - prev <= 0 && prev - s < 1000) { dupCount++; return } // duplicate / old
            lastSeq[origin] = s
            if (prev != null && s - prev > 1) IntercomLog.log("RX gap: lost ${s - prev - 1} frame(s) from origin $origin")

            val nameLen = b[9].toInt() and 0xff
            val name = String(b, HEADER, nameLen, Charsets.UTF_8)
            val pcmStart = HEADER + nameLen
            val sentAt = readLong(b, 10)
            talkers[origin] = name to System.currentTimeMillis()
            publishTalking()
            runCatching { track?.write(b, pcmStart, b.size - pcmStart) }
            rxCount++
            // One line per second of speech (50 frames) plus the first frame of each burst.
            if (rxCount % 50 == 1L) {
                val age = System.currentTimeMillis() - sentAt
                IntercomLog.log("RX from=$name via=${neighbours[id] ?: id} hops=$hops seq=$s size=${b.size}B age=${age}ms (needs synced clocks) total=$rxCount")
            }

            if (hops + 1 < MAX_HOPS) {
                val others = neighbours.keys.filter { it != id }
                if (others.isNotEmpty()) {
                    b[8] = (hops + 1).toByte()
                    val out = Payload.fromBytes(b)
                    for (e in others) client.sendPayload(e, out)
                    relayCount++
                    if (relayCount % 50 == 1L) IntercomLog.log("RELAY ${name}'s audio to ${others.size} other link(s), hops now ${hops + 1}, total=$relayCount")
                }
            }
        }

        override fun onPayloadTransferUpdate(id: String, update: PayloadTransferUpdate) {}
    }

    // ---- Delay probe + battery ------------------------------------------------------------

    private fun startHousekeeping() {
        batteryStartPct = batteryPct()
        batteryStartAt = System.currentTimeMillis()
        logBattery("start")
        val ex = java.util.concurrent.Executors.newSingleThreadScheduledExecutor()
        scheduler = ex
        ex.scheduleWithFixedDelay({ runCatching { sendPings() } }, 5, 5, java.util.concurrent.TimeUnit.SECONDS)
        ex.scheduleWithFixedDelay({ runCatching { logBattery("tick") } }, 60, 60, java.util.concurrent.TimeUnit.SECONDS)
        // Safety net: while we have free link slots, re-scan every 30 s so a rider who was far away
        // and comes back is always picked up, even if Nearby missed the "found" event.
        ex.scheduleWithFixedDelay({ refreshDiscoverySoon(0, quiet = true) }, 30, 30, java.util.concurrent.TimeUnit.SECONDS)
    }

    private val lastDropAt = ConcurrentHashMap<String, Long>()
    @Volatile private var refreshQueued = false

    /** Restarts scanning so riders that come back into range are reported as found again. */
    private fun refreshDiscoverySoon(delaySec: Long, quiet: Boolean = false) {
        val ex = scheduler ?: return
        if (refreshQueued) return
        refreshQueued = true
        ex.schedule({
            refreshQueued = false
            if (!running || neighbours.size >= maxLinks) return@schedule
            runCatching { client.stopDiscovery() }
            if (!quiet) IntercomLog.log("DISCOVERY refresh (links=${neighbours.size}/$maxLinks)")
            startDiscovery()
        }, delaySec, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun sendPings() {
        if (neighbours.isEmpty()) return
        val m = ByteArray(10)
        m[0] = CTRL; m[1] = PING
        writeLong(m, 2, System.currentTimeMillis())
        for (e in neighbours.keys) client.sendPayload(e, Payload.fromBytes(m))
    }

    private fun handleControl(from: String, b: ByteArray) {
        if (b.size < 10) return
        when (b[1]) {
            PING -> { // bounce it straight back with the sender's own timestamp
                val m = b.copyOf(); m[1] = PONG
                client.sendPayload(from, Payload.fromBytes(m))
            }
            PONG -> {
                val ms = System.currentTimeMillis() - readLong(b, 2)
                val q = rtt.getOrPut(from) { ArrayDeque() }
                synchronized(q) { q.addLast(ms); if (q.size > 6) q.removeFirst() }
                val s = synchronized(q) { q.toList() }
                IntercomLog.log("RTT ${neighbours[from] ?: from}: ${ms}ms round-trip (~${ms / 2}ms one-way) avg=${s.average().toLong()}ms min=${s.min()} max=${s.max()} n=${s.size}")
            }
        }
    }

    private fun batteryPct(): Int {
        val i = app.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = i?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = i?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100) ?: 100
        return if (level < 0) -1 else level * 100 / scale
    }

    private fun logBattery(tag: String) {
        val i = app.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val pct = batteryPct()
        val tempC = (i?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0
        val status = i?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || status == android.os.BatteryManager.BATTERY_STATUS_FULL
        val mins = (System.currentTimeMillis() - batteryStartAt) / 60000.0
        val perHour = if (batteryStartPct >= 0 && pct >= 0 && mins >= 5) String.format(java.util.Locale.US, "%.1f%%/h", (batteryStartPct - pct) / mins * 60) else "n/a (needs 5+ min)"
        IntercomLog.log("BATTERY[$tag] ${pct}% temp=${tempC}C charging=$charging since-start=${batteryStartPct}%→${pct}% in ${String.format(java.util.Locale.US, "%.0f", mins)}min drain=$perHour")
    }

    // ---- Audio ----------------------------------------------------------------------------

    private fun startPlayback() {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build(),
            )
            .setBufferSizeInBytes(maxOf(min, FRAME_BYTES * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().also { it.play() }
    }

    @SuppressLint("MissingPermission")
    private fun startCapture() {
        recThread?.interrupt()
        recThread = Thread {
            val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(min, FRAME_BYTES * 4),
                )
            } catch (e: Exception) {
                IntercomLog.log("MIC error: ${e.message}"); listener.onStatus("Mic unavailable"); return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                IntercomLog.log("MIC not initialized (permission or busy)"); listener.onStatus("Mic unavailable"); rec.release(); return@Thread
            }
            IntercomLog.log("MIC recording started")
            // Layer 1: the phone's own DSP (noise suppression, gain control, echo cancel) if it has them.
            val fx = mutableListOf<android.media.audiofx.AudioEffect>()
            fun tryFx(name: String, avail: Boolean, create: () -> android.media.audiofx.AudioEffect?) {
                if (!avail) { IntercomLog.log("FX $name: not available on this phone"); return }
                runCatching { create() }.getOrNull()?.also { it.enabled = true; fx += it; IntercomLog.log("FX $name: ON") }
                    ?: IntercomLog.log("FX $name: could not enable")
            }
            tryFx("NoiseSuppressor", android.media.audiofx.NoiseSuppressor.isAvailable()) { android.media.audiofx.NoiseSuppressor.create(rec.audioSessionId) }
            tryFx("AutomaticGainControl", android.media.audiofx.AutomaticGainControl.isAvailable()) { android.media.audiofx.AutomaticGainControl.create(rec.audioSessionId) }
            tryFx("EchoCanceler", android.media.audiofx.AcousticEchoCanceler.isAvailable()) { android.media.audiofx.AcousticEchoCanceler.create(rec.audioSessionId) }
            // Layer 2: high-pass filter. Wind/engine rumble sits below ~300 Hz; speech doesn't need it.
            val hp = HighPass(HP_CUTOFF_HZ, RATE)
            var fxOn = true
            IntercomLog.log("WIND FILTER high-pass ${HP_CUTOFF_HZ}Hz, filter is ${if (windFilter) "ON" else "OFF"}")
            val nameBytes = myName.toByteArray(Charsets.UTF_8)
            val pcm = ByteArray(FRAME_BYTES)

            fun sendFrame(frame: ByteArray) {
                val msg = ByteArray(HEADER + nameBytes.size + FRAME_BYTES)
                writeInt(msg, 0, myId)
                writeInt(msg, 4, ++seq)
                msg[8] = 0
                msg[9] = nameBytes.size.toByte()
                writeLong(msg, 10, System.currentTimeMillis())
                System.arraycopy(nameBytes, 0, msg, HEADER, nameBytes.size)
                System.arraycopy(frame, 0, msg, HEADER + nameBytes.size, FRAME_BYTES)
                val p = Payload.fromBytes(msg)
                for (e in neighbours.keys) client.sendPayload(e, p)
                txCount++
                if (txCount % 50 == 1L) IntercomLog.log("TX seq=$seq to ${neighbours.size} link(s) total=$txCount")
            }

            // Voice gate (open mic only): adaptive noise floor, 5-frame pre-roll, 400 ms hangover.
            val preRoll = ArrayDeque<ByteArray>()
            var noiseFloor = 300.0
            var gateOpen = false
            var hang = 0
            var gatedFrames = 0L
            var sentFrames = 0L
            var lastVadLog = System.currentTimeMillis()

            rec.startRecording()
            try {
                while (running && pttDown && !Thread.currentThread().isInterrupted) {
                    var got = 0
                    while (got < FRAME_BYTES) {
                        val n = rec.read(pcm, got, FRAME_BYTES - got)
                        if (n <= 0) return@Thread
                        got += n
                    }
                    val wf = windFilter
                    if (wf != fxOn) { fxOn = wf; fx.forEach { runCatching { it.enabled = wf } } }
                    if (wf) hp.process(pcm)
                    if (neighbours.isEmpty()) {
                        if (++idleTx % 50 == 1) IntercomLog.log("TX skipped: no connected riders")
                        continue
                    }
                    if (!vadMode) { sendFrame(pcm); continue }

                    var sum = 0.0
                    var i = 0
                    while (i < FRAME_BYTES) {
                        val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toInt()
                        sum += s.toDouble() * s
                        i += 2
                    }
                    val rms = Math.sqrt(sum / (FRAME_BYTES / 2))
                    val speaking = rms > maxOf(noiseFloor * 3.0, 600.0)
                    // Layer 3: adaptive floor. Learns quickly in silence; also creeps up (slowly) while
                    // "speaking", so steady wind that keeps tripping the gate is re-learned as background
                    // after a few seconds, while short bursts of real speech barely move it.
                    noiseFloor = if (!speaking) noiseFloor * 0.98 + rms * 0.02
                    else minOf(noiseFloor * 0.997 + rms * 0.003, 4000.0)

                    if (speaking) {
                        if (!gateOpen) {
                            gateOpen = true
                            IntercomLog.log("VOICE start rms=${rms.toInt()} floor=${noiseFloor.toInt()}")
                            while (preRoll.isNotEmpty()) { sendFrame(preRoll.removeFirst()); sentFrames++ }
                        }
                        hang = VAD_HANG_FRAMES
                    }
                    if (gateOpen) {
                        sendFrame(pcm.copyOf()); sentFrames++
                        if (!speaking && --hang <= 0) {
                            gateOpen = false
                            IntercomLog.log("VOICE end (silence) floor=${noiseFloor.toInt()}")
                        }
                    } else {
                        gatedFrames++
                        preRoll.addLast(pcm.copyOf())
                        if (preRoll.size > 5) preRoll.removeFirst()
                    }
                    val now = System.currentTimeMillis()
                    if (now - lastVadLog > 10_000) {
                        lastVadLog = now
                        val total = sentFrames + gatedFrames
                        IntercomLog.log("VAD 10s: sent=$sentFrames gated(silent)=$gatedFrames radio-saved=${if (total > 0) gatedFrames * 100 / total else 0}% floor=${noiseFloor.toInt()}")
                    }
                }
            } finally {
                IntercomLog.log("MIC recording stopped")
                fx.forEach { runCatching { it.release() } }
                runCatching { rec.stop() }
                rec.release()
            }
        }.also { it.isDaemon = true; it.start() }
    }

    /** 2nd-order Butterworth high-pass on 16-bit little-endian PCM, in place. */
    private class HighPass(fc: Double, fs: Int) {
        private val b0: Double; private val b1: Double; private val b2: Double
        private val a1: Double; private val a2: Double
        private var x1 = 0.0; private var x2 = 0.0; private var y1 = 0.0; private var y2 = 0.0

        init {
            val w0 = 2.0 * Math.PI * fc / fs
            val alpha = Math.sin(w0) / (2.0 * 0.7071)
            val c = Math.cos(w0)
            val a0 = 1.0 + alpha
            b0 = (1.0 + c) / 2.0 / a0; b1 = -(1.0 + c) / a0; b2 = b0
            a1 = -2.0 * c / a0; a2 = (1.0 - alpha) / a0
        }

        fun process(pcm: ByteArray) {
            var i = 0
            while (i + 1 < pcm.size) {
                val x = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xff)).toShort().toDouble()
                val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
                x2 = x1; x1 = x; y2 = y1; y1 = y
                val o = y.coerceIn(-32768.0, 32767.0).toInt()
                pcm[i] = o.toByte(); pcm[i + 1] = (o shr 8).toByte()
                i += 2
            }
        }
    }

    // ---- UI helpers -----------------------------------------------------------------------

    private fun publishRiders() = listener.onRiders(neighbours.values.sorted())

    private fun publishTalking() {
        val now = System.currentTimeMillis()
        listener.onTalking(talkers.values.filter { now - it.second < 600 }.map { it.first }.toSet())
    }

    private fun writeInt(b: ByteArray, o: Int, v: Int) {
        for (i in 0..3) b[o + i] = (v ushr (24 - 8 * i)).toByte()
    }
    private fun readInt(b: ByteArray, o: Int): Int {
        var r = 0
        for (i in 0..3) r = (r shl 8) or (b[o + i].toInt() and 0xff)
        return r
    }
    private fun writeLong(b: ByteArray, o: Int, v: Long) {
        for (i in 0..7) b[o + i] = (v ushr (56 - 8 * i)).toByte()
    }
    private fun readLong(b: ByteArray, o: Int): Long {
        var r = 0L
        for (i in 0..7) r = (r shl 8) or (b[o + i].toLong() and 0xff)
        return r
    }

    companion object {
        private const val TAG = "Intercom"
        const val RATE = 8000
        private const val FRAME_BYTES = RATE / 50 * 2      // 20 ms of PCM16 mono = 320 bytes
        private const val HEADER = 18                       // origin, seq, hops, nameLen, timestamp
        private const val HP_CUTOFF_HZ = 300.0
        private const val CTRL: Byte = -1                  // 0xFF first byte = control message (audio origin ids are positive)
        private const val PING: Byte = 1
        private const val PONG: Byte = 2
        private const val VAD_HANG_FRAMES = 20              // 400 ms of silence before the gate closes
        private const val DEFAULT_LINKS = 3
        private const val ROOM_TEST_LINKS = 4
        private const val MAX_HOPS = 6
        private const val MAX_NAME = 24
    }
}
