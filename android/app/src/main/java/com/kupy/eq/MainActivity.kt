package com.kupy.eq

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * 100% Native Android & Android TV Studio Console UI (NO WebView / NO HTML).
 * Includes:
 * - Master + 6-Band Crossover (Live LED VU Meters + Gain/Trim Sliders)
 * - Stereo / Mono / 5.1 / 5.1.2 / 7.1 / 7.1.2 (NO room simulator)
 * - Presets + 10-Band Graphic EQ (-12 to +12 dB)
 */
class MainActivity : AppCompatActivity() {

    private val REQ_RECORD_AUDIO = 2001

    private var dspService: EqDspService? = null
    private var bound = false
    private var dspEnabled = true
    private var outputMode = "stereo"

    // Colors (Pink-Purple Studio Console palette)
    private val bgPage = Color.parseColor("#0E0814")
    private val bgChassis = Color.parseColor("#191024")
    private val bgModule = Color.parseColor("#231633")
    private val lineColor = Color.parseColor("#3C2654")
    private val inkColor = Color.parseColor("#F7EEFC")
    private val inkMuted = Color.parseColor("#B39BC9")
    private val accent = Color.parseColor("#F43F97")
    private val accent2 = Color.parseColor("#A855F7")

    private lateinit var masterMeter: LedMeterView
    private lateinit var statusText: TextView
    private lateinit var powerBtn: Button
    private val bandMeters = mutableMapOf<String, LedMeterView>()
    private val crossGains = mutableMapOf(
        "Sub" to 0f, "SubBass" to 0f, "MidBass" to 0f,
        "Mid" to 0f, "MidHi" to 0f, "Hi" to 0f
    )
    private val outButtons = mutableMapOf<String, Button>()
    private val eqSeekBars = mutableListOf<SeekBar>()
    private val eqValueLabels = mutableListOf<TextView>()

