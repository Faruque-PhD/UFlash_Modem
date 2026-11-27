package com.uflash.probe

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.util.Log
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.File
import kotlin.math.abs

class MainActivity : Activity() {

    private val logBuf = StringBuilder()
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var decodedView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tx: UflashTx
    private lateinit var spatialTx: SpatialTx
    private lateinit var rx: UflashRx
    private lateinit var rxSpinner: Spinner
    private var camIds: List<String> = emptyList()
    private var lastSent: List<Int> = emptyList()

    private lateinit var etPayload: EditText
    private lateinit var etBitMs: EditText
    private lateinit var etExp: EditText
    private lateinit var etIso: EditText
    private lateinit var etFps: EditText
    private lateinit var spPayloadMode: Spinner
    private lateinit var spFec: Spinner
    private lateinit var spMod: Spinner

    private val fecOptions = listOf("1/2 (robust)", "2/3", "3/4", "7/8 (fast)")
    private val punctureFor = listOf(
        ConvCodec.RATE_HALF,
        ConvCodec.RATE_TWO_THIRDS,
        ConvCodec.RATE_THREE_QUARTERS,
        ConvCodec.RATE_SEVEN_EIGHTHS
    )
    private val bitPeriod get() = (etBitMs.text.toString().toLongOrNull() ?: 6L).coerceIn(2L, 200L)
    private val modulation get() = spMod.selectedItem?.toString() ?: "OOK"
    private val spatialBars get() = when (modulation) {
        "Screen 4-bar" -> 4
        "Screen 8-bar" -> 8
        else -> 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        camIds = cm.cameraIdList.toList()
        tx = UflashTx(this) { s -> log(s) }
        spatialTx = SpatialTx(this) { s -> log(s) }
        rx = UflashRx(this, { s -> setStatus(s) }, { s -> log(s) })

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }

        root.addView(title("U-Flash modem  -  optical embedding link"))
        val row0 = LinearLayout(this)
        row0.addView(button("Capability report") { Thread { log(CapabilityReport.build(this)) }.start() }, weight())
        row0.addView(button("Save + share log") { shareLog() }, weight())
        root.addView(row0)

        // ---- TX panel ------------------------------------------------------------------------
        root.addView(title("TX  (phone with the flashlight)"))
        spPayloadMode = spinner(listOf("Random 980-bit (PRBS)", "Text message", "Hex bits"))
        root.addView(label("Payload source:")); root.addView(spPayloadMode)
        etPayload = edit("SOS", "payload text or hex")
        root.addView(label("Payload text / hex (used when not random):")); root.addView(etPayload)
        val rowGen = LinearLayout(this)
        rowGen.addView(button("Generate 980-bit") { etPayload.setText(Prbs.bits(980).joinToString("")) }, weight())
        rowGen.addView(button("Clear log") { synchronized(logBuf) { logBuf.clear() }; logView.text = "" }, weight())
        root.addView(rowGen)

        spFec = spinner(fecOptions); spFec.setSelection(3)
        spMod = spinner(listOf("OOK", "4-PPM", "Screen 4-bar", "Screen 8-bar"))
        val rowCfg = LinearLayout(this)
        rowCfg.addView(spFec, weight()); rowCfg.addView(spMod, weight())
        root.addView(label("FEC / modulation:")); root.addView(rowCfg)

        etBitMs = edit("6", "ms per bit")
        root.addView(label("Bit period (ms) - 6 ms ~ 167 bps, 5 ms ~ 200 bps:")); root.addView(etBitMs)
        val rowTx = LinearLayout(this)
        rowTx.addView(button("TX: Send embedding") { send() }, weight())
        rowTx.addView(button("Stop TX") { tx.cancel = true; spatialTx.cancel = true }, weight())
        root.addView(rowTx)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        root.addView(progress)

