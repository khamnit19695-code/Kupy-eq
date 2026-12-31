package com.kupy.eq

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.Virtualizer
import android.media.audiofx.Visualizer
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.sqrt

/**
 * System-wide cross-app audio DSP service using Android AudioEffect APIs.
 * - Priority 1000 so system EQ overrides default flat sessions.
 * - Dynamic 6-Band Crossover (custom minHz / maxHz / gain dB / output ON-OFF mute per band)
 *   combined with 7-band or 31-band Graphic EQ into 31-band DynamicsProcessing postEq
 *   (or Legacy Equalizer fallback).
 * - Uses Visualizer(0) with SCALING_MODE_AS_PLAYED (waveform true RMS + Parseval FFT)
 *   so LED meters genuinely track real playback volume and frequency energy (NO screen sharing).
 * - Supports Stereo / Mono / 5.1 / 5.1.2 / 7.1 / 7.1.2 via Virtualizer + BassBoost LFE (NO room sim).
 */
class EqDspService : Service() {

    data class CrossoverBandState(
        val id: String,
        var minHz: Float,
        var maxHz: Float,
        var gainDb: Float = 0f,
        var enabled: Boolean = true,
        val trimDb: Float = 0f
    )

    companion object {
        private const val TAG = "KupyEqDspService"
        private const val CHANNEL_ID = "kupy_eq_dsp_channel"
        private const val NOTIF_ID = 1001
        private const val EFFECT_PRIORITY = 1000

        private const val VU_REF_DB = -15.0 // -15 dBFS RMS ≈ 0 dB on 10-LED VU meter
        private const val SILENCE_RMS = 0.003

        private val EQ_FREQS = floatArrayOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
            200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
            2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
        )

