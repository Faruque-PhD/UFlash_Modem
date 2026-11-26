package com.uflash.probe

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import java.io.File

class MainActivity : Activity() {

    private val logBuf = StringBuilder()
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var tx: TorchTx
    private lateinit var rx: RxAnalyzer
    private lateinit var rxSpinner: Spinner
    private var camIds: List<String> = emptyList()

    private lateinit var etRates: EditText
    private lateinit var etSecs: EditText
    private lateinit var etFpsTx: EditText
    private lateinit var etExp: EditText
    private lateinit var etIso: EditText
    private lateinit var etFpsRx: EditText
    private lateinit var etKnown: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        camIds = cm.cameraIdList.toList()
        tx = TorchTx(this) { s -> log(s) }
        rx = RxAnalyzer(this, { s -> setStatus(s) }, { s -> log(s) })

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }

        root.addView(title("UFlash probe  -  Galaxy A34 rolling-shutter test"))
        val row1 = LinearLayout(this)
        row1.addView(button("Capability report") { Thread { log(CapabilityReport.build(this)) }.start() }, weight())
        row1.addView(button("Save + share log") { shareLog() }, weight())
        root.addView(row1)

        root.addView(title("TX  (phone that blinks the flash)"))
        etRates = edit("10,20,50,100,180,360", "toggles/s list")
        etSecs = edit("3", "seconds each")
        etFpsTx = edit("30", "per-frame fps")
        root.addView(label("Sweep toggle rates (state changes per second):")); root.addView(etRates)
        root.addView(label("Seconds per rate / per-frame test:")); root.addView(etSecs)
        val row2 = LinearLayout(this)
        row2.addView(button("TX: setTorchMode sweep") {
            val rates = etRates.text.toString().split(",").mapNotNull { it.trim().toDoubleOrNull() }
            val secs = etSecs.text.toString().toDoubleOrNull() ?: 3.0
            Thread { tx.runSweep(rates, secs) }.start()
        }, weight())
        root.addView(row2)
        root.addView(label("Per-frame Camera2 torch burst, fps:")); root.addView(etFpsTx)
        val row3 = LinearLayout(this)
        row3.addView(button("TX: per-frame burst") {
            val secs = etSecs.text.toString().toDoubleOrNull()?.toInt() ?: 3
            val fps = etFpsTx.text.toString().toIntOrNull() ?: 30
            Thread { tx.runPerFrame(secs, fps) }.start()
        }, weight())
        row3.addView(button("Stop TX") { tx.cancel = true }, weight())
        root.addView(row3)

        root.addView(title("RX  (camera that looks at the flash)"))
        rxSpinner = Spinner(this)
        rxSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, camIds.map { describe(cm, it) })
        rxSpinner.setSelection(defaultRx(cm))
        root.addView(rxSpinner)
        etExp = edit("300", "exposure us")
        etIso = edit("100", "ISO")
        etFpsRx = edit("30", "fps")
        etKnown = edit("0", "known TX toggles/s (0 = unknown)")
        root.addView(label("Exposure (microseconds):")); root.addView(etExp)
        root.addView(label("ISO:")); root.addView(etIso)
        root.addView(label("Frame rate:")); root.addView(etFpsRx)
        root.addView(label("Known TX toggles/s for row-time calibration:")); root.addView(etKnown)
        val row4 = LinearLayout(this)
        row4.addView(button("RX start") {
            rx.start(
                camIds[rxSpinner.selectedItemPosition],
                etExp.text.toString().toLongOrNull() ?: 300L,
                etIso.text.toString().toIntOrNull() ?: 100,
                etFpsRx.text.toString().toIntOrNull() ?: 30,
                etKnown.text.toString().toDoubleOrNull() ?: 0.0
            )
        }, weight())
        row4.addView(button("RX stop") { rx.stop() }, weight())
        row4.addView(button("Dump profile") {
            log(rx.dumpProfile()?.let { "profile saved: $it" } ?: "no frame analysed yet")
        }, weight())
        root.addView(row4)

        statusView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setPadding(0, 16, 0, 16) }
        root.addView(statusView)
        logView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 10f }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        log(if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) "Camera permission granted" else "Camera permission DENIED")
    }

    override fun onPause() {
        super.onPause()
        rx.stop()
        tx.cancel = true
    }

    // ---------------------------------------------------------------- helpers
    private fun log(s: String) {
        synchronized(logBuf) { logBuf.appendLine(s) }
        runOnUiThread { logView.append(s + "\n") }
    }

    private fun setStatus(s: String) = runOnUiThread { statusView.text = s }

    private fun shareLog() {
        val f = File(getExternalFilesDir(null), "uflash_probe_log_${System.currentTimeMillis()}.txt")
        val text = synchronized(logBuf) { logBuf.toString() }
        f.writeText(text)
        log("log saved: ${f.absolutePath}")
        val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
        startActivity(Intent.createChooser(i, "Share probe log"))
    }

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

    /** Prefer a back camera WITHOUT flash (ultra-wide/macro) so one phone can loop back on itself. */
    private fun defaultRx(cm: CameraManager): Int {
        val i = camIds.indexOfFirst {
            val c = cm.getCameraCharacteristics(it)
            c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK &&
                c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true
        }
        return if (i >= 0) i else 0
    }

    private fun title(t: String) = TextView(this).apply {
        text = t; textSize = 15f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 28, 0, 8)
    }
    private fun label(t: String) = TextView(this).apply { text = t; textSize = 12f }
    private fun edit(def: String, hint: String) = EditText(this).apply {
        setText(def); this.hint = hint; setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }
    private fun button(t: String, onClick: () -> Unit) = Button(this).apply {
        text = t; isAllCaps = false; textSize = 12f
        setOnClickListener { onClick() }
    }
    private fun weight() = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
}