        // ---- RX panel ------------------------------------------------------------------------
        root.addView(title("RX  (camera looking at the flash)"))
        rxSpinner = Spinner(this)
        rxSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, camIds.map { describe(cm, it) })
        rxSpinner.setSelection(defaultRx(cm))
        root.addView(rxSpinner)

        etExp = edit("300", "exposure us")
        etIso = edit("100", "ISO")
        etFps = edit("30", "fps")
        val rowCfgRx = LinearLayout(this)
        rowCfgRx.addView(etExp, weight()); rowCfgRx.addView(etIso, weight()); rowCfgRx.addView(etFps, weight())
        root.addView(label("Exposure (us) / ISO / fps:")); root.addView(rowCfgRx)
        root.addView(label("Bit period / FEC / modulation must match TX. 4-PPM uses 35ms sub-slots (2x slower). Screen modes use 30fps frames; point TX screen at RX camera."))
        val rowRx = LinearLayout(this)
        rowRx.addView(button("RX start") { startRx() }, weight())
        rowRx.addView(button("RX stop") { rx.stop() }, weight())
        root.addView(rowRx)

        statusView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setPadding(0, 12, 0, 12) }
        root.addView(statusView)
        decodedView = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; text = "decoded: —"
            setTextColor(Color.rgb(0, 200, 120)); setPadding(0, 8, 0, 8)
        }
        root.addView(decodedView)
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 10f }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private fun payloadBits(): List<Int> {
        return when (spPayloadMode.selectedItemPosition) {
            0 -> Prbs.bits(980)
            1 -> {
                val bs = etPayload.text.toString().toByteArray(Charsets.UTF_8)
                val out = ArrayList<Int>()
                for (b in bs) for (i in 7 downTo 0) out.add((b.toInt() shr i) and 1)
                // Variable-length experiment: send only the real bits, no 980-bit padding.
                out
            }
            else -> {
                val s = etPayload.text.toString().replace(" ", "")
                val out = ArrayList<Int>()
                for (c in s) when (c) {
                    '0', '1' -> out.add(c - '0')
                    in '0'..'9' -> for (i in 3 downTo 0) out.add(((c - '0') shr i) and 1)
                    in 'a'..'f', in 'A'..'F' -> {
                        val v = c.digitToInt(16)
                        for (i in 3 downTo 0) out.add((v shr i) and 1)
                    }
                }
                if (out.isEmpty()) Prbs.bits(980) else out
            }
        }
    }

    private fun send() {
        val payload = payloadBits()
        lastSent = payload
        val punc = punctureFor[spFec.selectedItemPosition]
        val mod = modulation
        val frame = UflashLink.buildFrame(payload, punc)
        Log.d("UF_TX", "frameBits=${frame.joinToString("")}")
        // 4-PPM uses four bit-period sub-slots per two frame bits, i.e. two slots per bit.
        // Screen modes serialize N bits per 30 fps camera frame instead of one bit per slot.
        val bars = spatialBars
        val fps = etFps.text.toString().toIntOrNull()?.coerceIn(1, 120) ?: 30
        val onAirMs = when {
            bars > 0 -> Math.ceil(frame.size / bars.toDouble()).toLong() * 1000L / fps
            mod == "4-PPM" -> frame.size * 2L * bitPeriod
            else -> frame.size * bitPeriod
        }
        val bps = when {
            bars > 0 -> bars * fps.toDouble()
            mod == "4-PPM" -> 2000.0 / (4L * bitPeriod)
            else -> 1000.0 / bitPeriod
        }
        log("TX: ${payload.size} payload bits -> ${frame.size} on-air bits, ~${onAirMs / 1000.0}s @ $bps bps, FEC=${fecOptions[spFec.selectedItemPosition]}")
        Thread {
            val ms = if (bars > 0) {
                spatialTx.transmit(frame, bars, fps) { done, total ->
                    runOnUiThread { progress.progress = (100 * done / maxOf(1, total)).toInt() }
                }
            } else {
                tx.transmit(frame, bitPeriod, mod) { done, total ->
                    runOnUiThread { progress.progress = (100 * done / maxOf(1, total)).toInt() }
                }
            }
            log("TX done in ${ms}ms")
        }.start()
    }

    private fun startRx() {
        val punc = punctureFor[spFec.selectedItemPosition]
        rx.start(
            camIds[rxSpinner.selectedItemPosition],
            etExp.text.toString().toLongOrNull() ?: 300L,
            etIso.text.toString().toIntOrNull() ?: 100,
            etFps.text.toString().toIntOrNull() ?: 30,
            bitPeriod, punc, modulation
        ) { bits ->
            runOnUiThread {
                val ber = if (lastSent.size == bits.size && lastSent.isNotEmpty())
                    "  BER=%.2f%%".format(100.0 * bits.indices.count { lastSent[it] != bits[it] } / bits.size.toDouble())
                else ""
                decodedView.text = "decoded ${bits.size} bits${ber}: ${bits.joinToString("").take(80)}"
            }
        }
    }

    private fun shareLog() {
        val f = File(getExternalFilesDir(null), "uflash_modem_log_${System.currentTimeMillis()}.txt")
        val text = synchronized(logBuf) { logBuf.toString() }
        f.writeText(text)
        log("log saved: ${f.absolutePath}")
        val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
        startActivity(Intent.createChooser(i, "Share modem log"))
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        log(if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) "Camera permission granted" else "Camera permission DENIED")
    }

    override fun onPause() { super.onPause(); rx.stop(); tx.cancel = true }

    private fun log(s: String) {
        synchronized(logBuf) { logBuf.appendLine(s) }
        runOnUiThread { logView.append(s + "\n") }
    }
    private fun setStatus(s: String) = runOnUiThread { statusView.text = s }

    private fun describe(cm: CameraManager, id: String): String {
        val c = cm.getCameraCharacteristics(id)
        val facing = when (c.get(CameraCharacteristics.LENS_FACING)) {
            CameraCharacteristics.LENS_FACING_BACK -> "back"
            CameraCharacteristics.LENS_FACING_FRONT -> "front"
            else -> "ext"
        }
        val f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val flash = if (c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) " +flash" else ""
        return "id $id  $facing  f=${f}mm$flash"
    }

    private fun defaultRx(cm: CameraManager): Int {
        val i = camIds.indexOfFirst {
            val c = cm.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true
        }
        return if (i >= 0) i else 0
    }

    private fun title(t: String) = TextView(this).apply {
        text = t; textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 20, 0, 8)
    }
    private fun label(t: String) = TextView(this).apply { text = t; textSize = 12f }
    private fun edit(def: String, hint: String) = EditText(this).apply {
        setText(def); this.hint = hint; setSingleLine(); inputType = InputType.TYPE_CLASS_TEXT
    }
    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 11f; setOnClickListener { onClick() }
    }
    private fun <T> spinner(items: List<T>): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
    }
    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
}
