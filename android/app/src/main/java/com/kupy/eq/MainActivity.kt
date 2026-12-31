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
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.log2
import kotlin.math.roundToInt

/**
 * 100% Native Android & Android TV Studio Console UI (NO WebView / NO HTML).
 * Features:
 * - Master Live LED VU Meter + exact dB readout (tracks real playback volume via AS_PLAYED)
 * - 6-Band Crossover: per-band output ON/OFF & SOLO, typed Min/Max Hz & Gain dB inputs,
 *   gain slider (-20 to +12 dB), live LED VU meter & scale, reset crossover
 * - Output Modes: Stereo / Mono / 5.1 / 5.1.2 / 7.1 / 7.1.2 (NO room simulator)
 * - Graphic EQ: 7-band / 31-band toggle, presets, band jump, typed dB input on every band
 */
class MainActivity : AppCompatActivity() {

    private data class CrossBandUi(
        val id: String,
        val name: String,
        val defaultMin: Int,
        val defaultMax: Int,
        var minHz: Int,
        var maxHz: Int,
        var gainDb: Float,
        var enabled: Boolean,
        val tagColor: Int,
        var rangeTv: TextView? = null,
        var minIn: EditText? = null,
        var maxIn: EditText? = null,
        var gainIn: EditText? = null,
        var slider: SeekBar? = null,
        var meter: LedMeterView? = null,
        var dbReadout: TextView? = null,
        var outBtn: Button? = null,
        var soloBtn: Button? = null
    )

    private val REQ_RECORD_AUDIO = 2001

    private var dspService: EqDspService? = null
    private var bound = false
    private var dspEnabled = true
    private var outputMode = "stereo"
    private var eqMode = 7 // 7 or 31
    private var soloBandId: String? = null
    private var updatingUi = false

    // Colors (Pink-Purple Studio Console palette)
    private val bgPage = Color.parseColor("#0E0814")
    private val bgChassis = Color.parseColor("#191024")
    private val bgModule = Color.parseColor("#231633")
    private val bgWell = Color.parseColor("#0F0816")
    private val lineColor = Color.parseColor("#3C2654")
    private val inkColor = Color.parseColor("#F7EEFC")
    private val inkMuted = Color.parseColor("#B39BC9")
    private val accent = Color.parseColor("#F43F97")
    private val accent2 = Color.parseColor("#A855F7")
    private val okGreen = Color.parseColor("#34C77B")
    private val clipRed = Color.parseColor("#FF4D6D")

    private lateinit var mainScroll: ScrollView
    private lateinit var masterMeter: LedMeterView
    private lateinit var masterDbText: TextView
    private lateinit var statusText: TextView
    private lateinit var powerBtn: Button
    private lateinit var eqContainer: LinearLayout
    private lateinit var eqMode7Btn: Button
    private lateinit var eqMode31Btn: Button
    private lateinit var jumpRow: LinearLayout

    private val outButtons = mutableMapOf<String, Button>()
    private val eqBandRows = mutableListOf<View>()

    private val crossBands = listOf(
        CrossBandUi("Sub",     "SUB",      20,   60,    20,   60,    0f, true, Color.parseColor("#F43F97")),
        CrossBandUi("SubBass", "SUB-BASS", 60,   150,   60,   150,   0f, true, Color.parseColor("#D946EF")),
        CrossBandUi("MidBass", "MID-BASS", 150,  500,   150,  500,   0f, true, Color.parseColor("#A855F7")),
        CrossBandUi("Mid",     "MID",      500,  2000,  500,  2000,  0f, true, Color.parseColor("#8B5CF6")),
        CrossBandUi("MidHi",   "MID-HI",   2000, 6000,  2000, 6000,  0f, true, Color.parseColor("#EC4899")),
        CrossBandUi("Hi",      "HIGH",     6000, 20000, 6000, 20000, 0f, true, Color.parseColor("#F472B6"))
    )

    private val eq7Freqs = floatArrayOf(63f, 160f, 400f, 1000f, 2500f, 6300f, 16000f)
    private val eq7Labels = arrayOf("63", "160", "400", "1k", "2.5k", "6.3k", "16k")
    private val eq7Gains = FloatArray(eq7Freqs.size) { 0f }