    private val eqFreqs = floatArrayOf(31.5f, 63f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    private val eqLabels = arrayOf("31.5", "63", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    private val eqGains = FloatArray(eqFreqs.size) { 0f }

    private val presets = linkedMapOf(
        "Flat" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        "Bass" to floatArrayOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 1f, 2f),
        "Warm" to floatArrayOf(3f, 3f, 2f, 1f, 0f, -1f, -1f, 0f, 1f, 1f),
        "Vocal" to floatArrayOf(-2f, -1f, -1f, 1f, 3f, 4f, 4f, 2f, 1f, 0f),
        "Rock" to floatArrayOf(4f, 3f, 2f, 0f, -1f, 0f, 2f, 3f, 4f, 4f),
        "Hi-Fi" to floatArrayOf(4f, 3f, 1f, 0f, -1f, 0f, 1f, 3f, 4f, 5f)
    )

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as EqDspService.LocalBinder
            dspService = binder.getService()
            bound = true
            dspService?.setMeterListener { json ->
                try {
                    val obj = JSONObject(json)
                    val masterDb = obj.optDouble("masterDb", -12.0).toFloat()
                    val bands = obj.optJSONObject("bands")
                    runOnUiThread {
                        masterMeter.setLevel(masterDb)
                        if (bands != null) {
                            bandMeters.forEach { (id, view) ->
                                view.setLevel(bands.optDouble(id, -12.0).toFloat())
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            if (hasAudioPermission()) {
                dspService?.startVisualizerIfPermitted()
            }
            updateStatusText()
            pushStateToService()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            dspService?.setMeterListener(null)
            dspService = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!hasAudioPermission()) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), REQ_RECORD_AUDIO)
        }

        val serviceIntent = Intent(this, EqDspService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
        bindService(serviceIntent, connection, Context.BIND_AUTO_CREATE)

        setContentView(buildNativeUi())
        updateOutModeButtons()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(fill: Int, stroke: Int = lineColor, radiusDp: Int = 16): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun buildNativeUi(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgPage)
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(24))
        }

        // 1. Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "kupy eq · NATIVE DSP"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(inkColor)
        })
        statusText = TextView(this).apply {
            text = "System-Wide Cross-App Audio (ไม่แชร์จอ)"
            textSize = 12f
            setTextColor(inkMuted)
        }
        titleCol.addView(statusText)
        header.addView(titleCol)

        powerBtn = Button(this).apply {
            text = "DSP: ON"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = cardBg(accent, accent, 12)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isFocusable = true
            setOnClickListener {
                dspEnabled = !dspEnabled
                text = if (dspEnabled) "DSP: ON" else "DSP: OFF"
                background = cardBg(if (dspEnabled) accent else bgModule, lineColor, 12)
                pushStateToService()
            }
        }
        header.addView(powerBtn)
        root.addView(header)
        root.addView(spacer(12))

        // 2. Master + 6-Band Crossover (Live LED VU Meters + Gain/Trim Sliders)
        val crossCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        crossCard.addView(sectionTitle("01 · MASTER & 6-BAND CROSSOVER (LED + GAIN TRIM)"))
        crossCard.addView(spacer(8))
        masterMeter = LedMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(18))
        }
        crossCard.addView(masterMeter)
        crossCard.addView(spacer(12))

        val crossBands = listOf(
            "Sub" to "SUB (20–60 Hz)",
            "SubBass" to "SUB-BASS (60–150 Hz)",
            "MidBass" to "MID-BASS (150–500 Hz)",
            "Mid" to "MID (500–2k Hz)",
            "MidHi" to "MID-HI (2k–6k Hz)",
            "Hi" to "HIGH (6k–20k Hz)"
        )
        crossBands.forEach { (id, label) ->
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = cardBg(bgModule, lineColor, 12)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, 0, dp(8)) }
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            topRow.addView(TextView(this).apply {
                text = label
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(inkColor)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            val gainTv = TextView(this).apply {
                text = "0.0 dB"
                textSize = 11f
                setTextColor(accent)
            }
            topRow.addView(gainTv)
            block.addView(topRow)

            val meter = LedMeterView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(10)).apply {
                    setMargins(0, dp(6), 0, dp(6))
                }
            }
            bandMeters[id] = meter
            block.addView(meter)

            val sb = SeekBar(this).apply {
                max = 48 // -12..+12 dB
                progress = 24
                progressTintList = ColorStateList.valueOf(accent2)
                thumbTintList = ColorStateList.valueOf(accent)
                isFocusable = true
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val db = (progress / 2f) - 12f
                        crossGains[id] = db
                        gainTv.text = formatDb(db)
                        if (fromUser) pushStateToService()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            block.addView(sb)
            crossCard.addView(block)
        }
        root.addView(crossCard)
        root.addView(spacer(12))

        // 3. Output / Surround Mode Selector (NO room simulator)
        val outCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        outCard.addView(sectionTitle("02 · ระบบเสียง (STEREO / MONO / 5.1 / 5.1.2 / 7.1 / 7.1.2)"))
        outCard.addView(spacer(10))

        val modes = listOf("stereo", "mono", "5.1", "5.1.2", "7.1", "7.1.2")
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        modes.forEachIndexed { idx, mode ->
            val btn = Button(this).apply {
                text = mode.uppercase()
                textSize = 12f
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
                setOnClickListener {
                    outputMode = mode
                    updateOutModeButtons()
                    pushStateToService()
                }
            }
            outButtons[mode] = btn
            if (idx < 3) row1.addView(btn) else row2.addView(btn)
        }
        outCard.addView(row1)
        outCard.addView(row2)
        root.addView(outCard)
        root.addView(spacer(12))

        // 4. EQ Presets + 10-Band Native Faders
        val eqCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        eqCard.addView(sectionTitle("03 · PRESETS & 10-BAND GRAPHIC EQ (-12 TO +12 dB)"))
        eqCard.addView(spacer(8))

        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        presets.forEach { (name, vals) ->
            presetRow.addView(Button(this).apply {
                text = name
                isAllCaps = false
                textSize = 11f
                setTextColor(inkColor)
                background = cardBg(bgModule, lineColor, 10)
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    vals.forEachIndexed { i, g ->
                        eqGains[i] = g
                        eqSeekBars[i].progress = ((g + 12f) * 2f).toInt()
                        eqValueLabels[i].text = formatDb(g)
                    }
                    pushStateToService()
                }
            })
        }
        eqCard.addView(presetRow)
        eqCard.addView(spacer(12))

        eqFreqs.forEachIndexed { i, _ ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            row.addView(TextView(this).apply {
                text = "${eqLabels[i]} Hz"
                textSize = 12f
                setTextColor(inkMuted)
                layoutParams = LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.WRAP_CONTENT)
            })
            val sb = SeekBar(this).apply {
                max = 48
                progress = 24
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent2)
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val db = (progress / 2f) - 12f
                        eqGains[i] = db
                        eqValueLabels[i].text = formatDb(db)
                        if (fromUser) pushStateToService()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            val valTv = TextView(this).apply {
                text = "0.0 dB"
                textSize = 12f
                gravity = Gravity.END
                setTextColor(accent)
                layoutParams = LinearLayout.LayoutParams(dp(58), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            eqSeekBars.add(sb)
            eqValueLabels.add(valTv)
            row.addView(sb)
            row.addView(valTv)
            eqCard.addView(row)
        }
        root.addView(eqCard)

        scroll.addView(root)
        return scroll
    }

    private fun sectionTitle(textStr: String): TextView = TextView(this).apply {
        text = textStr
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(inkMuted)
    }

    private fun spacer(heightDp: Int) = android.view.View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun formatDb(db: Float): String =
        if (db > 0f) "+%.1f dB".format(db) else "%.1f dB".format(db)

    private fun updateOutModeButtons() {
        outButtons.forEach { (mode, btn) ->
            val active = mode == outputMode
            btn.setTextColor(if (active) Color.WHITE else inkMuted)
            btn.background = cardBg(if (active) accent2 else bgModule, if (active) accent else lineColor, 12)
        }
    }

    private fun updateStatusText() {
        val isTv = packageManager.hasSystemFeature("android.software.leanback")
        val kind = if (isTv) "Android TV" else "Android"
        val backend = dspService?.activeBackendName ?: "Global DSP"
        statusText.text = "$kind · $backend (ไม่แชร์จอ)"
    }

    private fun pushStateToService() {
        val crossArr = JSONArray()
        crossGains.forEach { (id, gain) ->
            crossArr.put(JSONObject().apply {
                put("id", id)
                put("gain", gain.toDouble())
            })
        }
        val bandsArr = JSONArray()
        eqFreqs.forEachIndexed { i, freq ->
            bandsArr.put(JSONObject().apply {
                put("freq", freq.toDouble())
                put("gain", eqGains[i].toDouble())
            })
        }
        val json = JSONObject().apply {
            put("enabled", dspEnabled)
            put("outputMode", outputMode)
            put("crossover", crossArr)
            put("bands", bandsArr)
        }.toString()
        dspService?.applyStateJson(json)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_RECORD_AUDIO && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            dspService?.startVisualizerIfPermitted()
        }
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onDestroy() {
        if (bound) {
            dspService?.setMeterListener(null)
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }
}
