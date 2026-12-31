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
import kotlin.math.hypot
import kotlin.math.log10

/**
 * System-wide cross-app audio DSP service using Android AudioEffect APIs.
 * - Uses high priority (1000) so system EQ overrides default flat sessions.
 * - Combines 6-Band Crossover trim + 10-Band EQ into 31-band DynamicsProcessing (or Legacy Equalizer).
 * - Uses Visualizer(0) FFT for real-time per-band LED VU meters (NO MediaProjection / screen sharing).
 * - Supports Stereo / Mono / 5.1 / 5.1.2 / 7.1 / 7.1.2 via Virtualizer + BassBoost LFE (NO room simulator).
 */
class EqDspService : Service() {

    companion object {
        private const val TAG = "KupyEqDspService"
        private const val CHANNEL_ID = "kupy_eq_dsp_channel"
        private const val NOTIF_ID = 1001
        private const val EFFECT_PRIORITY = 1000

        private val EQ_FREQS = floatArrayOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
            200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
            2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
        )

        // 6 Crossover bands: (id, minHz, maxHz)
        private val CROSS_RANGES = listOf(
            Triple("Sub", 20f, 60f),
            Triple("SubBass", 60f, 150f),
            Triple("MidBass", 150f, 500f),
            Triple("Mid", 500f, 2000f),
            Triple("MidHi", 2000f, 6000f),
            Triple("Hi", 6000f, 20000f)
        )
    }

    private val binder = LocalBinder()
    private val dynamicsMap = mutableMapOf<Int, DynamicsProcessing>()
    private val legacyEqMap = mutableMapOf<Int, Equalizer>()
    private val bassMap = mutableMapOf<Int, BassBoost>()
    private val virtMap = mutableMapOf<Int, Virtualizer>()

    private var visualizer: Visualizer? = null
    private var meterListener: ((String) -> Unit)? = null

    private var lastBands = FloatArray(EQ_FREQS.size) { 0f }
    private val crossGains = mutableMapOf(
        "Sub" to 0f,
        "SubBass" to 0f,
        "MidBass" to 0f,
        "Mid" to 0f,
        "MidHi" to 0f,
        "Hi" to 0f
    )
    private var dspEnabled = true
    private var outputMode = "stereo"
    var activeBackendName: String = "Initializing..."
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
            val v = Visualizer(0).apply {
                captureSize = Visualizer.getCaptureSizeRange()[1].coerceAtMost(1024)
                setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                    override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                        if (fft == null || fft.size < 4) return
                        emitFftMeters(fft, samplingRate / 1000)
                    }
                }, Visualizer.getMaxCaptureRate() / 2, false, true)
                enabled = true
            }
            visualizer = v
            Log.i(TAG, "Visualizer(0) started")
        } catch (e: Exception) {
            Log.w(TAG, "Visualizer unavailable: ${e.message}")
        }
    }

    private fun stopVisualizer() {
        try {
            visualizer?.enabled = false
            visualizer?.release()
        } catch (_: Exception) {}
        visualizer = null
    }

    private fun emitFftMeters(fft: ByteArray, sampleRateHz: Int) {
        val listener = meterListener ?: return
        val n = fft.size
        val sr = if (sampleRateHz > 0) sampleRateHz.toFloat() else 48000f
        val binHz = sr / n.toFloat()

        fun bandDb(minHz: Float, maxHz: Float): Double {
            val startBin = (minHz / binHz).toInt().coerceIn(1, n / 2 - 1)
            val endBin = (maxHz / binHz).toInt().coerceIn(startBin, n / 2 - 1)
            var sumSq = 0.0
            var count = 0
            for (k in startBin..endBin) {
                val re = fft[2 * k].toDouble()
                val im = fft[2 * k + 1].toDouble()
                val mag = hypot(re, im) / 128.0
                sumSq += mag * mag
                count++
            }
            val rms = if (count > 0) kotlin.math.sqrt(sumSq / count) else 0.0
            val db = 20.0 * log10(rms.coerceAtLeast(1e-4))
            return ((db + 42.0) * 0.48 - 10.0).coerceIn(-12.0, 9.0)
        }

        val sub = bandDb(20f, 60f)
        val subBass = bandDb(60f, 150f)
        val midBass = bandDb(150f, 500f)
        val mid = bandDb(500f, 2000f)
        val midHi = bandDb(2000f, 6000f)
        val hi = bandDb(6000f, 20000f)
        val master = listOf(sub, subBass, midBass, mid, midHi, hi).maxOrNull() ?: -12.0

        val json = JSONObject().apply {
            put("masterDb", master)
            put("bands", JSONObject().apply {
                put("Sub", sub)
                put("SubBass", subBass)
                put("MidBass", midBass)
                put("Mid", mid)
                put("MidHi", midHi)
                put("Hi", hi)
            })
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
                dp.setPostEqBandAllChannelsTo(i, DynamicsProcessing.EqBand(true, EQ_FREQS[i], combinedGainForFreq(i)))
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

    private fun crossGainForFreq(freq: Float): Float {
        for ((id, minHz, maxHz) in CROSS_RANGES) {
            if (freq >= minHz && freq <= maxHz) {
                return crossGains[id] ?: 0f
            }
        }
        return 0f
    }

    private fun combinedGainForFreq(index: Int): Float {
        val freq = EQ_FREQS[index]
        return (lastBands[index] + crossGainForFreq(freq)).coerceIn(-12f, 12f)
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
                for (i in 0 until crossArr.length()) {
                    val item = crossArr.optJSONObject(i) ?: continue
                    val id = item.optString("id", "")
                    if (id.isNotEmpty()) {
                        crossGains[id] = item.optDouble("gain", 0.0).toFloat().coerceIn(-12f, 12f)
                    }
                }
            }
            val bandsArr = obj.optJSONArray("bands")
            if (bandsArr != null) {
                for (i in 0 until bandsArr.length()) {
                    val item = bandsArr.optJSONObject(i) ?: continue
                    if (!item.has("freq")) continue
                    val freq = item.getDouble("freq").toFloat()
                    val gain = item.getDouble("gain").toFloat().coerceIn(-12f, 12f)
                    lastBands[findNearestBandIndex(freq)] = gain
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
                    dp.setPostEqBandAllChannelsTo(i, DynamicsProcessing.EqBand(true, EQ_FREQS[i], combinedGainForFreq(i)))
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
                    val gainDb = combinedGainForFreq(findNearestBandIndex(centerHz))
                    eq.setBandLevel(b.toShort(), (gainDb * 100f).coerceIn(minMb, maxMb).toInt().toShort())
                }
            } catch (_: Exception) {}
        }
    }

    private fun findNearestBandIndex(freq: Float): Int {
        var bestIdx = 0
        var bestDiff = Float.MAX_VALUE
        for (i in EQ_FREQS.indices) {
            val diff = kotlin.math.abs(EQ_FREQS[i] - freq)
            if (diff < bestDiff) {
                bestDiff = diff
                bestIdx = i
            }
        }
        return bestIdx
    }
}