        private fun defaultCrossBands(): MutableList<CrossoverBandState> = mutableListOf(
            CrossoverBandState("Sub",     20f,   60f,    0f, true, 2f),
            CrossoverBandState("SubBass", 60f,   150f,   0f, true, 4f),
            CrossoverBandState("MidBass", 150f,  500f,   0f, true, 5f),
            CrossoverBandState("Mid",     500f,  2000f,  0f, true, 6f),
            CrossoverBandState("MidHi",   2000f, 6000f,  0f, true, 8f),
            CrossoverBandState("Hi",      6000f, 20000f, 0f, true, 10f)
        )
    }

    private val binder = LocalBinder()
    private val dynamicsMap = mutableMapOf<Int, DynamicsProcessing>()
    private val legacyEqMap = mutableMapOf<Int, Equalizer>()
    private val bassMap = mutableMapOf<Int, BassBoost>()
    private val virtMap = mutableMapOf<Int, Virtualizer>()

    private var visualizer: Visualizer? = null
    private var meterListener: ((String) -> Unit)? = null

    @Volatile
    private var lastWaveformRms: Double = 0.0

    private var eqFreqPoints = floatArrayOf(63f, 160f, 400f, 1000f, 2500f, 6300f, 16000f)
    private var eqGainPoints = FloatArray(eqFreqPoints.size) { 0f }
    private val crossBands = defaultCrossBands()

    private var dspEnabled = true
    private var outputMode = "stereo"
    var activeBackendName: String = "Initializing..."
        private set
    var visualizerActive: Boolean = false
        private set

    inner class LocalBinder : Binder() {
        fun getService(): EqDspService = this@EqDspService
    }

    private val sessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, AudioEffect.ERROR_BAD_VALUE)
            if (sessionId == AudioEffect.ERROR_BAD_VALUE) return

            when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    attachToSession(sessionId)
                    applyCurrentState()
                }
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    releaseSession(sessionId)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotif()
        attachToSession(0)

        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sessionReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(sessionReceiver, filter)
        }

        startVisualizerIfPermitted()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        try { unregisterReceiver(sessionReceiver) } catch (_: Exception) {}
        stopVisualizer()
        dynamicsMap.keys.toList().forEach { releaseSession(it) }
        legacyEqMap.keys.toList().forEach { releaseSession(it) }
        super.onDestroy()
    }

    fun setMeterListener(listener: ((String) -> Unit)?) {
        meterListener = listener
    }

    fun startVisualizerIfPermitted() {
        if (visualizer != null) return
        try {
            val range = Visualizer.getCaptureSizeRange()
            val v = Visualizer(0).apply {
                captureSize = range[1].coerceAtMost(1024)
                // Critical: AS_PLAYED tracks actual playback volume level instead of auto-normalizing!
                try {
                    scalingMode = Visualizer.SCALING_MODE_AS_PLAYED
                } catch (e: Exception) {
                    Log.w(TAG, "SCALING_MODE_AS_PLAYED not supported: ${e.message}")
                }
                setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        v: Visualizer?,
                        waveform: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (waveform == null || waveform.isEmpty()) return
                        var sumSq = 0.0
                        for (b in waveform) {
                            // Unsigned 8-bit PCM centered at 128
                            val sample = ((b.toInt() and 0xFF) - 128) / 128.0
                            sumSq += sample * sample
                        }
                        lastWaveformRms = sqrt(sumSq / waveform.size)
                    }

                    override fun onFftDataCapture(
                        v: Visualizer?,
                        fft: ByteArray?,
                        samplingRate: Int
                    ) {
                        if (fft == null || fft.size < 4) return
                        emitMeters(fft, samplingRate / 1000)
                    }
                }, Visualizer.getMaxCaptureRate() / 2, true, true)
                enabled = true
            }
            visualizer = v
            visualizerActive = true
            Log.i(TAG, "Visualizer(0) started (SCALING_MODE_AS_PLAYED)")
        } catch (e: Exception) {
            visualizerActive = false
            Log.w(TAG, "Visualizer unavailable: ${e.message}")
        }
    }

    private fun stopVisualizer() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (_: Exception) {}
        visualizer = null
        visualizerActive = false
    }

    private fun emitMeters(fft: ByteArray, sampleRateHz: Int) {
        val listener = meterListener ?: return
        val n = fft.size
        val sr = if (sampleRateHz > 0) sampleRateHz.toFloat() else 48000f
        val binHz = sr / n.toFloat()
        val half = n / 2

        val rms = lastWaveformRms
        val masterDb = if (rms < SILENCE_RMS) {
            -60.0
        } else {
            (20.0 * log10(rms) - VU_REF_DB).coerceIn(-60.0, 12.0)
        }

        // Compute total FFT energy (Parseval) across k = 1..half-1
        var totalSq = 0.0
        val binSq = DoubleArray(half)
        for (k in 1 until half) {
            val re = fft[2 * k].toDouble()
            val im = fft[2 * k + 1].toDouble()
            val mag = hypot(re, im)
            val sq = mag * mag
            binSq[k] = sq
            totalSq += sq
        }
        val totalE = sqrt(totalSq).coerceAtLeast(1e-6)

        val bandsJson = JSONObject()
        synchronized(crossBands) {
            for (band in crossBands) {
                if (!band.enabled || rms < SILENCE_RMS) {
                    bandsJson.put(band.id, -60.0)
                    continue
                }
                val startBin = (band.minHz / binHz).toInt().coerceIn(1, half - 1)
                val endBin = (band.maxHz / binHz).toInt().coerceIn(startBin, half - 1)
                var bSq = 0.0
                for (k in startBin..endBin) {
                    bSq += binSq[k]
                }
                val bandE = sqrt(bSq)
                val frac = (bandE / totalE).coerceIn(0.0, 1.0)
                val bandRms = rms * frac
                val gainOffset = if (dspEnabled) band.gainDb.toDouble() * 0.6 else 0.0
                val bandDb = if (bandRms < SILENCE_RMS * 0.4) {
                    -60.0
                } else {
                    (20.0 * log10(bandRms) - VU_REF_DB + band.trimDb + gainOffset).coerceIn(-60.0, 12.0)
                }
                bandsJson.put(band.id, bandDb)
            }
        }

        val json = JSONObject().apply {
            put("masterDb", masterDb)
            put("bands", bandsJson)
        }.toString()

        listener(json)
    }

    private fun startForegroundNotif() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        )
        mgr.createNotificationChannel(channel)

        val notif = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.notif_text))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

        startForeground(NOTIF_ID, notif)
    }

    private fun attachToSession(sessionId: Int) {
        if (dynamicsMap.containsKey(sessionId) || legacyEqMap.containsKey(sessionId)) return

        try {
            virtMap[sessionId] = Virtualizer(EFFECT_PRIORITY, sessionId)
        } catch (e: Exception) {
            Log.w(TAG, "Virtualizer unavailable on session $sessionId: ${e.message}")
        }

        try {
            bassMap[sessionId] = BassBoost(EFFECT_PRIORITY, sessionId)
        } catch (e: Exception) {
            Log.w(TAG, "BassBoost unavailable on session $sessionId: ${e.message}")
        }

        try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                false, 0,             // preEq: disabled
                false, 0,             // mbc: disabled
                true, EQ_FREQS.size,  // postEq: enabled (31 bands)
                false                 // limiter: disabled (prevents muting global mix)
            ).build()

            val dp = DynamicsProcessing(EFFECT_PRIORITY, sessionId, config)
            for (i in EQ_FREQS.indices) {
                dp.setPostEqBandAllChannelsTo(
                    i,
                    DynamicsProcessing.EqBand(true, EQ_FREQS[i], combinedGainForFreqHz(EQ_FREQS[i]))
                )
            }
            dp.enabled = dspEnabled
            dynamicsMap[sessionId] = dp
            activeBackendName = "DynamicsProcessing 31-Band"
            Log.i(TAG, "Attached DynamicsProcessing (postEq 31-band, priority $EFFECT_PRIORITY) to session $sessionId")
            return
        } catch (e: Exception) {
            Log.w(TAG, "DynamicsProcessing unavailable on session $sessionId: ${e.message}")
        }

        try {
            legacyEqMap[sessionId] = Equalizer(EFFECT_PRIORITY, sessionId).apply { enabled = dspEnabled }
            activeBackendName = "Legacy Equalizer"
            Log.i(TAG, "Attached Legacy Equalizer (priority $EFFECT_PRIORITY) to session $sessionId")
        } catch (e: Exception) {
            activeBackendName = "AudioEffect Blocked"
            Log.e(TAG, "Failed to attach AudioEffect to session $sessionId: ${e.message}")
        }
    }

    private fun releaseSession(sessionId: Int) {
        dynamicsMap.remove(sessionId)?.let { try { it.release() } catch (_: Exception) {} }
        legacyEqMap.remove(sessionId)?.let { try { it.release() } catch (_: Exception) {} }
        bassMap.remove(sessionId)?.let { try { it.release() } catch (_: Exception) {} }
        virtMap.remove(sessionId)?.let { try { it.release() } catch (_: Exception) {} }
    }

    private fun interpolateEqGain(freqHz: Float): Float {
        if (eqFreqPoints.isEmpty() || eqGainPoints.isEmpty()) return 0f
        if (freqHz <= eqFreqPoints.first()) return eqGainPoints.first()
        if (freqHz >= eqFreqPoints.last()) return eqGainPoints.last()
        val lf = log2(freqHz.toDouble())
        for (i in 0 until eqFreqPoints.size - 1) {
            val f0 = eqFreqPoints[i]
            val f1 = eqFreqPoints[i + 1]
            if (freqHz in f0..f1) {
                val l0 = log2(f0.toDouble())
                val l1 = log2(f1.toDouble())
                val t = if (l1 > l0) ((lf - l0) / (l1 - l0)).toFloat() else 0f
                return eqGainPoints[i] * (1f - t) + eqGainPoints[i + 1] * t
            }
        }
        return 0f
    }

    private fun crossContributionForFreq(freqHz: Float): Float {
        synchronized(crossBands) {
            var matchedAny = false
            var enabledSum = 0f
            var enabledCount = 0
            for (b in crossBands) {
                if (freqHz in b.minHz..b.maxHz) {
                    matchedAny = true
                    if (b.enabled) {
                        enabledSum += b.gainDb
                        enabledCount++
                    }
                }
            }
            if (!matchedAny) return -24f // carved-out gap -> cut output
            if (enabledCount == 0) return -24f // all covering bands muted -> cut output
            return enabledSum / enabledCount
        }
    }

    private fun combinedGainForFreqHz(freqHz: Float): Float {
        val eqGain = interpolateEqGain(freqHz)
        val crossGain = crossContributionForFreq(freqHz)
        return (eqGain + crossGain).coerceIn(-24f, 15f)
    }

    fun applyStateJson(json: String) {
        try {
            val obj = JSONObject(json)
            dspEnabled = obj.optBoolean("enabled", true)
            if (obj.has("outputMode")) {
                outputMode = obj.optString("outputMode", "stereo").lowercase()
            }
            val crossArr = obj.optJSONArray("crossover")
            if (crossArr != null) {
                synchronized(crossBands) {
                    for (i in 0 until crossArr.length()) {
                        val item = crossArr.optJSONObject(i) ?: continue
                        val id = item.optString("id", "")
                        val target = crossBands.find { it.id == id } ?: continue
                        if (item.has("minHz")) target.minHz = item.optDouble("minHz", target.minHz.toDouble()).toFloat().coerceIn(20f, 19990f)
                        if (item.has("maxHz")) target.maxHz = item.optDouble("maxHz", target.maxHz.toDouble()).toFloat().coerceIn(30f, 20000f)
                        if (target.maxHz < target.minHz + 10f) target.maxHz = (target.minHz + 10f).coerceAtMost(20000f)
                        if (item.has("gain")) target.gainDb = item.optDouble("gain", 0.0).toFloat().coerceIn(-20f, 12f)
                        if (item.has("enabled")) target.enabled = item.optBoolean("enabled", true)
                    }
                }
            }
            val bandsArr = obj.optJSONArray("bands")
            if (bandsArr != null && bandsArr.length() > 0) {
                val freqs = mutableListOf<Float>()
                val gains = mutableListOf<Float>()
                for (i in 0 until bandsArr.length()) {
                    val item = bandsArr.optJSONObject(i) ?: continue
                    if (!item.has("freq")) continue
                    freqs.add(item.getDouble("freq").toFloat())
                    gains.add(item.optDouble("gain", 0.0).toFloat().coerceIn(-12f, 12f))
                }
                if (freqs.isNotEmpty()) {
                    val pairs = freqs.zip(gains).sortedBy { it.first }
                    eqFreqPoints = pairs.map { it.first }.toFloatArray()
                    eqGainPoints = pairs.map { it.second }.toFloatArray()
                }
            }
            applyCurrentState()
        } catch (e: Exception) {
            Log.w(TAG, "applyStateJson error: ${e.message}")
        }
    }

    private fun applyCurrentState() {
        val virtStrength: Short = when (outputMode) {
            "mono" -> 0
            "stereo" -> 150
            "5.1" -> 550
            "5.1.2" -> 700
            "7.1" -> 850
            "7.1.2" -> 1000
            else -> 150
        }
        val bassStrength: Short = when (outputMode) {
            "5.1" -> 250
            "5.1.2" -> 350
            "7.1" -> 450
            "7.1.2" -> 550
            else -> 0
        }

        virtMap.values.forEach { virt ->
            try {
                if (virt.strengthSupported) virt.setStrength(virtStrength)
                virt.enabled = dspEnabled && outputMode != "mono" && virtStrength > 0
            } catch (_: Exception) {}
        }

        bassMap.values.forEach { bass ->
            try {
                if (bass.strengthSupported) bass.setStrength(bassStrength)
                bass.enabled = dspEnabled && bassStrength > 0
            } catch (_: Exception) {}
        }

        dynamicsMap.values.forEach { dp ->
            try {
                dp.enabled = dspEnabled
                for (i in EQ_FREQS.indices) {
                    val gain = combinedGainForFreqHz(EQ_FREQS[i])
                    dp.setPostEqBandAllChannelsTo(i, DynamicsProcessing.EqBand(true, EQ_FREQS[i], gain))
                }
            } catch (_: Exception) {}
        }

        legacyEqMap.values.forEach { eq ->
            try {
                eq.enabled = dspEnabled
                val range = eq.bandLevelRange
                val minMb = range[0].toFloat()
                val maxMb = range[1].toFloat()
                val numBands = eq.numberOfBands.toInt()
                for (b in 0 until numBands) {
                    val centerHz = eq.getCenterFreq(b.toShort()) / 1000f
                    val gainDb = combinedGainForFreqHz(centerHz)
                    eq.setBandLevel(b.toShort(), (gainDb * 100f).coerceIn(minMb, maxMb).toInt().toShort())
                }
            } catch (_: Exception) {}
        }
    }
}
