package com.phonecast.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer

class CastService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): CastService = this@CastService
    }

    private val binder = LocalBinder()

    private var serverSocket: ServerSocket? = null
    private var isRunning = false

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var handlerThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var currentPin: String = ""
    private var streamUrl: String = ""

    private var latestJpegFrame: ByteArray? = null
    private val frameLock = Object()

    private var lastFrameTimeMs: Long = 0L

    var onStateChangedListener: (() -> Unit)? = null

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopCasting()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntParameterCompat(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = intent?.getParcelableExtraCompat<Intent>(EXTRA_RESULT_DATA)
        val pin = intent?.getStringExtra(EXTRA_PIN) ?: ""
        val url = intent?.getStringExtra(EXTRA_URL) ?: ""

        if (resultCode != 0 && resultData != null && pin.isNotEmpty()) {
            startCasting(resultCode, resultData, pin, url)
        }

        return START_NOT_STICKY
    }

    private fun startCasting(resultCode: Int, resultData: Intent, pin: String, url: String) {
        if (isRunning) return

        this.currentPin = pin
        this.streamUrl = url
        this.isRunning = true

        // 1. Show Foreground Notification first (Android 14 rules)
        val notification = createNotification()
        startForeground(NOTIFICATION_ID, notification)

        // 2. Start HandlerThread for ImageReader processing
        val thread = HandlerThread("ImageReaderThread")
        thread.start()
        this.handlerThread = thread
        val handler = Handler(thread.looper)
        this.backgroundHandler = handler

        // 3. Get MediaProjection
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        this.mediaProjection = projection

        // 4. Register MediaProjection.Callback BEFORE createVirtualDisplay() (Android 14 rules)
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCasting()
            }
        }, handler)

        // 5. Setup Display Metrics & ImageReader
        val metrics = resources.displayMetrics
        val rawWidth = metrics.widthPixels
        val rawHeight = metrics.heightPixels

        val maxDim = 1280
        val scale = if (Math.max(rawWidth, rawHeight) > maxDim) {
            maxDim.toFloat() / Math.max(rawWidth, rawHeight).toFloat()
        } else {
            1.0f
        }

        var scaledWidth = (rawWidth * scale).toInt()
        var scaledHeight = (rawHeight * scale).toInt()

        // Ensure even dimensions
        if (scaledWidth % 2 != 0) scaledWidth -= 1
        if (scaledHeight % 2 != 0) scaledHeight -= 1
        if (scaledWidth < 2) scaledWidth = 2
        if (scaledHeight < 2) scaledHeight = 2

        val reader = ImageReader.newInstance(scaledWidth, scaledHeight, PixelFormat.RGBA_8888, 2)
        this.imageReader = reader

        reader.setOnImageAvailableListener({ readerInstance ->
            processImage(readerInstance, scaledWidth, scaledHeight)
        }, handler)

        // 6. Create VirtualDisplay
        this.virtualDisplay = projection.createVirtualDisplay(
            "PhoneCastDisplay",
            scaledWidth,
            scaledHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler
        )

        // 7. Start HTTP Server
        Thread({
            runHttpServer()
        }, "HttpServerThread").start()

        onStateChangedListener?.invoke()
    }

    private fun processImage(reader: ImageReader, targetWidth: Int, targetHeight: Int) {
        var image: Image? = null
        try {
            image = reader.acquireLatestImage()
            if (image == null) return

            val now = System.currentTimeMillis()
            if (now - lastFrameTimeMs < 66) { // Throttle to ~15 fps (66ms)
                return
            }
            lastFrameTimeMs = now

            val planes = image.planes
            val buffer: ByteBuffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * targetWidth

            val paddedWidth = targetWidth + rowPadding / pixelStride
            val bitmap = Bitmap.createBitmap(paddedWidth, targetHeight, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)

            val croppedBitmap = if (paddedWidth != targetWidth) {
                Bitmap.createBitmap(bitmap, 0, 0, targetWidth, targetHeight)
            } else {
                bitmap
            }

            val baos = ByteArrayOutputStream()
            croppedBitmap.compress(Bitmap.CompressFormat.JPEG, 60, baos)
            val jpegBytes = baos.toByteArray()

            if (croppedBitmap != bitmap) {
                croppedBitmap.recycle()
            }
            bitmap.recycle()

            synchronized(frameLock) {
                latestJpegFrame = jpegBytes
                frameLock.notifyAll()
            }
        } catch (e: Exception) {
            e.printStackTrace()
        } finally {
            image?.close()
        }
    }

    private fun runHttpServer() {
        try {
            val server = ServerSocket(PORT)
            this.serverSocket = server

            while (isRunning && !server.isClosed) {
                val clientSocket = server.accept()
                Thread({
                    handleClient(clientSocket)
                }, "HttpClientThread").start()
            }
        } catch (e: Exception) {
            // Server socket closed or error
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10000
            val input: InputStream = socket.getInputStream()
            val output: OutputStream = socket.getOutputStream()

            val reader = input.bufferedReader()
            val requestLine = reader.readLine() ?: run {
                socket.close()
                return
            }

            // Parse request path & query params
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                socket.close()
                return
            }

            val fullPath = parts[1]
            val pathAndQuery = fullPath.split("?", limit = 2)
            val path = pathAndQuery[0]
            val query = if (pathAndQuery.size > 1) pathAndQuery[1] else ""

            val pinParam = parseQueryParams(query)["pin"]

            if (pinParam != currentPin) {
                val response = "HTTP/1.1 403 Forbidden\r\nContent-Type: text/plain\r\nContent-Length: 13\r\n\r\n403 Forbidden"
                output.write(response.toByteArray())
                output.flush()
                socket.close()
                return
            }

            when (path) {
                "/" -> serveIndexPage(output)
                "/stream" -> serveMjpegStream(socket, output)
                else -> {
                    val response = "HTTP/1.1 404 Not Found\r\nContent-Type: text/plain\r\nContent-Length: 13\r\n\r\n404 Not Found"
                    output.write(response.toByteArray())
                    output.flush()
                    socket.close()
                }
            }
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        if (query.isEmpty()) return map
        val pairs = query.split("&")
        for (pair in pairs) {
            val kv = pair.split("=", limit = 2)
            if (kv.size == 2) {
                map[kv[0]] = kv[1]
            }
        }
        return map
    }

    private fun serveIndexPage(output: OutputStream) {
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>Phone Cast - Live Stream</title>
                <style>
                    * { margin: 0; padding: 0; box-sizing: border-box; }
                    body, html { width: 100%; height: 100%; background-color: #000; overflow: hidden; display: flex; justify-content: center; align-items: center; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif; }
                    img { max-width: 100%; max-height: 100%; width: auto; height: auto; object-fit: contain; cursor: pointer; }
                    #status { position: absolute; color: #fff; background: rgba(0,0,0,0.7); padding: 10px 20px; border-radius: 20px; font-size: 14px; pointer-events: none; transition: opacity 0.3s; }
                </style>
            </head>
            <body>
                <div id="status">Connecting...</div>
                <img id="stream" alt="Phone Cast Screen">
                <script>
                    const img = document.getElementById('stream');
                    const status = document.getElementById('status');
                    const pin = new URLSearchParams(window.location.search).get('pin') || '';

                    function startStream() {
                        status.style.opacity = '1';
                        status.innerText = 'Connecting...';
                        img.src = '/stream?pin=' + encodeURIComponent(pin) + '&t=' + Date.now();
                    }

                    img.onload = () => {
                        status.style.opacity = '0';
                    };

                    img.onerror = () => {
                        status.style.opacity = '1';
                        status.innerText = 'Reconnecting in 1.5s...';
                        setTimeout(startStream, 1500);
                    };

                    document.addEventListener('dblclick', () => {
                        if (!document.fullscreenElement) {
                            document.documentElement.requestFullscreen().catch(() => {});
                        } else {
                            if (document.exitFullscreen) document.exitFullscreen();
                        }
                    });

                    startStream();
                </script>
            </body>
            </html>
        """.trimIndent()

        val bytes = html.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
        output.write(header.toByteArray())
        output.write(bytes)
        output.flush()
    }

    private fun serveMjpegStream(socket: Socket, output: OutputStream) {
        val boundary = "frame"
        val header = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
                "Cache-Control: no-cache, no-store, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                "Expires: 0\r\n" +
                "Connection: close\r\n\r\n"

        output.write(header.toByteArray())
        output.flush()

        socket.soTimeout = 0 // Infinite timeout for long-lived MJPEG stream

        while (isRunning && !socket.isClosed) {
            var frame: ByteArray? = null
            synchronized(frameLock) {
                frameLock.wait(1000)
                frame = latestJpegFrame
            }

            if (frame != null && isRunning) {
                try {
                    val frameHeader = "--$boundary\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${frame!!.size}\r\n\r\n"
                    output.write(frameHeader.toByteArray())
                    output.write(frame!!)
                    output.write("\r\n".toByteArray())
                    output.flush()
                } catch (e: Exception) {
                    break // Client disconnected
                }
            }
        }
    }

    fun stopCasting() {
        if (!isRunning) return
        isRunning = false

        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null

        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        handlerThread?.quitSafely()
        handlerThread = null
        backgroundHandler = null

        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()

        onStateChangedListener?.invoke()
    }

    fun isCasting(): Boolean = isRunning

    private fun createNotification(): Notification {
        val channelId = "phone_cast_channel"
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Phone Cast Service",
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager.createNotificationChannel(channel)
        }

        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Phone Cast")
            .setContentText("Phone Cast is sharing your screen ($streamUrl)")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    override fun onDestroy() {
        stopCasting()
        super.onDestroy()
    }

    companion object {
        const val PORT = 8080
        const val NOTIFICATION_ID = 1001

        const val ACTION_STOP = "com.phonecast.app.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_RESULT_DATA = "EXTRA_RESULT_DATA"
        const val EXTRA_PIN = "EXTRA_PIN"
        const val EXTRA_URL = "EXTRA_URL"

        @Suppress("DEPRECATION", "UNCHECKED_CAST")
        fun <T> Intent.getParcelableExtraCompat(key: String): T? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                getParcelableExtra(key, Intent::class.java) as T?
            } else {
                getParcelableExtra(key) as T?
            }
        }

        fun Intent.getIntParameterCompat(key: String, defaultValue: Int): Int {
            return getIntExtra(key, defaultValue)
        }
    }
}
