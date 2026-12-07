package com.phonecast.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.net.NetworkInterface
import java.net.SocketException
import java.util.Locale
import kotlin.random.Random

class MainActivity : AppCompatActivity() {

    private var castService: CastService? = null
    private var isBound = false

    private lateinit var statusTextView: TextView
    private lateinit var linkTextView: TextView
    private lateinit var qrImageView: ImageView
    private lateinit var actionButton: Button

    private var currentPin: String = ""
    private var currentUrl: String = ""

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CastService.LocalBinder
            castService = binder.getService()
            isBound = true
            castService?.onStateChangedListener = {
                runOnUiThread { updateUi() }
            }
            updateUi()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            castService = null
            isBound = false
            updateUi()
        }
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val serviceIntent = Intent(this, CastService::class.java).apply {
                putExtra(CastService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(CastService.EXTRA_RESULT_DATA, result.data)
                putExtra(CastService.EXTRA_PIN, currentPin)
                putExtra(CastService.EXTRA_URL, currentUrl)
            }
            ContextCompat.startForegroundService(this, serviceIntent)
            bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        } else {
            Toast.makeText(this, "Screen capture permission denied", Toast.LENGTH_SHORT).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startCastingFlow()
        } else {
            Toast.makeText(this, "Notification permission required for casting", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Build Programmatic UI (No XML layout used)
        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(48, 64, 48, 48)
            setBackgroundColor(Color.parseColor("#F8F9FA"))
        }

        val titleTextView = TextView(this).apply {
            text = "Phone Cast"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            setTextColor(Color.parseColor("#1A1C1E"))
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        rootLayout.addView(titleTextView)

        statusTextView = TextView(this).apply {
            text = "Ready to cast"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#44474E"))
            gravity = Gravity.CENTER
            setPadding(0, 16, 0, 32)
        }
        rootLayout.addView(statusTextView)

        linkTextView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.parseColor("#0061A4"))
            gravity = Gravity.CENTER
            movementMethod = LinkMovementMethod.getInstance()
            visibility = View.GONE
            setPadding(0, 16, 0, 32)
        }
        rootLayout.addView(linkTextView)

        qrImageView = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(600, 600).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = 16
                bottomMargin = 32
            }
            visibility = View.GONE
        }
        rootLayout.addView(qrImageView)

        actionButton = Button(this).apply {
            text = "Start Casting"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#0061A4"))
            setPadding(32, 24, 32, 24)
            setOnClickListener {
                if (castService?.isCasting() == true) {
                    stopCastingFlow()
                } else {
                    checkPermissionsAndStart()
                }
            }
        }
        rootLayout.addView(actionButton)

        setContentView(rootLayout)

        // Bind existing service if running
        val serviceIntent = Intent(this, CastService::class.java)
        bindService(serviceIntent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun checkPermissionsAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startCastingFlow()
    }

    private fun startCastingFlow() {
        val ipAddress = getWifiIpAddress()
        if (ipAddress == null) {
            statusTextView.text = "Connect to Wi-Fi"
            Toast.makeText(this, "Please connect to a Wi-Fi network", Toast.LENGTH_LONG).show()
            return
        }

        currentPin = String.format("%04d", Random.nextInt(10000))
        currentUrl = "http://$ipAddress:${CastService.PORT}/?pin=$currentPin"

        try {
            val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val intent = projectionManager.createScreenCaptureIntent()
            projectionLauncher.launch(intent)
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "Screen projection is not supported or disabled on this device", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopCastingFlow() {
        castService?.stopCasting()
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        updateUi()
    }

    private fun updateUi() {
        val isCasting = castService?.isCasting() == true

        if (isCasting) {
            statusTextView.text = "Casting active"
            actionButton.text = "Stop Casting"
            actionButton.setBackgroundColor(Color.parseColor("#BA1A1A"))

            linkTextView.visibility = View.VISIBLE
            val spannable = SpannableString(currentUrl)
            val clickableSpan = object : ClickableSpan() {
                override fun onClick(widget: View) {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    val clip = android.content.ClipData.newPlainText("PhoneCast Link", currentUrl)
                    clipboard.setPrimaryClip(clip)
                    Toast.makeText(this@MainActivity, "Link copied to clipboard", Toast.LENGTH_SHORT).show()
                }
            }
            spannable.setSpan(clickableSpan, 0, currentUrl.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            linkTextView.text = spannable

            val qrBitmap = generateQrCode(currentUrl, 600, 600)
            if (qrBitmap != null) {
                qrImageView.setImageBitmap(qrBitmap)
                qrImageView.visibility = View.VISIBLE
            } else {
                qrImageView.visibility = View.GONE
            }
        } else {
            val ipAddress = getWifiIpAddress()
            statusTextView.text = if (ipAddress != null) "Ready to cast ($ipAddress)" else "Connect to Wi-Fi"
            actionButton.text = "Start Casting"
            actionButton.setBackgroundColor(Color.parseColor("#0061A4"))

            linkTextView.visibility = View.GONE
            qrImageView.visibility = View.GONE
        }
    }

    private fun getWifiIpAddress(): String? {
        try {
            // 1. Try WifiManager first
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager != null && wifiManager.isWifiEnabled) {
                val ipInt = wifiManager.connectionInfo.ipAddress
                if (ipInt != 0) {
                    val ip = String.format(
                        Locale.US,
                        "%d.%d.%d.%d",
                        ipInt and 0xff,
                        ipInt shr 8 and 0xff,
                        ipInt shr 16 and 0xff,
                        ipInt shr 24 and 0xff
                    )
                    // Ensure it is not loopback, zero, or carrier CGNAT
                    if (ip != "0.0.0.0" && !ip.startsWith("10.255.")) {
                        return ip
                    }
                }
            }

            // 2. Iterate network interfaces strictly looking for wlan/eth/ap/swlan
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var wlanIp: String? = null
            var fallbackIp: String? = null

            for (networkInterface in interfaces) {
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                
                val name = networkInterface.name.lowercase(Locale.US)
                
                // Hard filter out any non-Wi-Fi / cellular / VPN / P2P interface
                val isWifiInterface = name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap") || name.startsWith("eth")
                if (!isWifiInterface) {
                    continue
                }

                val addresses = networkInterface.inetAddresses
                for (inetAddress in addresses) {
                    if (inetAddress.isLoopbackAddress) continue

                    val hostAddress = inetAddress.hostAddress ?: continue
                    if (hostAddress.contains(":")) continue // Skip IPv6
                    if (hostAddress.startsWith("10.255.")) continue // HARD REJECT cellular CGNAT range

                    wlanIp = hostAddress
                    break
                }
                if (wlanIp != null) return wlanIp
            }

            // 3. Final fallback across any non-cellular interface if wlan wasn't named standard
            if (wlanIp == null) {
                for (networkInterface in interfaces) {
                    if (!networkInterface.isUp || networkInterface.isLoopback) continue
                    val name = networkInterface.name.lowercase(Locale.US)
                    if (name.contains("rmnet") || name.contains("ccmni") || name.contains("p2p") || 
                        name.contains("tun") || name.contains("dummy") || name.contains("pdp") || name.contains("v4-")) {
                        continue
                    }
                    val addresses = networkInterface.inetAddresses
                    for (inetAddress in addresses) {
                        if (inetAddress.isLoopbackAddress) continue
                        val hostAddress = inetAddress.hostAddress ?: continue
                        if (hostAddress.contains(":")) continue
                        if (hostAddress.startsWith("10.255.")) continue
                        fallbackIp = hostAddress
                        break
                    }
                    if (fallbackIp != null) break
                }
            }

            return wlanIp ?: fallbackIp
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

    private fun generateQrCode(text: String, width: Int, height: Int): Bitmap? {
        return try {
            val qrCodeWriter = QRCodeWriter()
            val bitMatrix = qrCodeWriter.encode(text, BarcodeFormat.QR_CODE, width, height)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
            for (x in 0 until width) {
                for (y in 0 until height) {
                    bitmap.setPixel(x, y, if (bitMatrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            bitmap
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    override fun onDestroy() {
        if (isBound) {
            unbindService(serviceConnection)
            isBound = false
        }
        super.onDestroy()
    }
}
