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
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.InputType
import android.util.Log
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
import android.util.Size
import java.util.Locale
import kotlin.math.abs

class MainActivity : Activity() {

    private val logBuf = StringBuilder()
    private lateinit var sessionLog: SessionLog
    private lateinit var logView: TextView
    private lateinit var statusView: TextView
    private lateinit var decodedView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var tx: UflashTx
    private lateinit var rx: UflashRx
    private lateinit var hsProbe: HsProbe
    private lateinit var n60Probe: Normal60Probe
    private lateinit var rxSpinner: Spinner
    private lateinit var rxSizeSpinner: Spinner
    private val rxSizes = listOf("1280x720 (default)", "1440x1080 (4:3)", "1920x1080", "960x720", "800x600", "640x480")
    private var camIds: List<String> = emptyList()
    private var lastSent: List<Int> = emptyList()
    private var lastStatusLogMs = 0L
    private var offlineArmed = false
    private var wakeLock: PowerManager.WakeLock? = null
    private lateinit var btnOffline: Button
    private val offlineHandler = Handler(Looper.getMainLooper())
    private val offlineHeartbeat = object : Runnable {
        override fun run() {
            if (!offlineArmed) return
            val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                pm.currentThermalStatus else -1
            val rxActive = if (::rx.isInitialized) rx.active else false
            val txActive = if (::tx.isInitialized) tx.running else false
            log("OFFLINE_HEARTBEAT battery=${battery}% thermal=$thermal " +
                "rxActive=$rxActive txActive=$txActive file=${sessionLog.file.name}")
            offlineHandler.postDelayed(this, 2_000L)
        }
    }

    private lateinit var etPayload: EditText
    private lateinit var etBitMs: EditText
    private lateinit var etExp: EditText
    private lateinit var etIso: EditText
    private lateinit var etFps: EditText
    private lateinit var etRepeat: EditText
    private lateinit var etAmbientLux: EditText
    private lateinit var etGammaWeber: EditText
    private lateinit var etKMap: EditText
    private lateinit var etOmega: EditText
    private lateinit var etBurst: EditText
    private lateinit var spPayloadMode: Spinner
    private lateinit var spFec: Spinner
    private lateinit var spMod: Spinner
    private lateinit var spRll: Spinner

    private val fecOptions = listOf("1/2 (robust)", "2/3", "3/4", "7/8 (fast)")
    private val rllOptions = listOf("4B5B (baseline)", "Adaptive (d,k camera-aware, inferred)", "Manchester (k=2)")
    private val punctureFor = listOf(
        ConvCodec.RATE_HALF,
        ConvCodec.RATE_TWO_THIRDS,
        ConvCodec.RATE_THREE_QUARTERS,
        ConvCodec.RATE_SEVEN_EIGHTHS
    )
    private val bitPeriod get() = (etBitMs.text.toString().toLongOrNull() ?: 2L).coerceIn(1L, 200L)
    private val modulation get() = when (spMod.selectedItemPosition) {
        0 -> UflashRx.MOD_ROLLING
        1 -> UflashRx.MOD_ROLLING_GAP2
        2 -> "OOK"
        else -> "4-PPM"
    }

    private fun manualAmbientLux(): Double? = etAmbientLux.text.toString().trim().toDoubleOrNull()

    private fun effectiveAmbientLux(): Double = manualAmbientLux() ?: rxAmbientLux()

    private fun applyRllTuningFromUi() {
        val gw = etGammaWeber.text.toString().split(",").map { it.trim() }
        gw.getOrNull(0)?.toDoubleOrNull()?.let { AdaptiveRll.gamma = it.coerceIn(0.5, 4.0) }
        gw.getOrNull(1)?.toDoubleOrNull()?.let { AdaptiveRll.weberFraction = it.coerceIn(0.001, 0.5) }
        val ks = etKMap.text.toString().split(",").map { it.trim().toIntOrNull() }
        ks.getOrNull(0)?.let { AdaptiveRll.kDark = it.coerceIn(2, 10) }
        ks.getOrNull(1)?.let { AdaptiveRll.kMid = it.coerceIn(2, 10) }
        ks.getOrNull(2)?.let { AdaptiveRll.kBright = it.coerceIn(2, 10) }
    }

