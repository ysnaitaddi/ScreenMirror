package com.screenmirror.sender

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.screenmirror.sender.databinding.ActivityMainBinding
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private var isStreaming = false

    // Request media projection permission
    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            startScreenCapture(result.resultCode, result.data!!)
        } else {
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
            updateUI(false)
        }
    }

    // Request notification permission (Android 13+)
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            requestMediaProjection()
        } else {
            Toast.makeText(this, "Notification permission needed for background service", Toast.LENGTH_SHORT).show()
            updateUI(false)
        }
    }

    // Request microphone permission (required for voice streaming)
    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            checkNotificationPermissionThenContinue()
        } else {
            Toast.makeText(this, "Microphone permission is required to share voice", Toast.LENGTH_SHORT).show()
            updateUI(false)
        }
    }

    // Request camera permission for QR scan
    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            launchQrScanner()
        } else {
            Toast.makeText(this, "Camera permission is required for QR scanning", Toast.LENGTH_SHORT).show()
        }
    }

    // QR scanner result
    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents?.trim()
        if (contents.isNullOrEmpty()) return@registerForActivityResult

        if (applyReceiverFromQr(contents)) {
            Toast.makeText(this, "Receiver loaded from QR", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Invalid QR. Expected ws://IP:PORT/stream", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        mediaProjectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager

        // Show device IP
        showDeviceIP()

        // Load saved IP
        val prefs = getSharedPreferences("screen_mirror", MODE_PRIVATE)
        val savedIP = prefs.getString("receiver_ip", "")
        if (!savedIP.isNullOrEmpty()) {
            binding.ipInput.setText(savedIP)
        }

        // Scan QR button
        binding.btnScanQr.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED
            ) {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            } else {
                launchQrScanner()
            }
        }

        // Connect button
        binding.btnConnect.setOnClickListener {
            if (isStreaming) {
                stopScreenCapture()
            } else {
                val ip = binding.ipInput.text.toString().trim()
                if (ip.isEmpty()) {
                    binding.ipInputLayout.error = "Enter the receiver IP address"
                    return@setOnClickListener
                }
                binding.ipInputLayout.error = null

                // Save IP for next time
                prefs.edit().putString("receiver_ip", ip).apply()

                ensureStreamingPermissionsAndStart()
            }
        }
    }

    private fun ensureStreamingPermissionsAndStart() {
        // First ask for microphone permission (voice streaming)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        checkNotificationPermissionThenContinue()
    }

    private fun checkNotificationPermissionThenContinue() {
        // Then check notification permission (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }

        requestMediaProjection()
    }

    private fun launchQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("Scan receiver QR code")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        qrScanLauncher.launch(options)
    }

    private fun applyReceiverFromQr(contents: String): Boolean {
        // Preferred QR value: ws://<ip>:<port>/stream (as generated by receiver)
        val uri = runCatching { Uri.parse(contents) }.getOrNull()
        if (uri != null && !uri.scheme.isNullOrBlank()) {
            val host = uri.host
            if (!host.isNullOrBlank() && isValidIpv4(host)) {
                val port = if (uri.port > 0) uri.port.toString() else "3000"
                binding.ipInput.setText(host)
                binding.portInput.setText(port)
                binding.ipInputLayout.error = null
                return true
            }
        }

        // Fallback: plain "ip" or "ip:port"
        val match = Regex("""^(\d{1,3}(?:\.\d{1,3}){3})(?::(\d{1,5}))?$""").matchEntire(contents)
        if (match != null) {
            val ip = match.groupValues[1]
            val port = match.groupValues.getOrNull(2).orEmpty().ifEmpty { "3000" }
            if (isValidIpv4(ip) && port.toIntOrNull() in 1..65535) {
                binding.ipInput.setText(ip)
                binding.portInput.setText(port)
                binding.ipInputLayout.error = null
                return true
            }
        }

        return false
    }

    private fun isValidIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        return parts.all { it.toIntOrNull() in 0..255 }
    }

    private fun requestMediaProjection() {
        updateUI(true)
        binding.statusText.text = "Requesting permission..."
        mediaProjectionLauncher.launch(mediaProjectionManager.createScreenCaptureIntent())
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        val ip = binding.ipInput.text.toString().trim()
        val port = binding.portInput.text.toString().trim().ifEmpty { "3000" }
        val wsUrl = "ws://$ip:$port/stream"

        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_START
            putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(ScreenCaptureService.EXTRA_DATA, data)
            putExtra(ScreenCaptureService.EXTRA_WS_URL, wsUrl)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }

        isStreaming = true
        updateUI(true)
        binding.statusText.text = "Connecting to $ip..."

        // Monitor connection status
        ScreenCaptureService.statusCallback = { status ->
            runOnUiThread {
                binding.statusText.text = status
            }
        }
    }

    private fun stopScreenCapture() {
        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        }
        startService(intent)

        isStreaming = false
        updateUI(false)
    }

    private fun updateUI(streaming: Boolean) {
        if (streaming) {
            binding.btnConnect.text = "Disconnect"
            binding.btnConnect.setBackgroundColor(
                ContextCompat.getColor(this, com.google.android.material.R.color.design_default_color_error)
            )
            binding.ipInput.isEnabled = false
            binding.portInput.isEnabled = false
            binding.btnScanQr.isEnabled = false
            binding.statusIndicator.visibility = View.VISIBLE
        } else {
            binding.btnConnect.text = "Connect & Mirror"
            binding.btnConnect.setBackgroundColor(
                ContextCompat.getColor(this, R.color.accent_purple)
            )
            binding.ipInput.isEnabled = true
            binding.portInput.isEnabled = true
            binding.btnScanQr.isEnabled = true
            binding.statusIndicator.visibility = View.GONE
            binding.statusText.text = "Not connected"
        }
    }

    private fun showDeviceIP() {
        try {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val ipAddress = wifiManager.connectionInfo.ipAddress
            val ip = String.format(
                "%d.%d.%d.%d",
                ipAddress and 0xff,
                ipAddress shr 8 and 0xff,
                ipAddress shr 16 and 0xff,
                ipAddress shr 24 and 0xff
            )
            binding.deviceIpText.text = "This device: $ip"
        } catch (e: Exception) {
            binding.deviceIpText.text = "This device: Unable to detect IP"
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isStreaming) {
            stopScreenCapture()
        }
    }
}