    private val eq31Freqs = floatArrayOf(
        20f, 25f, 31.5f, 40f, 50f, 63f, 80f, 100f, 125f, 160f,
        200f, 250f, 315f, 400f, 500f, 630f, 800f, 1000f, 1250f, 1600f,
        2000f, 2500f, 3150f, 4000f, 5000f, 6300f, 8000f, 10000f, 12500f, 16000f, 20000f
    )
    private val eq31Labels = arrayOf(
        "20", "25", "31.5", "40", "50", "63", "80", "100", "125", "160",
        "200", "250", "315", "400", "500", "630", "800", "1k", "1.25k", "1.6k",
        "2k", "2.5k", "3.15k", "4k", "5k", "6.3k", "8k", "10k", "12.5k", "16k", "20k"
    )
    private val eq31Gains = FloatArray(eq31Freqs.size) { 0f }

    private val presetAnchors = floatArrayOf(31.5f, 63f, 125f, 250f, 500f, 1000f, 2000f, 4000f, 8000f, 16000f)
    private val presets10 = linkedMapOf(
        "Flat" to floatArrayOf(0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f, 0f),
        "Bass" to floatArrayOf(6f, 5f, 4f, 2f, 0f, 0f, 0f, 0f, 1f, 2f),
        "Warm" to floatArrayOf(3f, 3f, 2f, 1f, 0f, -1f, -1f, 0f, 1f, 1f),
        "Vocal" to floatArrayOf(-2f, -1f, -1f, 1f, 3f, 4f, 4f, 2f, 1f, 0f),
        "Rock" to floatArrayOf(4f, 3f, 2f, 0f, -1f, 0f, 2f, 3f, 4f, 4f),
        "Hi-Fi" to floatArrayOf(4f, 3f, 1f, 0f, -1f, 0f, 1f, 3f, 4f, 5f)
    )

