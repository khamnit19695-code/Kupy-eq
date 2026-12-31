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
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.util.Log
import org.json.JSONObject

/**
 * System-wide cross-app audio DSP service using Android AudioEffect APIs.
 * Processes global mix (audioSessionId = 0) and any app sessions announced via
 * ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION — NO MediaProjection / screen sharing.
 */
class EqDspService : Service() {

    companion object {
        private const val TAG = "KupyEqDspService"
        private const val CHANNEL_ID = "kupy_eq_dsp_channel"
        private const val NOTIF_ID = 1001
        private val EQ_FREQS = floatArrayOf(
            20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
            200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
            2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
        )
    }

    private val binder = LocalBinder()
    private val dynamicsMap = mutableMapOf<Int, DynamicsProcessing>()
    private val legacyEqMap = mutableMapOf<Int, Equalizer>()
    private val bassMap = mutableMapOf<Int, BassBoost>()

    private var lastBands = FloatArray(EQ_FREQS.size) { 0f }
    private var dspEnabled = true
    var activeBackendName: String = "DynamicsProcessing"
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
                    Log.i(TAG, "Opened audio session: $sessionId")
                    attachToSession(sessionId)
                    applyCurrentState()
                }
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    Log.i(TAG, "Closed audio session: $sessionId")
                    releaseSession(sessionId)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotif()

        // Attach to global output mix (session 0) for system-wide EQ
        attachToSession(0)

        // Also listen for per-app audio sessions (Spotify, YouTube Music, VLC, etc.)
        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(sessionReceiver, filter, RECEIVER_EXPORTED)
        } else {
            registerReceiver(sessionReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        try { unregisterReceiver(sessionReceiver) } catch (_: Exception) {}
        dynamicsMap.keys.toList().forEach { releaseSession(it) }
        legacyEqMap.keys.toList().forEach { releaseSession(it) }
        super.onDestroy()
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

        // Prefer 31-band DynamicsProcessing (Android 9+ / API 28+)
        try {
            val config = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true, EQ_FREQS.size,
                false, 0,
                false, 0,
                true
            ).build()

            val dp = DynamicsProcessing(0, sessionId, config)
            val postEq = dp.getPostEqAllChannelsTo(0) // initialize
            for (i in EQ_FREQS.indices) {
                val band = DynamicsProcessing.EqBand(true, EQ_FREQS[i], lastBands[i])
                dp.setPostEqBandAllChannelsTo(i, band)
            }
            dp.enabled = dspEnabled
            dynamicsMap[sessionId] = dp
            activeBackendName = "DynamicsProcessing 31-Band"
            Log.i(TAG, "Attached DynamicsProcessing to session $sessionId")
            return
        } catch (e: Exception) {
            Log.w(TAG, "DynamicsProcessing unavailable on session $sessionId: ${e.message}")
        }

        // Fallback to standard Equalizer + BassBoost
        try {
            val eq = Equalizer(0, sessionId).apply { enabled = dspEnabled }
            legacyEqMap[sessionId] = eq
            bassMap[sessionId] = BassBoost(0, sessionId).apply { enabled = dspEnabled }
            activeBackendName = "Legacy Equalizer"
            Log.i(TAG, "Attached Legacy Equalizer to session $sessionId")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to attach any AudioEffect to session $sessionId: ${e.message}")
        }
    }

    private fun releaseSession(sessionId: Int) {
        dynamicsMap.remove(sessionId)?.let { try { it.release() } catch (_: Exception) {} }
        legacyEqMap.remove(sessionId)?.let { try { it.release() } catch (_: Exception) {} }
        bassMap.remove(sessionId)?.let { try { it.release() } catch (_: Exception) {} }
    }

    fun applyStateJson(json: String) {
        try {
            val obj = JSONObject(json)
            dspEnabled = obj.optBoolean("enabled", true)
            val bandsArr = obj.optJSONArray("bands") ?: return

            for (i in 0 until bandsArr.length()) {
                val item = bandsArr.optJSONObject(i) ?: continue
                if (!item.has("freq")) continue
                val freq = item.getDouble("freq").toFloat()
                val gain = item.getDouble("gain").toFloat().coerceIn(-12f, 12f)
                val idx = findNearestBandIndex(freq)
                lastBands[idx] = gain
            }
            applyCurrentState()
        } catch (e: Exception) {
            Log.w(TAG, "applyStateJson error: ${e.message}")
        }
    }

    private fun applyCurrentState() {
        dynamicsMap.values.forEach { dp ->
            try {
                dp.enabled = dspEnabled
                for (i in EQ_FREQS.indices) {
                    val band = DynamicsProcessing.EqBand(true, EQ_FREQS[i], lastBands[i])
                    dp.setPostEqBandAllChannelsTo(i, band)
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
                    val gainDb = lastBands[findNearestBandIndex(centerHz)]
                    val mb = (gainDb * 100f).coerceIn(minMb, maxMb).toInt().toShort()
                    eq.setBandLevel(b.toShort(), mb)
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
