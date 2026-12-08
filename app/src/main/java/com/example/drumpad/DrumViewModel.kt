package com.example.drumpad

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** One drum/cymbal on the kit. cx, cy, r are in the kit's reference space (REF_W x REF_H). */
data class Pad(
    val id: Int,                 // also the index in DrumKit.pads and DrumViewModel.params
    val label: String,
    val type: PadType,
    val cx: Float,
    val cy: Float,
    val r: Float,
    val color: Color,            // cymbal band / drum rim color
    val isCymbal: Boolean,
    val head: Color = Color(0xFF6B6459),
    val z: Int = id,             // draw order (lower is drawn first / underneath)
    val shown: String = label    // text painted on the pad
)

object DrumKit {
    const val REF_W = 2400f
    const val REF_H = 925f

    // List order == draw order (later pads are drawn on top).
    val pads: List<Pad> = listOf(
        Pad(0, "CRASH", PadType.CRASH, 450f, 230f, 220f, Color(0xFFEF6C3A), true),
        Pad(1, "SPLASH", PadType.SPLASH, 920f, 160f, 150f, Color(0xFFB5C23A), true),
        Pad(2, "CRASH 2", PadType.CRASH2, 1500f, 190f, 175f, Color(0xFFE5484D), true),
        Pad(3, "RIDE", PadType.RIDE, 1990f, 235f, 230f, Color(0xFFF2A91F), true),
        Pad(4, "TOM", PadType.TOM, 1200f, 225f, 150f, Color(0xFF14B8A6), false, Color(0xFF5E584F)),
        Pad(5, "LOW SNARE", PadType.LOW_SNARE, 825f, 420f, 155f, Color(0xFFB8C0CC), false, Color(0xFFB9BBC0)),
        Pad(6, "OPEN HH", PadType.OPEN_HAT, 1620f, 430f, 170f, Color(0xFFD2691E), true),
        Pad(7, "CLOSED HH", PadType.CLOSED_HAT, 2070f, 560f, 165f, Color(0xFF8B5CF6), true),
        Pad(8, "SNARE", PadType.SNARE, 1200f, 575f, 205f, Color(0xFFD81F3A), false),
        Pad(9, "FLOOR", PadType.FLOOR_TOM, 265f, 675f, 225f, Color(0xFF3B82F6), false),
        Pad(10, "KICK", PadType.KICK, 800f, 780f, 145f, Color(0xFF22C55E), false, Color(0xFF2A2D33)),
        // Second kick (right) and second open hi-hat (right, under the closed hat). Appended so
        // saved settings for the original pads keep their ids.
        Pad(11, "KICK 2", PadType.KICK, 1600f, 780f, 145f, Color(0xFF16A34A), false, Color(0xFF2A2D33), shown = "KICK"),
        Pad(12, "OPEN HH 2", PadType.OPEN_HAT, 2110f, 785f, 140f, Color(0xFFD2691E), true, z = 6, shown = "OPEN HH")
    )
}

class DrumViewModel(app: Application) : AndroidViewModel(app) {