    private val ledScaleLabels = arrayOf("-10", "-8", "-6", "-4", "-2", "0", "+2", "+4", "+6", "+8")

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as EqDspService.LocalBinder
            dspService = binder.getService()
            bound = true
            dspService?.setMeterListener { json ->
                try {
                    val obj = JSONObject(json)
                    val masterDb = obj.optDouble("masterDb", -60.0).toFloat()
                    val bands = obj.optJSONObject("bands")
                    runOnUiThread {
                        masterMeter.setLevel(masterDb)
                        masterDbText.text = formatMeterDb(masterDb)
                        if (bands != null) {
                            for (cb in crossBands) {
                                val db = bands.optDouble(cb.id, -60.0).toFloat()
                                cb.meter?.setLevel(db)
                                cb.dbReadout?.text = formatMeterDb(db)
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
        renderEqRows()
        updateEqModeButtons()
        updateOutModeButtons()
        updateCrossToggleStyles()
    }

    override fun onResume() {
        super.onResume()
        if (hasAudioPermission()) {
            dspService?.startVisualizerIfPermitted()
            updateStatusText()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun cardBg(fill: Int, stroke: Int = lineColor, radiusDp: Int = 14): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            setStroke(dp(1), stroke)
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun buildNativeUi(): ScrollView {
        mainScroll = ScrollView(this).apply {
            setBackgroundColor(bgPage)
            isFillViewport = true
            isFocusable = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(28))
        }

        // 1. Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(14), dp(10), dp(14), dp(10))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "kupy eq · NATIVE DSP"
            textSize = 17f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(inkColor)
        })
        statusText = TextView(this).apply {
            text = "System-Wide Cross-App Audio (ไม่แชร์จอ)"
            textSize = 11f
            setTextColor(inkMuted)
        }
        titleCol.addView(statusText)
        header.addView(titleCol)

        powerBtn = Button(this).apply {
            text = "DSP: ON"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            background = cardBg(accent, accent, 12)
            setPadding(dp(14), dp(6), dp(14), dp(6))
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
        root.addView(spacer(10))

        // 2. Master VU Meter
        val masterCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val mTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        mTop.addView(sectionTitle("01 · MASTER OUTPUT LEVEL (TRUE RMS · AS PLAYED)").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        masterDbText = TextView(this).apply {
            text = "-∞ dB"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(accent)
        }
        mTop.addView(masterDbText)
        masterCard.addView(mTop)
        masterCard.addView(spacer(8))

        val masterWell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgWell, lineColor, 10)
            setPadding(dp(8), dp(8), dp(8), dp(6))
        }
        masterMeter = LedMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(18))
        }
        masterWell.addView(masterMeter)
        masterWell.addView(spacer(4))
        masterWell.addView(buildLedScaleRow())
        masterCard.addView(masterWell)
        root.addView(masterCard)
        root.addView(spacer(10))

        // 3. 6-Band Crossover (Outputs + Typed Min/Max Hz + Typed dB + Live LEDs)
        val crossCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val cHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cHeader.addView(sectionTitle("02 · ครอสโอเวอร์ 6 ย่าน (ขาออก + พิมพ์ค่าได้)").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        cHeader.addView(Button(this).apply {
            text = "รีเซ็ตครอส"
            isAllCaps = false
            textSize = 11f
            setTextColor(inkMuted)
            background = cardBg(bgModule, lineColor, 10)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            minimumHeight = 0
            minHeight = 0
            isFocusable = true
            setOnClickListener { resetCrossover() }
        })
        crossCard.addView(cHeader)
        crossCard.addView(spacer(8))

        for (cb in crossBands) {
            crossCard.addView(buildCrossBandCard(cb))
        }
        root.addView(crossCard)
        root.addView(spacer(10))

        // 4. Output / Surround Mode Selector (NO room simulator)
        val outCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        outCard.addView(sectionTitle("03 · ระบบเสียง (STEREO / MONO / 5.1 / 5.1.2 / 7.1 / 7.1.2)"))
        outCard.addView(spacer(8))

        val modes = listOf("stereo", "mono", "5.1", "5.1.2", "7.1", "7.1.2")
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        modes.forEachIndexed { idx, mode ->
            val btn = Button(this).apply {
                text = mode.uppercase()
                textSize = 12f
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    setMargins(dp(3), dp(3), dp(3), dp(3))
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
        root.addView(spacer(10))

        // 5. Graphic EQ (7 / 31 Bands + Presets + Typed dB Inputs)
        val eqCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgChassis, lineColor, 18)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        val eqHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        eqHeader.addView(sectionTitle("04 · กราฟิกอีควอไลเซอร์ (พิมพ์ค่า dB ได้)").apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        eqMode7Btn = Button(this).apply {
            text = "7 แบนด์"
            isAllCaps = false
            textSize = 11f
            minimumHeight = 0
            minHeight = 0
            minimumWidth = 0
            minWidth = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isFocusable = true
            setOnClickListener {
                if (eqMode != 7) {
                    eqMode = 7
                    updateEqModeButtons()
                    renderEqRows()
                    pushStateToService()
                }
            }
        }
        eqMode31Btn = Button(this).apply {
            text = "31 แบนด์"
            isAllCaps = false
            textSize = 11f
            minimumHeight = 0
            minHeight = 0
            minimumWidth = 0
            minWidth = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isFocusable = true
            setOnClickListener {
                if (eqMode != 31) {
                    eqMode = 31
                    updateEqModeButtons()
                    renderEqRows()
                    pushStateToService()
                }
            }
        }
        val modeWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = cardBg(bgWell, lineColor, 10)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            addView(eqMode7Btn)
            addView(eqMode31Btn)
        }
        eqHeader.addView(modeWrap)
        eqCard.addView(eqHeader)
        eqCard.addView(spacer(8))

        // Presets
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        presets10.forEach { (name, vals) ->
            presetRow.addView(Button(this).apply {
                text = name
                isAllCaps = false
                textSize = 10.5f
                setTextColor(inkColor)
                background = cardBg(bgModule, lineColor, 10)
                minimumHeight = 0
                minHeight = 0
                minimumWidth = 0
                minWidth = 0
                setPadding(dp(4), dp(7), dp(4), dp(7))
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    if (eqMode == 7) {
                        val interp = interpPreset(eq7Freqs, vals)
                        interp.copyInto(eq7Gains)
                    } else {
                        val interp = interpPreset(eq31Freqs, vals)
                        interp.copyInto(eq31Gains)
                    }
                    renderEqRows()
                    pushStateToService()
                }
            })
        }
        eqCard.addView(presetRow)
        eqCard.addView(spacer(6))

        // Band Jump Row (shown in 31-band mode)
        jumpRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val jumps = listOf("ต่ำ (20–160)" to 0, "กลาง (200–1.6k)" to 10, "แหลม (2k–20k)" to 20)
        jumps.forEach { (label, idx) ->
            jumpRow.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 10.5f
                setTextColor(inkMuted)
                background = cardBg(bgWell, lineColor, 8)
                minimumHeight = 0
                minHeight = 0
                setPadding(dp(8), dp(4), dp(8), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    val target = eqBandRows.getOrNull(idx) ?: return@setOnClickListener
                    mainScroll.post { mainScroll.smoothScrollTo(0, target.top + eqContainer.top + eqCard.top) }
                }
            })
        }
        eqCard.addView(jumpRow)
        eqCard.addView(spacer(6))

        eqContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgWell, lineColor, 12)
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        eqCard.addView(eqContainer)
        root.addView(eqCard)

