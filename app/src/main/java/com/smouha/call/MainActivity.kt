package com.smouha.call

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import com.smouha.call.databinding.ActivityMainBinding
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: Prefs
    private lateinit var pairing: PairingManager

    private var forceShowPair = false
    private var lastQrPayload: String = ""
    private val uiHandler = Handler(Looper.getMainLooper())
    private val pairTickRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && BridgeState.uiVisible) {
                updateFastPairBadge()
                if (pairing.hostPairWindowOpen()) {
                    uiHandler.postDelayed(this, 1000L)
                }
            }
        }
    }

    private val requestCall = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "Phone permission granted" else "Permission denied — dialer fallback will be used",
            Toast.LENGTH_SHORT
        ).show()
        refreshUi()
    }

    private val requestNotif = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional */ }

    private val requestCamera = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startQrScan()
        else Toast.makeText(this, getString(R.string.scan_need_camera), Toast.LENGTH_LONG).show()
    }

    private val scanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents ?: return@registerForActivityResult
        handleScannedPayload(contents)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = BridgeState.getPrefs(this)
        pairing = BridgeState.getPairing(this)
        AppCompatDelegate.setDefaultNightMode(prefs.themeMode)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnThemeToggle.setOnClickListener {
            val isCurrentlyDark = (resources.configuration.uiMode and
                android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
            val nextMode = if (isCurrentlyDark) {
                AppCompatDelegate.MODE_NIGHT_NO
            } else {
                AppCompatDelegate.MODE_NIGHT_YES
            }
            prefs.themeMode = nextMode
            AppCompatDelegate.setDefaultNightMode(nextMode)
        }

        binding.btnToggle.setOnClickListener { toggleBridge() }
        binding.btnPermission.setOnClickListener {
            requestCall.launch(Manifest.permission.CALL_PHONE)
        }
        binding.btnRefreshQr.setOnClickListener {
            pairing.rotateOffer()
            lastQrPayload = ""
            renderPairing()
            Toast.makeText(this, "New pair code ready", Toast.LENGTH_SHORT).show()
        }
        binding.btnCopy.setOnClickListener {
            val text = binding.payloadText.text?.toString().orEmpty()
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("smouha-pair", text))
            Toast.makeText(
                this,
                "Copied — paste in Smouha Papper → Settings → Phones",
                Toast.LENGTH_LONG
            ).show()
        }
        binding.btnTogglePair.setOnClickListener {
            forceShowPair = !forceShowPair
            renderPairing()
        }
        binding.btnScanPcQr.setOnClickListener {
            ensureCameraAndScan()
        }
        binding.btnAcceptPcPair.setOnClickListener {
            startBridgeService()
            pairing.openHostPairWindow(120_000L)
            forceShowPair = true
            renderPairing()
            startPairCountdownTicker()
            Toast.makeText(this, getString(R.string.accept_pc_pair_toast), Toast.LENGTH_LONG).show()
        }
        binding.btnClearActivity.setOnClickListener {
            ActivityLog.clear(this)
            renderActivity()
            refreshUi()
            Toast.makeText(this, "Activity log cleared", Toast.LENGTH_SHORT).show()
        }
        binding.btnSaveName.setOnClickListener {
            val name = binding.editDeviceName.text?.toString()?.trim().orEmpty()
            prefs.deviceName = name.ifBlank { "ds60-phone1" }
            Toast.makeText(this, "Saved: ${prefs.deviceName}", Toast.LENGTH_SHORT).show()
            refreshUi()
            renderPairing()
        }
        binding.switchAutoStart.setOnCheckedChangeListener { _, checked ->
            prefs.autoStart = checked
        }
        binding.btnOverlay.setOnClickListener {
            BatteryHelper.openOverlaySettings(this)
            binding.root.postDelayed({ refreshUi(); renderSettings() }, 800)
        }
        binding.btnBatteryOpt.setOnClickListener {
            BatteryHelper.openOptimizationSettings(this)
            binding.root.postDelayed({ renderSettings() }, 800)
        }

        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> showPanel(0)
                R.id.nav_activity -> {
                    showPanel(1)
                    renderActivity()
                }
                R.id.nav_settings -> {
                    showPanel(2)
                    renderSettings()
                }
            }
            true
        }

        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotif.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        startBridgeService()
        showPanel(0)
        refreshUi()
        renderPairing()
    }

    private fun startPairCountdownTicker() {
        uiHandler.removeCallbacks(pairTickRunnable)
        uiHandler.post(pairTickRunnable)
    }

    private fun updateFastPairBadge() {
        val open = pairing.hostPairWindowOpen()
        val ip = NetworkUtils.localIpv4() ?: "—"
        val qc = NetworkUtils.quickCode(ip) ?: "—"
        if (open) {
            val remSec = pairing.hostPairRemainingSec()
            binding.pairWindowBadge.visibility = View.VISIBLE
            binding.pairWindowBadge.text = "OPEN · ${remSec}s"
            binding.pairWindowBadge.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.success_soft)
            )
            binding.pairWindowBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.pairHint.text = getString(R.string.accept_pc_pair_hint, qc)
        } else {
            binding.pairWindowBadge.visibility = View.GONE
            val paired = prefs.hasPairedSession()
            binding.pairHint.text = getString(
                if (paired) R.string.pair_connected_hint else R.string.pair_hint,
                qc
            )
        }
    }

    override fun onStart() {
        super.onStart()
        BridgeState.uiVisible = true
        BridgeState.uiListener = {
            refreshUi()
            renderPairing()
            if (binding.panelActivity.visibility == View.VISIBLE) {
                renderActivity()
            }
        }
        startPairCountdownTicker()
    }

    override fun onStop() {
        BridgeState.uiVisible = false
        BridgeState.uiListener = null
        uiHandler.removeCallbacks(pairTickRunnable)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        if (prefs.autoStart && !BridgeState.running) {
            BridgeState.ensureServerRunning(applicationContext)
        }
        refreshUi()
        renderPairing()
        if (binding.panelActivity.visibility == View.VISIBLE) renderActivity()
        if (binding.panelSettings.visibility == View.VISIBLE) renderSettings()
    }

    private fun showPanel(index: Int) {
        binding.panelHome.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.panelActivity.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.panelSettings.visibility = if (index == 2) View.VISIBLE else View.GONE
    }

    private fun toggleBridge() {
        if (BridgeState.running) {
            BridgeState.stopServer()
            val i = Intent(this, CallBridgeService::class.java).apply {
                action = CallBridgeService.ACTION_STOP
            }
            try {
                startService(i)
            } catch (_: Exception) {
            }
            refreshUi()
        } else {
            startBridgeService()
            refreshUi()
        }
    }

    private fun startBridgeService() {
        BridgeState.ensureServerRunning(applicationContext)
        val i = Intent(this, CallBridgeService::class.java).apply {
            action = CallBridgeService.ACTION_START
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i)
            } else {
                startService(i)
            }
        } catch (_: Exception) {
        }
    }

    private fun hasCallPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun refreshUi() {
        val ip = NetworkUtils.localIpv4()
        val qc = NetworkUtils.quickCode(ip)
        val running = BridgeState.running
        val sessionsCount = prefs.sessionTokens().size
        val counts = ActivityLog.todayCounts(this)

        binding.homeDeviceName.text = prefs.deviceName
        binding.homeSubtitle.text = if (running) {
            getString(R.string.status_running, ip ?: "—", Prefs.PORT) + (if (qc != null) " · Code $qc" else "")
        } else {
            getString(R.string.status_stopped)
        }

        binding.kpiBridge.text = if (running) "Online" else "Offline"
        binding.kpiBridge.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.success else R.color.danger)
        )
        binding.kpiBridgeSub.text = "$sessionsCount PC${if (sessionsCount == 1) "" else "s"} paired"

        binding.kpiNetwork.text = ip ?: "No Wi‑Fi"
        binding.kpiPortSub.text = if (qc != null) "Code: $qc" else "Port ${Prefs.PORT}"

        binding.kpiTodayTotal.text = counts.total.toString()
        binding.kpiTodaySub.text = "${counts.calls} Call · ${counts.whatsapp} WA"

        binding.statusPill.text = if (running) "Online · ${Prefs.PORT}" else "Offline"
        binding.statusPill.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, if (running) R.color.success_soft else R.color.danger_soft)
        )
        binding.statusPill.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.success else R.color.danger)
        )

        binding.btnToggle.text =
            if (running) getString(R.string.stop_bridge) else getString(R.string.start_bridge)

        binding.btnOverlay.visibility = if (BatteryHelper.canDrawOverlays(this)) View.GONE else View.VISIBLE
        if (hasCallPermission()) {
            binding.btnPermission.visibility = View.GONE
            binding.permReadyLabel.visibility = View.VISIBLE
            binding.permReadyLabel.backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.success_soft)
            )
        } else {
            binding.btnPermission.visibility = View.VISIBLE
            binding.permReadyLabel.visibility = View.GONE
        }

        val last = ActivityLog.list(this).firstOrNull()
        if (last != null) {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            val kind = when (last.kind) {
                "whatsapp" -> "WHATSAPP"
                "pair" -> "PAIRED"
                else -> "CALL"
            }
            val st = if (last.ok) "OK" else "FAIL"
            binding.lastActionText.text =
                "$kind · ${last.phone} · $st (${fmt.format(Date(last.ts))})\n${last.detail}"
            binding.lastActionText.setTextColor(
                ContextCompat.getColor(this, if (last.ok) R.color.success else R.color.danger)
            )
        } else {
            binding.lastActionText.text = getString(R.string.no_activity)
            binding.lastActionText.setTextColor(ContextCompat.getColor(this, R.color.muted))
        }
    }

    private fun ensureCameraAndScan() {
        val ok = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (ok) startQrScan()
        else requestCamera.launch(Manifest.permission.CAMERA)
    }

    private fun startQrScan() {
        startBridgeService()
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(getString(R.string.scan_pc_qr_hint))
            setBeepEnabled(false)
            setOrientationLocked(false)
            setBarcodeImageEnabled(false)
        }
        scanLauncher.launch(options)
    }

    private fun handleScannedPayload(raw: String) {
        val text = raw.trim()
        val ip = NetworkUtils.localIpv4() ?: "—"
        val qc = NetworkUtils.quickCode(ip) ?: ip
        try {
            val json = JSONObject(text)
            val secret = json.optString("secret", "").trim()
            if (secret.length < 4) {
                Toast.makeText(this, getString(R.string.scan_bad), Toast.LENGTH_LONG).show()
                return
            }
            val exp = json.optLong("exp", 0L)
            pairing.acceptPcOffer(secret, exp)
            renderPairing()
            startPairCountdownTicker()
            Toast.makeText(
                this,
                "QR Scanned. Phone IP: $ip (Code: $qc) — PC connecting…",
                Toast.LENGTH_LONG
            ).show()
            ActivityLog.add(this, "pair", qc, true, "QR scanned (IP $ip · Code $qc)")
            refreshUi()
        } catch (_: Exception) {
            if (text.length in 4..64 && text.all { it.isLetterOrDigit() }) {
                pairing.acceptPcOffer(text, 0L)
                renderPairing()
                startPairCountdownTicker()
                Toast.makeText(
                    this,
                    "QR Scanned. Phone IP: $ip (Code: $qc) — PC connecting…",
                    Toast.LENGTH_LONG
                ).show()
                refreshUi()
            } else {
                Toast.makeText(this, getString(R.string.scan_bad), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun generateQrBitmap(content: String, sizePx: Int = 420): Bitmap? {
        return try {
            val matrix = MultiFormatWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            for (x in 0 until sizePx) {
                for (y in 0 until sizePx) {
                    bmp.setPixel(x, y, if (matrix[x, y]) Color.parseColor("#0F172A") else Color.WHITE)
                }
            }
            bmp
        } catch (_: Exception) {
            null
        }
    }

    private fun renderPairing() {
        val ip = NetworkUtils.localIpv4()
        val payload = pairing.buildPayloadJson(ip)
        binding.payloadText.text = payload
        binding.brandTag.text = "${Prefs.BRAND_TAG} · v${Prefs.VERSION}"

        updateFastPairBadge()

        if (forceShowPair) {
            binding.pairCodeBlock.visibility = View.VISIBLE
            binding.btnTogglePair.text = getString(R.string.hide_pair)
            if (payload != lastQrPayload) {
                lastQrPayload = payload
                generateQrBitmap(payload)?.let { binding.qrImageView.setImageBitmap(it) }
            }
        } else {
            binding.pairCodeBlock.visibility = View.GONE
            binding.btnTogglePair.text = getString(R.string.show_pair)
        }
    }

    private fun renderActivity() {
        val list = binding.activityList
        list.removeAllViews()
        val entries = ActivityLog.list(this)
        binding.activityEmpty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE
        val fmt = SimpleDateFormat("dd MMM · HH:mm:ss", Locale.getDefault())
        val density = resources.displayMetrics.density
        val padH = (16 * density).toInt()
        val padV = (14 * density).toInt()
        val gap = (10 * density).toInt()

        for (e in entries) {
            val card = MaterialCardView(this).apply {
                setCardBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.surface))
                radius = 14f * density
                cardElevation = 0f
                strokeWidth = (1 * density).toInt().coerceAtLeast(1)
                strokeColor = ContextCompat.getColor(this@MainActivity, R.color.border)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = gap }
            }

            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, padV, padH, padV)
            }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val badgeText = when (e.kind) {
                "whatsapp" -> "WHATSAPP"
                "pair" -> "PAIRED"
                else -> "CALL"
            }
            val titleView = TextView(this).apply {
                text = "$badgeText · ${e.phone}"
                textSize = 14f
                setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL))
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val statusView = TextView(this).apply {
                text = if (e.ok) "OK" else "FAIL"
                textSize = 11f
                setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL))
                setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
                setBackgroundResource(R.drawable.bg_pill)
                backgroundTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (e.ok) R.color.success_soft else R.color.danger_soft
                    )
                )
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (e.ok) R.color.success else R.color.danger
                    )
                )
            }

            topRow.addView(titleView)
            topRow.addView(statusView)

            val subView = TextView(this).apply {
                text = "${fmt.format(Date(e.ts))} · ${e.detail}"
                textSize = 12f
                fontFeatureSettings = "tnum"
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.muted))
                setPadding(0, (6 * density).toInt(), 0, 0)
            }

            inner.addView(topRow)
            inner.addView(subView)
            card.addView(inner)
            list.addView(card)
        }
    }

    private fun renderSettings() {
        val unrestricted = BatteryHelper.isIgnoringOptimizations(this)
        binding.batteryStatusText.text = getString(
            if (unrestricted) R.string.battery_status_ok else R.string.battery_status_bad
        )
        binding.btnBatteryOpt.visibility = if (unrestricted) View.GONE else View.VISIBLE

        binding.editDeviceName.setText(prefs.deviceName)
        binding.switchAutoStart.isChecked = prefs.autoStart
        val ip = NetworkUtils.localIpv4() ?: "—"
        val qc = NetworkUtils.quickCode(ip) ?: "—"
        binding.settingsMeta.text =
            "Version: ${Prefs.VERSION}\nDevice ID: ${prefs.deviceId}\nIP: $ip (Code: $qc)\nPort: ${Prefs.PORT}\nPaired PCs: ${prefs.sessionTokens().size}\nDirect WhatsApp (Overlay): ${if (BatteryHelper.canDrawOverlays(this)) "ON" else "OFF"}\nBattery Unrestricted: ${if (unrestricted) "ON" else "OFF"}\nCPU WakeLock: ACTIVE\nToken Storage: AndroidKeyStore AES-256-GCM"
    }
}