    private val appCtx: Application = app
    private val engine = DrumEngine()
    private val midi = MidiOut(app)
    private val prefs = app.getSharedPreferences("drum_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val openHatIds = DrumKit.pads.filter { it.type == PadType.OPEN_HAT }.map { it.id }

    /** Current sound settings, indexed by pad id. */
    val params = mutableStateListOf<SoundParams>()

    /** File name of the WAV loaded on each pad (null = built-in synth sound). */
    val customNames = mutableStateListOf<String?>()

    /** Status / error text for the WAV loader. */
    var wavStatus by mutableStateOf("")
        private set

    /** Decoded user samples (mono, 44.1 kHz), by pad id. */
    private val samples = ConcurrentHashMap<Int, ShortArray>()

    /** Mixer volume per pad (0..1), indexed by pad id. Applied live, no sound re-render. */
    val gains = mutableStateListOf<Float>()

    /** Master volume (0..1). */
    var master by mutableStateOf(1f)
        private set

    /** Emits a pad id every time a pad sounds (touch, playback or preview) so the UI can flash it. */
    val hits = MutableSharedFlow<Int>(extraBufferCapacity = 64)

    var isRecording by mutableStateOf(false)
        private set
    var isPlaying by mutableStateOf(false)
        private set

    private val recorded = mutableListOf<Pair<Long, Int>>()
    private var recordStart = 0L
    private var playJob: Job? = null

    init {
        midi.connect()
        DrumKit.pads.forEach { gains.add(prefs.getFloat("pad${it.id}_gain", 1f)) }
        master = prefs.getFloat("master_gain", 1f)
        gains.forEachIndexed { i, g -> engine.setGain(i, g) }
        engine.setMaster(master)
        DrumKit.pads.forEach { params.add(loadParams(it)) }
        DrumKit.pads.forEach {
            val name = prefs.getString("pad${it.id}_wav", null)
            customNames.add(if (name != null && sampleFile(it.id).exists()) name else null)
        }
        val snapshot = params.toList()
        val customSnapshot = customNames.toList()
        scope.launch {
            DrumKit.pads.forEach {
                if (customSnapshot[it.id] != null) {
                    try { samples[it.id] = readSample(it.id) } catch (e: Exception) { }
                }
                engine.setSound(it.id, renderPad(it.id, snapshot[it.id]))
            }
        }
    }

    // ---------- playing ----------

    /** Called on finger-down. */
    fun hit(id: Int) {
        fire(id)
        if (isRecording) recorded.add((SystemClock.elapsedRealtime() - recordStart) to id)
    }

    private fun fire(id: Int) {
        if (DrumKit.pads[id].type == PadType.CLOSED_HAT) openHatIds.forEach { engine.stop(it) } // hi-hat choke
        engine.trigger(id)
        val vel = (gains[id] * master * 127f).roundToInt().coerceIn(0, 127)
        if (vel > 0) midi.hit(id, vel) // mixer volume also scales MIDI velocity
        hits.tryEmit(id)
    }

    /** Plays a pad without recording it (used by the mixer). */
    fun preview(id: Int) = fire(id)

    // ---------- mixer ----------

    fun setGain(id: Int, v: Float) {
        val g = v.coerceIn(0f, 1f)
        gains[id] = g
        engine.setGain(id, g)
    }

    fun changeMaster(v: Float) {
        master = v.coerceIn(0f, 1f)
        engine.setMaster(master)
    }

    fun saveMixer() {
        val e = prefs.edit()
        gains.forEachIndexed { i, g -> e.putFloat("pad${i}_gain", g) }
        e.putFloat("master_gain", master).apply()
    }

    fun resetMixer() {
        DrumKit.pads.forEach { setGain(it.id, 1f) }
        changeMaster(1f)
        saveMixer()
    }

    // ---------- customizing ----------

    /** Live slider update (no audio rebuild yet). */
    fun setParams(id: Int, p: SoundParams) {
        params[id] = p
    }

    /** Rebuilds the pad's sound from its current params, saves it and plays a preview. */
    fun commit(id: Int, preview: Boolean = true) {
        val p = params[id]
        saveParams(id, p)
        scope.launch {
            engine.setSound(id, renderPad(id, p))
            if (preview) fire(id)
        }
    }

    fun applyPreset(id: Int, p: SoundParams) {
        params[id] = p.copy(decay = p.decay.coerceIn(0.3f, 2f), pitchSemitones = p.pitchSemitones.coerceIn(-12f, 12f))
        commit(id)
    }

    fun resetPad(id: Int) {
        removeWav(id)
        params[id] = SoundParams.defaultFor(DrumKit.pads[id].type)
        commit(id)
    }

    fun resetAll() {
        DrumKit.pads.forEach {
            removeWav(it.id)
            params[it.id] = SoundParams.defaultFor(it.type)
            commit(it.id, preview = false)
        }
    }

    // ---------- custom WAV sounds ----------

    private fun renderPad(id: Int, p: SoundParams): ShortArray {
        val sample = samples[id]
        return if (sample != null) DrumSynth.renderSample(sample, p)
        else DrumSynth.render(DrumKit.pads[id].type, p)
    }

    /** Loads a .wav picked by the user onto a pad. */
    fun loadWav(id: Int, uri: Uri) {
        wavStatus = "Loading..."
        scope.launch {
            try {
                val bytes = appCtx.contentResolver.openInputStream(uri)?.use { readLimited(it) }
                    ?: throw IllegalArgumentException("Can't open that file")
                val pcm = WavLoader.decode(bytes)
                writeSample(id, pcm)
                val name = queryName(uri) ?: "sample.wav"
                samples[id] = pcm
                val p = params[id].copy(pitchSemitones = 0f, decay = 1f, tone = 0.5f)
                prefs.edit().putString("pad${id}_wav", name).apply()
                withContext(Dispatchers.Main) {
                    params[id] = p
                    customNames[id] = name
                    wavStatus = "Loaded $name"
                }
                saveParams(id, p)
                engine.setSound(id, renderPad(id, p))
                fire(id)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { wavStatus = e.message ?: "Couldn't load that file" }
            }
        }
    }

    /** Goes back to the built-in synth sound for this pad. */
    fun clearWav(id: Int) {
        removeWav(id)
        wavStatus = ""
        commit(id)
    }

    private fun removeWav(id: Int) {
        samples.remove(id)
        customNames[id] = null
        prefs.edit().remove("pad${id}_wav").apply()
        try { sampleFile(id).delete() } catch (e: Exception) { }
    }

    private fun sampleFile(id: Int): File = File(File(appCtx.filesDir, "wav").apply { mkdirs() }, "pad$id.pcm")

    private fun writeSample(id: Int, pcm: ShortArray) {
        val buf = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.asShortBuffer().put(pcm)
        sampleFile(id).writeBytes(buf.array())
    }

    private fun readSample(id: Int): ShortArray {
        val bytes = sampleFile(id).readBytes()
        val out = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    private fun readLimited(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > MAX_FILE_BYTES) throw IllegalArgumentException("File too big (max 40 MB)")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun queryName(uri: Uri): String? = try {
        appCtx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (e: Exception) { null }

    private companion object {
        const val MAX_FILE_BYTES = 40 * 1024 * 1024
    }

    // ---------- record / play ----------

    fun toggleRecord() {
        if (isRecording) {
            isRecording = false
        } else {
            playJob?.cancel()
            recorded.clear()
            recordStart = SystemClock.elapsedRealtime()
            isRecording = true
        }
    }

    fun togglePlay() {
        if (isPlaying) {
            playJob?.cancel()
            isPlaying = false
            return
        }
        isRecording = false
        val events = recorded.toList()
        if (events.isEmpty()) return
        isPlaying = true
        playJob = scope.launch {
            try {
                val start = SystemClock.elapsedRealtime()
                for ((t, id) in events) {
                    val wait = t - (SystemClock.elapsedRealtime() - start)
                    if (wait > 0) delay(wait)
                    fire(id)
                }
            } finally {
                isPlaying = false
            }
        }
    }

    // ---------- persistence ----------

    private fun loadParams(pad: Pad): SoundParams {
        val d = SoundParams.defaultFor(pad.type)
        val k = "pad${pad.id}_"
        return SoundParams(
            pitchSemitones = prefs.getFloat(k + "pitch", d.pitchSemitones),
            decay = prefs.getFloat(k + "decay", d.decay),
            tone = prefs.getFloat(k + "tone", d.tone),
            mix = prefs.getFloat(k + "mix", d.mix),
            volume = prefs.getFloat(k + "vol", d.volume)
        )
    }

    private fun saveParams(id: Int, p: SoundParams) {
        val k = "pad${id}_"
        prefs.edit()
            .putFloat(k + "pitch", p.pitchSemitones)
            .putFloat(k + "decay", p.decay)
            .putFloat(k + "tone", p.tone)
            .putFloat(k + "mix", p.mix)
            .putFloat(k + "vol", p.volume)
            .apply()
    }

    /** Runs when the activity is finished for good: stop work and release every AudioTrack. */
    override fun onCleared() {
        playJob?.cancel()
        scope.cancel()
        engine.release()
        midi.close()
        super.onCleared()
    }
}