        mainScroll.addView(root)
        return mainScroll
    }

    private fun buildCrossBandCard(cb: CrossBandUi): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgModule, lineColor, 14)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, 0, dp(8)) }
        }

        // Row 1: Color dot + Name + Live Range + Output ON/OFF + SOLO
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(View(this).apply {
            background = GradientDrawable().apply {
                setColor(cb.tagColor)
                cornerRadius = dp(3).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply {
                marginEnd = dp(6)
            }
        })
        topRow.addView(TextView(this).apply {
            text = cb.name
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(inkColor)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
        })
        val rangeTv = TextView(this).apply {
            text = formatRange(cb.minHz, cb.maxHz)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(inkMuted)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        cb.rangeTv = rangeTv
        topRow.addView(rangeTv)

        val soloBtn = Button(this).apply {
            text = "S"
            isAllCaps = false
            textSize = 10.5f
            minimumWidth = 0
            minWidth = 0
            minimumHeight = 0
            minHeight = 0
            setPadding(dp(9), dp(4), dp(9), dp(4))
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                soloBandId = if (soloBandId == cb.id) null else cb.id
                updateCrossToggleStyles()
                pushStateToService()
            }
        }
        cb.soloBtn = soloBtn
        topRow.addView(soloBtn)

        val outBtn = Button(this).apply {
            text = "ออก: ON"
            isAllCaps = false
            textSize = 10.5f
            minimumWidth = 0
            minWidth = 0
            minimumHeight = 0
            minHeight = 0
            setPadding(dp(10), dp(4), dp(10), dp(4))
            isFocusable = true
            setOnClickListener {
                cb.enabled = !cb.enabled
                if (cb.enabled && soloBandId != null && soloBandId != cb.id) {
                    soloBandId = null
                }
                updateCrossToggleStyles()
                pushStateToService()
            }
        }
        cb.outBtn = outBtn
        topRow.addView(outBtn)
        card.addView(topRow)
        card.addView(spacer(6))

        // Row 2: Typed Inputs — ต่ำสุด (Hz) | สูงสุด (Hz) | Gain (dB)
        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val minIn = createNumericInput(cb.minHz.toString(), decimal = false, signed = false)
        val maxIn = createNumericInput(cb.maxHz.toString(), decimal = false, signed = false)
        val gainIn = createNumericInput(formatDbNumber(cb.gainDb), decimal = true, signed = true)
        cb.minIn = minIn
        cb.maxIn = maxIn
        cb.gainIn = gainIn

        inputRow.addView(buildLabeledBox("ต่ำสุด", minIn, "Hz", 1f))
        inputRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(5), 1) })
        inputRow.addView(buildLabeledBox("สูงสุด", maxIn, "Hz", 1f))
        inputRow.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(5), 1) })
        inputRow.addView(buildLabeledBox("Gain", gainIn, "dB", 0.95f))
        card.addView(inputRow)
        card.addView(spacer(6))

        // Row 3: Gain Slider (-20.0 .. +12.0 dB, 0.5 dB step -> max = 64, 0 dB = 40)
        val sb = SeekBar(this).apply {
            max = 64
            progress = ((cb.gainDb + 20f) * 2f).roundToInt().coerceIn(0, 64)
            progressTintList = ColorStateList.valueOf(cb.tagColor)
            thumbTintList = ColorStateList.valueOf(accent)
            isFocusable = true
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser || updatingUi) return
                    val db = (progress / 2f) - 20f
                    cb.gainDb = db
                    updatingUi = true
                    cb.gainIn?.setText(formatDbNumber(db))
                    cb.gainIn?.setSelection(cb.gainIn?.text?.length ?: 0)
                    updatingUi = false
                    pushStateToService()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        cb.slider = sb
        card.addView(sb)
        card.addView(spacer(4))

        // Row 4: Live 10-segment LED Meter + Scale + Live dB readout
        val well = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(bgWell, lineColor, 8)
            setPadding(dp(8), dp(6), dp(8), dp(5))
        }
        val mRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val meter = LedMeterView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(11), 1f).apply {
                marginEnd = dp(8)
            }
        }
        cb.meter = meter
        mRow.addView(meter)
        val dbTv = TextView(this).apply {
            text = "-∞ dB"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
            setTextColor(accent)
            layoutParams = LinearLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        cb.dbReadout = dbTv
        mRow.addView(dbTv)
        well.addView(mRow)
        well.addView(spacer(3))
        well.addView(buildLedScaleRow())
        card.addView(well)

        // Wire typed input listeners
        minIn.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updatingUi) return
                val lo = s?.toString()?.toIntOrNull() ?: return
                if (lo in 20..(cb.maxHz - 10)) {
                    cb.minHz = lo
                    cb.rangeTv?.text = formatRange(cb.minHz, cb.maxHz)
                    pushStateToService()
                }
            }
        })
        minIn.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                normalizeCrossBounds(cb)
                v.clearFocus()
            }
            false
        }
        minIn.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) normalizeCrossBounds(cb) }

        maxIn.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updatingUi) return
                val hi = s?.toString()?.toIntOrNull() ?: return
                if (hi in (cb.minHz + 10)..20000) {
                    cb.maxHz = hi
                    cb.rangeTv?.text = formatRange(cb.minHz, cb.maxHz)
                    pushStateToService()
                }
            }
        })
        maxIn.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                normalizeCrossBounds(cb)
                v.clearFocus()
            }
            false
        }
        maxIn.setOnFocusChangeListener { _, hasFocus -> if (!hasFocus) normalizeCrossBounds(cb) }

        gainIn.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updatingUi) return
                val v = s?.toString()?.toFloatOrNull() ?: return
                val clamped = v.coerceIn(-20f, 12f)
                cb.gainDb = clamped
                updatingUi = true
                cb.slider?.progress = ((clamped + 20f) * 2f).roundToInt().coerceIn(0, 64)
                updatingUi = false
                pushStateToService()
            }
        })
        gainIn.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && !updatingUi) {
                updatingUi = true
                gainIn.setText(formatDbNumber(cb.gainDb))
                updatingUi = false
            }
        }

        return card
    }

    private fun normalizeCrossBounds(cb: CrossBandUi) {
        if (updatingUi) return
        val loRaw = cb.minIn?.text?.toString()?.toIntOrNull() ?: cb.minHz
        val hiRaw = cb.maxIn?.text?.toString()?.toIntOrNull() ?: cb.maxHz
        var lo = loRaw.coerceIn(20, 19990)
        var hi = hiRaw.coerceIn(30, 20000)
        if (hi < lo + 10) hi = (lo + 10).coerceAtMost(20000)
        if (lo > hi - 10) lo = (hi - 10).coerceAtLeast(20)
        cb.minHz = lo
        cb.maxHz = hi
        updatingUi = true
        cb.minIn?.setText(lo.toString())
        cb.maxIn?.setText(hi.toString())
        cb.rangeTv?.text = formatRange(lo, hi)
        updatingUi = false
        pushStateToService()
    }

    private fun resetCrossover() {
        soloBandId = null
        updatingUi = true
        for (cb in crossBands) {
            cb.minHz = cb.defaultMin
            cb.maxHz = cb.defaultMax
            cb.gainDb = 0f
            cb.enabled = true
            cb.minIn?.setText(cb.minHz.toString())
            cb.maxIn?.setText(cb.maxHz.toString())
            cb.gainIn?.setText("0.0")
            cb.slider?.progress = 40
            cb.rangeTv?.text = formatRange(cb.minHz, cb.maxHz)
        }
        updatingUi = false
        updateCrossToggleStyles()
        pushStateToService()
    }

    private fun updateCrossToggleStyles() {
        for (cb in crossBands) {
            val isSolo = soloBandId == cb.id
            val effectivelyOn = if (soloBandId != null) isSolo else cb.enabled
            cb.outBtn?.text = if (effectivelyOn) "ออก: ON" else "ปิด"
            cb.outBtn?.setTextColor(if (effectivelyOn) Color.BLACK else inkMuted)
            cb.outBtn?.background = cardBg(
                if (effectivelyOn) okGreen else bgWell,
                if (effectivelyOn) okGreen else lineColor,
                8
            )
            cb.soloBtn?.setTextColor(if (isSolo) Color.WHITE else inkMuted)
            cb.soloBtn?.background = cardBg(
                if (isSolo) accent else bgWell,
                if (isSolo) accent else lineColor,
                8
            )
        }
    }

    private fun renderEqRows() {
        eqContainer.removeAllViews()
        eqBandRows.clear()
        val freqs = if (eqMode == 7) eq7Freqs else eq31Freqs
        val labels = if (eqMode == 7) eq7Labels else eq31Labels
        val gains = if (eqMode == 7) eq7Gains else eq31Gains

        for (i in freqs.indices) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(3), 0, dp(3))
            }

            val freqTv = TextView(this).apply {
                text = "${labels[i]} Hz"
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(inkMuted)
                layoutParams = LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val valIn = createNumericInput(formatDbNumber(gains[i]), decimal = true, signed = true).apply {
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(30))
                setPadding(dp(4), dp(2), dp(4), dp(2))
                background = cardBg(bgModule, lineColor, 7)
            }
            val sb = SeekBar(this).apply {
                max = 48 // -12..+12 dB in 0.5 dB steps
                progress = ((gains[i] + 12f) * 2f).roundToInt().coerceIn(0, 48)
                progressTintList = ColorStateList.valueOf(accent)
                thumbTintList = ColorStateList.valueOf(accent2)
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser || updatingUi) return
                        val db = (progress / 2f) - 12f
                        gains[i] = db
                        updatingUi = true
                        valIn.setText(formatDbNumber(db))
                        valIn.setSelection(valIn.text.length)
                        updatingUi = false
                        pushStateToService()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }

            // Tap frequency label to reset that band to 0.0 dB
            freqTv.setOnClickListener {
                gains[i] = 0f
                updatingUi = true
                sb.progress = 24
                valIn.setText("0.0")
                updatingUi = false
                pushStateToService()
            }

            valIn.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    if (updatingUi) return
                    val v = s?.toString()?.toFloatOrNull() ?: return
                    val clamped = v.coerceIn(-12f, 12f)
                    gains[i] = clamped
                    updatingUi = true
                    sb.progress = ((clamped + 12f) * 2f).roundToInt().coerceIn(0, 48)
                    updatingUi = false
                    pushStateToService()
                }
            })
            valIn.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus && !updatingUi) {
                    updatingUi = true
                    valIn.setText(formatDbNumber(gains[i]))
                    updatingUi = false
                }
            }

            val unitTv = TextView(this).apply {
                text = "dB"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(inkMuted)
                layoutParams = LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(3)
                }
            }

            row.addView(freqTv)
            row.addView(sb)
            row.addView(valIn)
            row.addView(unitTv)
            eqContainer.addView(row)
            eqBandRows.add(row)
        }
    }

    private fun updateEqModeButtons() {
        val active7 = eqMode == 7
        eqMode7Btn.setTextColor(if (active7) Color.WHITE else inkMuted)
        eqMode7Btn.background = cardBg(if (active7) accent else Color.TRANSPARENT, Color.TRANSPARENT, 8)
        eqMode31Btn.setTextColor(if (!active7) Color.WHITE else inkMuted)
        eqMode31Btn.background = cardBg(if (!active7) accent else Color.TRANSPARENT, Color.TRANSPARENT, 8)
        jumpRow.visibility = if (eqMode == 31) View.VISIBLE else View.GONE
    }

    private fun buildLabeledBox(label: String, input: EditText, unit: String, weight: Float): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg(bgChassis, lineColor, 8)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            layoutParams = LinearLayout.LayoutParams(0, dp(32), weight)
            addView(TextView(this@MainActivity).apply {
                text = label
                textSize = 10f
                setTextColor(inkMuted)
            })
            input.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
            addView(input)
            addView(TextView(this@MainActivity).apply {
                text = unit
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(inkMuted)
            })
        }

    private fun createNumericInput(initial: String, decimal: Boolean, signed: Boolean): EditText =
        EditText(this).apply {
            setText(initial)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(inkColor)
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            background = null
            setSingleLine(true)
            setPadding(0, 0, 0, 0)
            imeOptions = EditorInfo.IME_ACTION_DONE
            var flags = InputType.TYPE_CLASS_NUMBER
            if (decimal) flags = flags or InputType.TYPE_NUMBER_FLAG_DECIMAL
            if (signed) flags = flags or InputType.TYPE_NUMBER_FLAG_SIGNED
            inputType = flags
            isFocusable = true
        }

    private fun buildLedScaleRow(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        for (lbl in ledScaleLabels) {
            addView(TextView(this@MainActivity).apply {
                text = lbl
                textSize = 8.5f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setTextColor(
                    when (lbl) {
                        "0" -> inkColor
                        "+8" -> clipRed
                        else -> inkMuted
                    }
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
        }
    }

    private fun interpPreset(targetFreqs: FloatArray, tenBand: FloatArray): FloatArray {
        val logA = presetAnchors.map { log2(it.toDouble()) }
        return FloatArray(targetFreqs.size) { idx ->
            val f = targetFreqs[idx]
            val lf = log2(f.toDouble())
            when {
                lf <= logA.first() -> tenBand.first()
                lf >= logA.last() -> tenBand.last()
                else -> {
                    var res = 0f
                    for (i in 0 until logA.size - 1) {
                        if (lf >= logA[i] && lf <= logA[i + 1]) {
                            val t = (lf - logA[i]) / (logA[i + 1] - logA[i])
                            res = ((tenBand[i] * (1 - t) + tenBand[i + 1] * t) * 2.0).roundToInt() / 2f
                            break
                        }
                    }
                    res
                }
            }
        }
    }

    private fun sectionTitle(textStr: String): TextView = TextView(this).apply {
        text = textStr
        textSize = 11f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(inkMuted)
    }

    private fun spacer(heightDp: Int) = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
    }

    private fun fmtHz(hz: Int): String = if (hz >= 1000) {
        val k = hz / 1000f
        if (hz % 1000 == 0) "${hz / 1000}k" else "${String.format(java.util.Locale.US, "%.1f", k)}k"
    } else hz.toString()

    private fun formatRange(minHz: Int, maxHz: Int): String = "${fmtHz(minHz)}–${fmtHz(maxHz)} Hz"

    private fun formatDbNumber(db: Float): String {
        val clean = if (kotlin.math.abs(db) < 0.05f) 0f else db
        return if (clean > 0f) String.format(java.util.Locale.US, "+%.1f", clean)
        else String.format(java.util.Locale.US, "%.1f", clean)
    }

    private fun formatMeterDb(db: Float): String = when {
        db <= -42f -> "-∞ dB"
        db > 0f -> String.format(java.util.Locale.US, "+%.1f dB", db)
        else -> String.format(java.util.Locale.US, "%.1f dB", if (kotlin.math.abs(db) < 0.05f) 0f else db)
    }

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
        val vu = if (dspService?.visualizerActive == true) "VU: LIVE" else "VU: รอสิทธิ์เสียง"
        statusText.text = "$kind · $backend · $vu (ไม่แชร์จอ)"
    }

    private fun pushStateToService() {
        val crossArr = JSONArray()
        for (cb in crossBands) {
            val effectivelyOn = if (soloBandId != null) soloBandId == cb.id else cb.enabled
            crossArr.put(JSONObject().apply {
                put("id", cb.id)
                put("minHz", cb.minHz)
                put("maxHz", cb.maxHz)
                put("gain", cb.gainDb.toDouble())
                put("enabled", effectivelyOn)
            })
        }
        val freqs = if (eqMode == 7) eq7Freqs else eq31Freqs
        val gains = if (eqMode == 7) eq7Gains else eq31Gains
        val bandsArr = JSONArray()
        for (i in freqs.indices) {
            bandsArr.put(JSONObject().apply {
                put("freq", freqs[i].toDouble())
                put("gain", gains[i].toDouble())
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
            updateStatusText()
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