    private fun selectedRllCodec(ambientLux: Double = effectiveAmbientLux()): RllCodec {
        applyRllTuningFromUi()
        return when (spRll.selectedItemPosition) {
            1 -> AdaptiveRll.forAmbientLux(ambientLux)
            2 -> ManchesterRllCodec
            else -> Rll4b5bCodec
        }
    }

    private fun rxAmbientLux(): Double = if (::rx.isInitialized) rx.lastAmbientLux else 0.0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sessionLog = SessionLog(this)
        installCrashHandler()
        val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        camIds = cm.cameraIdList.toList()
        tx = UflashTx(this) { s -> log(s) }
        rx = UflashRx(this, { s -> setStatus(s) }, { s -> log(s) }, { s -> log("RX_DIAG $s") })
        hsProbe = HsProbe(this) { s -> log(s) }
        n60Probe = Normal60Probe(this) { s -> log(s) }
        log("Recording started: ${sessionLog.file.name}")

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }

        root.addView(title("U-Flash modem  -  rolling shutter RS-OOK (768-bit default)"))
        val row0 = LinearLayout(this)
        row0.addView(button("Capability report") { Thread { log(CapabilityReport.build(this)) }.start() }, weight())
        row0.addView(button("Share session log") { shareLog() }, weight())
        root.addView(row0)
        val rowOffline = LinearLayout(this)
        btnOffline = button("Arm offline run") { setOfflineArmed(!offlineArmed) }
        rowOffline.addView(btnOffline, weight())
        rowOffline.addView(button("Export log") { exportSessionLog() }, weight())
        root.addView(rowOffline)
        root.addView(label("Offline/underwater: arm before sealing. Events are written immediately; " +
            "Export copies to Documents/UFlashLogs."))

        // ---- TX panel ------------------------------------------------------------------------
        root.addView(title("TX  (phone with the flashlight)"))
        spPayloadMode = spinner(listOf("Random 768-bit (PRBS)", "Text message", "Hex bits"))
        root.addView(label("Payload source:")); root.addView(spPayloadMode)
        etPayload = edit("SOS", "payload text or hex")
        root.addView(label("Payload text / hex (used when not random):")); root.addView(etPayload)
        val rowGen = LinearLayout(this)
        rowGen.addView(button("Generate 768-bit") { etPayload.setText(Prbs.bits(768).joinToString("")) }, weight())
        rowGen.addView(button("RS 180bps target") { applyRollingPreset() }, weight())
        rowGen.addView(button("2sym/frame 10ms") { applyGapAware2SymPreset() }, weight())
        rowGen.addView(button("Clear log view") {
            synchronized(logBuf) { logBuf.clear() }
            logView.text = ""
            log("Log view cleared; recording continues in ${sessionLog.file.name}")
        }, weight())
        root.addView(rowGen)

        spFec = spinner(fecOptions); spFec.setSelection(0)
        spMod = spinner(listOf("RS-OOK (target)", "RS-GAP2 (2sym/frame gap-skip)", "OOK (legacy)", "4-PPM (legacy)"))
        spRll = spinner(rllOptions); spRll.setSelection(0)
        val rowCfg = LinearLayout(this)
        rowCfg.addView(spFec, weight()); rowCfg.addView(spMod, weight())
        root.addView(label("FEC / modulation:")); root.addView(rowCfg)
        root.addView(label("RLL (paper: camera-aware RLL; 4B5B is baseline):")); root.addView(spRll)
        val rowRll = LinearLayout(this)
        etAmbientLux = edit("", "ambient lux (blank=sensor)")
        etGammaWeber = edit("2.2,0.02", "gamma,weber (inferred)")
        etKMap = edit("6,4,3", "kDark,kMid,kBright (inferred)")
        rowRll.addView(etAmbientLux, weight()); rowRll.addView(etGammaWeber, weight()); rowRll.addView(etKMap, weight())
        root.addView(label("RLL tune (inferred): ambientLux override, gamma,weberFraction, kDark,kMid,kBright"))
        root.addView(rowRll)
        val rowTune = LinearLayout(this)
        etOmega = edit("0.5", "omega (tau=mu+omega*sigma)")
        etBurst = edit("1.0,0.25,16,20,1", "alpha,beta,window,unrel,enabled")
        rowTune.addView(etOmega, weight()); rowTune.addView(etBurst, weight())
        root.addView(label("RX tune (inferred): omega for adaptive threshold; burst Viterbi alpha,beta,window,unreliableAbs,enabled"))
        root.addView(rowTune)

        etBitMs = edit("6", "ms per LED slot")
        root.addView(label("LED slot (ms) - RS target = 2ms + 1/2 FEC (~192 payload bps); 6ms fallback = ~64 payload bps. Neither decoded in HW tests.")); root.addView(etBitMs)
        etRepeat = edit("1", "TX repeat count")
        root.addView(label("TX repeats (gap-aware experiment: repeat same frame N times with 500ms dark gap):")); root.addView(etRepeat)
        val rowTx = LinearLayout(this)
        rowTx.addView(button("TX: Send embedding") { send() }, weight())
        rowTx.addView(button("Stop TX") { tx.cancel = true }, weight())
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
        etIso = edit("400", "ISO")
        etFps = edit("30", "fps")
        val rowCfgRx = LinearLayout(this)
        rowCfgRx.addView(etExp, weight()); rowCfgRx.addView(etIso, weight()); rowCfgRx.addView(etFps, weight())
        root.addView(label("Exposure (us) / ISO / fps:")); root.addView(rowCfgRx)
        rxSizeSpinner = Spinner(this)
        rxSizeSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, rxSizes)
        root.addView(label("RX size (YUV):")); root.addView(rxSizeSpinner)
        root.addView(label("RS-OOK: Camera2 YUV at 30fps; SENSOR_ROLLING_SHUTTER_SKEW maps sensor rows to LED slots. No verified 180bps decode on these A34s."))
        val rowRx = LinearLayout(this)
        rowRx.addView(button("RX start") { startRx() }, weight())
        rowRx.addView(button("RX stop") { rx.stop(); log("RX stopped by user") }, weight())
        root.addView(rowRx)
        val rowCap = LinearLayout(this)
        rowCap.addView(button("CAP dump") { dumpCapabilities() }, weight())
        rowCap.addView(button("Skew probe") { probeSkews() }, weight())
        root.addView(rowCap)
        val rowHs = LinearLayout(this)
        rowHs.addView(button("HS 120 probe") { hsProbe.start(120) }, weight())
        rowHs.addView(button("HS 240 probe") { hsProbe.start(240) }, weight())
        rowHs.addView(button("HS stop") { hsProbe.stop() }, weight())
        root.addView(rowHs)
        val rowN60 = LinearLayout(this)
        rowN60.addView(button("N60 1080p") { n60Probe.start(60, 1920, 1080) }, weight())
        rowN60.addView(button("N60 720p") { n60Probe.start(60, 1280, 720) }, weight())
        rowN60.addView(button("N60 stop") { n60Probe.stop() }, weight())
        root.addView(rowN60)

        statusView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 11f; setPadding(0, 12, 0, 12) }
        root.addView(statusView)
        decodedView = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 11f; text = "decoded: —"
            setTextColor(Color.rgb(0, 200, 120)); setPadding(0, 8, 0, 8)
        }
        root.addView(decodedView)
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE; textSize = 10f
            text = synchronized(logBuf) { logBuf.toString() }
        }
        root.addView(logView)

        setContentView(ScrollView(this).apply { addView(root) })
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
    }

    private fun applyRollingPreset() {
        spFec.setSelection(0)          // 1/2 rate
        spMod.setSelection(0)          // RS-OOK
        etBitMs.setText("33")          // 1 symbol per camera frame at 30fps (stable)
        etExp.setText("300")
        etIso.setText("800")
        etFps.setText("30")
        etRepeat.setText("0")          // 0 = continuous until Stop TX
        spPayloadMode.setSelection(1)
        etPayload.setText("SOS")
        log("STABLE preset (white-paper path): RS-OOK 33ms 1sym/frame, 1/2 FEC, 4B5B, 30fps, repeat=continuous, SOS. GAP2 is experimental.")
    }

    private fun applyGapAware2SymPreset() {
        // EXPERIMENTAL: phase-fragile on A34. Kept for A/B only.
        spFec.setSelection(0)          // 1/2
        spMod.setSelection(1)          // RS-GAP2
        spRll.setSelection(0)          // 4B5B baseline
        etBitMs.setText("10")
        etExp.setText("300")
        etIso.setText("400")
        etFps.setText("30")
        etRepeat.setText("8")
        spPayloadMode.setSelection(1)  // Text
        etPayload.setText("SOS")
        log("EXPERIMENTAL GAP2 preset: RS-GAP2 10ms 1/2 30fps repeat=8 SOS RLL=4B5B (phase-fragile; not stable path).")
    }

    private fun applyRsOok1SymPreset() {
        spFec.setSelection(0)
        spMod.setSelection(0) // RS-OOK
        etBitMs.setText("33")
        etExp.setText("300")
        etIso.setText("800")
        etFps.setText("30")
        etRepeat.setText("0")
        spPayloadMode.setSelection(1)
        etPayload.setText("SOS")
        log("STABLE RS-OOK preset: 33ms 1sym/frame, 1/2 FEC, 30fps, repeat=continuous, SOS.")
    }

    private fun payloadBits(): List<Int> {
        return when (spPayloadMode.selectedItemPosition) {
            0 -> Prbs.bits(768)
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
                if (out.isEmpty()) Prbs.bits(768) else out
            }
        }
    }

    private fun send() {
        val payload = payloadBits()
        lastSent = payload
        val punc = punctureFor[spFec.selectedItemPosition]
        val mod = modulation
        val repeatRaw = (etRepeat.text.toString().toIntOrNull() ?: 1)
        val continuous = repeatRaw <= 0
        val repeats = if (continuous) Int.MAX_VALUE else repeatRaw.coerceIn(1, 1000)
        val rll = selectedRllCodec()
        val frame = UflashLink.buildFrame(payload, punc,
            mod == UflashRx.MOD_ROLLING || mod == UflashRx.MOD_ROLLING_GAP2,
            mod == UflashRx.MOD_ROLLING_GAP2, rll)
        // 4-PPM uses four bit-period sub-slots per two frame bits, i.e. two slots per bit.
        val onAirMs = when (mod) {
            "4-PPM" -> frame.size * 2L * bitPeriod
            UflashRx.MOD_ROLLING_GAP2 -> {
                val n = frame.size
                if (n <= 0) 0L else ((n - 1) / 2L) * 33L + ((n - 1) % 2L) * bitPeriod + bitPeriod
            }
            else -> frame.size * bitPeriod
        }
        val slotBps = if (mod == "4-PPM") 2000.0 / (4L * bitPeriod) else 1000.0 / bitPeriod
        val payloadBps = if (onAirMs > 0L) payload.size * 1000.0 / onAirMs else 0.0
        val gapMs = 500L
        val totalMs = if (continuous) Long.MAX_VALUE else onAirMs * repeats + gapMs * (repeats - 1).coerceAtLeast(0)
        log("TX: ${payload.size} payload bits -> ${frame.size} on-air bits, ~${onAirMs / 1000.0}s/frame " +
            "@ ${slotBps.toInt()} slots/s, ${payloadBps.toInt()} payload bps/frame, " +
            "FEC=${fecOptions[spFec.selectedItemPosition]}, mod=$mod, rll=${rll.params.name}, " +
            "ambientLux=${"%.1f".format(effectiveAmbientLux())} manual=${manualAmbientLux()!=null} " +
            "gamma=${AdaptiveRll.gamma} weber=${AdaptiveRll.weberFraction} kMap=${AdaptiveRll.kDark}/${AdaptiveRll.kMid}/${AdaptiveRll.kBright}, repeats=${if (continuous) "continuous" else repeats.toString()}, " +
            "interFrameGapMs=$gapMs, estTotal=${if (continuous) "continuous" else (totalMs / 1000.0).toString() + "s"}")
        Thread {
            tx.cancel = false
            var totalSentMs = 0L
            val framePeriodNs = 33_333_333L
            var r = 0
            while (!tx.cancel && (continuous || r < repeats)) {
                r++
                // GAP2 is experimental/phase-fragile; stable path should use RS-OOK continuous repeat.
                val phaseOffsetNs = if (mod == UflashRx.MOD_ROLLING_GAP2) 4_000_000L else 0L
                log("TX_REPEAT start $r/${if (continuous) "∞" else repeats}" + if (mod == UflashRx.MOD_ROLLING_GAP2) " phase=${phaseOffsetNs/1_000_000}ms" else "")
                val ms = tx.transmit(frame, bitPeriod, mod, { done, total ->
                    runOnUiThread {
                        progress.progress = if (continuous) (100 * done / maxOf(1, total)) else (100 * ((r - 1) * total + done) / maxOf(1, total * repeats)).toInt()
                    }
                }, resetCancel = false, framePeriodNs = framePeriodNs, phaseOffsetNs = phaseOffsetNs)
                totalSentMs += ms
                log("TX_REPEAT done $r/${if (continuous) "∞" else repeats} in ${ms}ms")
                if (!tx.cancel && (continuous || r < repeats)) {
                    try { Thread.sleep(gapMs) } catch (_: InterruptedException) {}
                }
            }
            log("TX done repeats=$r totalMs=$totalSentMs")
        }.start()
    }

    private fun selectedRxSize(): Size? {
        val s = rxSizes.getOrNull(rxSizeSpinner.selectedItemPosition) ?: return null
        return when {
            s.startsWith("1280x720") -> null // preserve existing default selection logic
            s.startsWith("1440x1080") -> Size(1440, 1080)
            s.startsWith("1920x1080") -> Size(1920, 1080)
            s.startsWith("960x720") -> Size(960, 720)
            s.startsWith("800x600") -> Size(800, 600)
            s.startsWith("640x480") -> Size(640, 480)
            else -> null
        }
    }

    private fun dumpCapabilities() {
        val camId = camIds.getOrNull(rxSpinner.selectedItemPosition) ?: camIds.firstOrNull() ?: "0"
        Thread {
            try { CamCapabilityProbe.dump(this, camId) { s -> log(s) } }
            catch (e: Exception) { log("CAP dump failed: ${e.message}") }
        }.start()
    }

    private fun probeSkews() {
        val camId = camIds.getOrNull(rxSpinner.selectedItemPosition) ?: camIds.firstOrNull() ?: "0"
        val sizes = listOf(
            Size(640, 480), Size(720, 480), Size(960, 720), Size(1280, 720),
            Size(1440, 1080), Size(1920, 1080), Size(1440, 1440), Size(2880, 2160)
        )
        log("SKEW_PROBE starting for cam=$camId sizes=${sizes.map { "${it.width}x${it.height}" }}")
        CamCapabilityProbe.probeSkews(this, camId, sizes, { s -> log(s) }) { }
    }

    private fun startRx() {
        val punc = punctureFor[spFec.selectedItemPosition]
        val reference = payloadBits()
        val refSource = when (spPayloadMode.selectedItemPosition) {
            0 -> "PRBS(seed=0xACE1)"
            1 -> "text"
            else -> "hex"
        }
        val rll = selectedRllCodec()
        val omega = etOmega.text.toString().trim().toDoubleOrNull() ?: 0.5
        val b = etBurst.text.toString().split(",").map { it.trim() }
        val burstCfg = BurstMetricConfig(
            alpha = b.getOrNull(0)?.toDoubleOrNull() ?: 1.0,
            beta = b.getOrNull(1)?.toDoubleOrNull() ?: 0.25,
            window = b.getOrNull(2)?.toIntOrNull() ?: 16,
            unreliableAbs = b.getOrNull(3)?.toIntOrNull() ?: 20,
            enabled = (b.getOrNull(4)?.toIntOrNull() ?: 1) != 0
        )
        rx.omega = omega
        rx.burstCfg = burstCfg
        log("RX_REFERENCE source=$refSource bits=${reference.size} crc16=${Crc16.compute(reference)} rll=${rll.params.name} ambientLux=${"%.1f".format(effectiveAmbientLux())} manual=${manualAmbientLux()!=null} gamma=${AdaptiveRll.gamma} weber=${AdaptiveRll.weberFraction} kMap=${AdaptiveRll.kDark}/${AdaptiveRll.kMid}/${AdaptiveRll.kBright} omega=$omega burst=alpha=${burstCfg.alpha},beta=${burstCfg.beta},w=${burstCfg.window},unrel=${burstCfg.unreliableAbs},en=${burstCfg.enabled}")
        rx.start(
            camIds[rxSpinner.selectedItemPosition],
            etExp.text.toString().toLongOrNull() ?: 300L,
            etIso.text.toString().toIntOrNull() ?: 100,
            etFps.text.toString().toIntOrNull() ?: 30,
            bitPeriod, punc, modulation, reference.size, reference,
            targetSize = selectedRxSize(),
            rll = rll
        ) { bits ->
            runOnUiThread {
                val m = rx.metricsSnapshot()
                val ber = when {
                    m.ber != null -> String.format(
                        Locale.US, "  BER=%.3f%% (%d/%d)", m.ber * 100.0,
                        m.bitErrors, m.bitsCompared)
                    lastSent.size == bits.size && lastSent.isNotEmpty() -> {
                        val errors = bits.indices.count { lastSent[it] != bits[it] }
                        String.format(Locale.US, "  BER=%.3f%% (%d/%d)",
                            100.0 * errors / bits.size, errors, bits.size)
                    }
                    else -> ""
                }
                decodedView.text = "decoded ${bits.size} bits${ber}: ${bits.joinToString("").take(80)}"
            }
        }
    }

    private fun shareLog() {
        log("Share requested; session file: ${sessionLog.file.absolutePath}")
        val text = try { sessionLog.file.readText(Charsets.UTF_8) }
        catch (e: Exception) { synchronized(logBuf) { logBuf.toString() } + "\nLOG_READ_ERROR $e\n" }
        val i = Intent(Intent.ACTION_SEND).apply { type = "text/plain"; putExtra(Intent.EXTRA_TEXT, text) }
        startActivity(Intent.createChooser(i, "Share U-Flash session log"))
    }

    private fun exportSessionLog() {
        val src = sessionLog.file
        log("EXPORT_REQUEST source=${src.absolutePath} ${UnderwaterLog.exportNote(this)}")
        Thread {
            val dest = UnderwaterLog.exportToDocuments(this, src)
            if (dest != null) log("EXPORT_OK ${dest.absolutePath}")
            else log("EXPORT_FAIL source=${src.absolutePath} ${UnderwaterLog.exportNote(this)}")
        }.start()
    }

    private fun setOfflineArmed(on: Boolean) {
        if (on == offlineArmed) return
        offlineArmed = on
        if (on) {
            val wl = wakeLock ?: run {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "UFlashProbe:OfflineRun").apply {
                    setReferenceCounted(false)
                    wakeLock = this
                }
            }
            if (!wl.isHeld) wl.acquire()
            log("OFFLINE_MODE ON wakeLock=held session=${sessionLog.file.absolutePath} " +
                UnderwaterLog.exportNote(this))
            offlineHandler.removeCallbacks(offlineHeartbeat)
            offlineHandler.post(offlineHeartbeat)
        } else {
            offlineHandler.removeCallbacks(offlineHeartbeat)
            if (wakeLock?.isHeld == true) wakeLock?.release()
            log("OFFLINE_MODE OFF wakeLock=released session=${sessionLog.file.absolutePath}")
        }
        if (::btnOffline.isInitialized)
            btnOffline.text = if (on) "Disarm offline run" else "Arm offline run"
    }

    private fun installCrashHandler() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                sessionLog.append("FATAL_EXCEPTION thread=${thread.name} " +
                    "${error.javaClass.name}: ${error.message}\n${Log.getStackTraceString(error)}")
                if (wakeLock?.isHeld == true) wakeLock?.release()
            } catch (_: Throwable) {
                // Best effort only; never mask the original crash.
            }
            if (previous != null) previous.uncaughtException(thread, error)
            else android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        log(if (res.isNotEmpty() && res[0] == PackageManager.PERMISSION_GRANTED) "Camera permission granted" else "Camera permission DENIED")
    }

    override fun onPause() {
        super.onPause()
        if (!offlineArmed) { rx.stop(); tx.cancel = true }
        log("APP_PAUSE elapsed_session_ms=${sessionLog.sessionDurationMs()} offlineArmed=$offlineArmed")
    }

    override fun onDestroy() {
        offlineHandler.removeCallbacks(offlineHeartbeat)
        if (wakeLock?.isHeld == true) wakeLock?.release()
        try { if (::hsProbe.isInitialized) hsProbe.stop() } catch (_: Exception) {}
        try { if (::n60Probe.isInitialized) n60Probe.stop() } catch (_: Exception) {}
        log("SESSION_END elapsed_session_ms=${sessionLog.sessionDurationMs()} offlineArmed=$offlineArmed")
        super.onDestroy()
    }

    private fun log(s: String) {
        try { sessionLog.append(s) }
        catch (e: Exception) { android.util.Log.e("UF_SESSION", "Could not persist session log", e) }
        val displayText = synchronized(logBuf) {
            logBuf.appendLine(s)
            if (logBuf.length > 32_000) logBuf.delete(0, logBuf.length - 24_000)
            logBuf.toString()
        }
        if (::logView.isInitialized) runOnUiThread {
            if (logView.length() > 32_000) logView.text = displayText else logView.append(s + "\n")
        }
    }
    private fun setStatus(s: String) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastStatusLogMs >= 1_000L) {
            lastStatusLogMs = now
            log("RX_STATUS ${s.replace('\n', ' ')}")
            if (::rx.isInitialized) logLinkMetrics(rx.metricsSnapshot())
        }
        runOnUiThread { statusView.text = s }
    }

    /**
     * Persist link-quality numbers separately from the human-readable status line.
     *
     * BER is only present when RX has a reference payload. PER is attempt-based: failed
     * frame-decode attempts divided by all frame-decode attempts. SNR is an optical luma
     * estimate, not an RF SNR.
     */
    private fun logLinkMetrics(m: RxLinkMetrics) {
        val ber = m.ber?.let { String.format(Locale.US, "%.6f", it) } ?: "NA"
        val berPct = m.ber?.let { String.format(Locale.US, "%.3f", it * 100.0) } ?: "NA"
        val per = m.perAttempt?.let { String.format(Locale.US, "%.4f", it) } ?: "NA"
        val perPct = m.perAttempt?.let { String.format(Locale.US, "%.2f", it * 100.0) } ?: "NA"
        log(String.format(
            Locale.US,
            "LINK_METRIC fps=%.1f snr_db_est=%.2f luma_lo=%.1f luma_hi=%.1f " +
                "luma_swing=%.1f noise_sigma=%.2f ber=%s ber_pct=%s " +
                "bit_errors=%d bits_compared=%d per_attempt=%s per_attempt_pct=%s " +
                "attempts=%d failures=%d decoded=%d erasures=%d soft_bits=%d " +
                "erasure_rate=%.4f skew_ms=%.3f row_ns=%.2f lock_score=%d failure=%s",
            m.fps, m.snrDbEst, m.lumaLo, m.lumaHi, m.lumaSwing, m.noiseSigma,
            ber, berPct, m.bitErrors, m.bitsCompared, per, perPct,
            m.decodeAttempts, m.decodeFailures, m.decodedFrames,
            m.erasures, m.softBits, m.erasureRate, m.skewMs, m.rowNs,
            m.lockScore, m.lastFailure.ifEmpty { "none" }
        ))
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
