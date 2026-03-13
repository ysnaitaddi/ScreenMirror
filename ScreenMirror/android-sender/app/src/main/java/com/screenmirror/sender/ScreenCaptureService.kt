package com.screenmirror.sender

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.screenmirror.START"
        const val ACTION_STOP = "com.screenmirror.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_WS_URL = "ws_url"

        private const val CHANNEL_ID = "screen_mirror_channel"
        private const val NOTIFICATION_ID = 1001

        // Target frame rate and quality
        private const val FRAME_INTERVAL_MS = 50L  // ~20 FPS
        private const val JPEG_QUALITY = 85         // Higher JPEG quality for clearer text/details
        private const val SCALE_FACTOR = 1.0f       // Send full resolution frames

        // Microphone streaming (raw PCM16 mono)
        private const val AUDIO_SAMPLE_RATE = 48000
        private const val AUDIO_CHANNELS = 1
        private const val AUDIO_PACKET_BYTES = 2048

        var statusCallback: ((String) -> Unit)? = null
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var webSocket: WebSocket? = null
    private var audioWebSocket: WebSocket? = null
    private var wsClient: OkHttpClient? = null
    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private val isCapturing = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private val isAudioConnected = AtomicBoolean(false)
    private val isAudioCapturing = AtomicBoolean(false)

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        // Get screen metrics
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = (metrics.widthPixels * SCALE_FACTOR).toInt()
        screenHeight = (metrics.heightPixels * SCALE_FACTOR).toInt()
        screenDensity = metrics.densityDpi

        // Background thread for frame processing
        handlerThread = HandlerThread("ScreenCapture").also { it.start() }
        handler = Handler(handlerThread!!.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, -1)
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                val wsUrl = intent.getStringExtra(EXTRA_WS_URL) ?: return START_NOT_STICKY

                // Start foreground IMMEDIATELY (required)
                startForeground(NOTIFICATION_ID, createNotification("Connecting..."))

                if (data != null) {
                    connectAndStartCapture(resultCode, data, wsUrl)
                }
            }
            ACTION_STOP -> {
                stopCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun connectAndStartCapture(resultCode: Int, data: Intent, wsUrl: String) {
        // Connect WebSocket first
        wsClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MINUTES) // No read timeout for streaming
            .build()

        val request = Request.Builder()
            .url(wsUrl)
            .build()

        webSocket = wsClient!!.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected.set(true)
                statusCallback?.invoke("Connected! Streaming screen + voice...")
                updateNotification("Streaming screen + voice...")

                // Send resolution info
                webSocket.send("""{"type":"resolution","width":$screenWidth,"height":$screenHeight}""")

                // Start screen capture
                startCapture(resultCode, data)

                // Start microphone audio streaming to a dedicated WS endpoint
                startAudioStreaming(buildAudioWsUrl(wsUrl))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isConnected.set(false)
                statusCallback?.invoke("Connection failed: ${t.message}")
                updateNotification("Connection failed")
                stopCapture()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isConnected.set(false)
                statusCallback?.invoke("Disconnected")
                updateNotification("Disconnected")
                stopCapture()
            }
        })
    }

    private fun buildAudioWsUrl(videoWsUrl: String): String {
        return try {
            val videoUri = Uri.parse(videoWsUrl)
            val currentPath = videoUri.path ?: "/stream"
            val audioPath = if (currentPath.endsWith("/stream")) {
                currentPath.removeSuffix("/stream") + "/audio-stream"
            } else {
                "/audio-stream"
            }

            videoUri.buildUpon()
                .path(audioPath)
                .build()
                .toString()
        } catch (e: Exception) {
            // Fallback for malformed URLs
            videoWsUrl.replace("/stream", "/audio-stream")
        }
    }

    private fun startAudioStreaming(audioWsUrl: String) {
        val client = wsClient ?: return
        val request = Request.Builder()
            .url(audioWsUrl)
            .build()

        audioWebSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isAudioConnected.set(true)
                webSocket.send(
                    String.format(
                        Locale.US,
                        """{"type":"audio-format","sampleRate":%d,"channels":%d}""",
                        AUDIO_SAMPLE_RATE,
                        AUDIO_CHANNELS
                    )
                )
                startAudioCapture()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                isAudioConnected.set(false)
                stopAudioCapture()
                statusCallback?.invoke("Audio stream failed: ${t.message}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                isAudioConnected.set(false)
                stopAudioCapture()
            }
        })
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = projectionManager.getMediaProjection(resultCode, data)

        // Register callback for projection stop
        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                isCapturing.set(false)
                statusCallback?.invoke("Screen capture stopped")
            }
        }, handler)

        // Create ImageReader
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)

        // Create VirtualDisplay
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "ScreenMirror",
            screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null, handler
        )

        isCapturing.set(true)

        // Start frame capture loop
        handler?.post(frameCaptureRunnable)
    }

    private val frameCaptureRunnable = object : Runnable {
        override fun run() {
            if (!isCapturing.get() || !isConnected.get()) return

            captureFrame()

            // Schedule next frame
            handler?.postDelayed(this, FRAME_INTERVAL_MS)
        }
    }

    private fun captureFrame() {
        val image: Image? = try {
            imageReader?.acquireLatestImage()
        } catch (e: Exception) {
            null
        }

        if (image == null) return

        try {
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * screenWidth

            // Create bitmap from image data
            val bitmap = Bitmap.createBitmap(
                screenWidth + rowPadding / pixelStride,
                screenHeight,
                Bitmap.Config.ARGB_8888
            )
            bitmap.copyPixelsFromBuffer(buffer)

            // Crop to actual screen size (remove padding)
            val croppedBitmap = if (rowPadding > 0) {
                Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight).also {
                    bitmap.recycle()
                }
            } else {
                bitmap
            }

            // Compress to JPEG
            val outputStream = ByteArrayOutputStream()
            croppedBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, outputStream)
            croppedBitmap.recycle()

            // Send via WebSocket
            val bytes = outputStream.toByteArray()
            if (isConnected.get()) {
                webSocket?.send(bytes.toByteString(0, bytes.size))
            }

        } catch (e: Exception) {
            // Frame capture failed, continue to next frame
        } finally {
            image.close()
        }
    }

    private fun startAudioCapture() {
        if (isAudioCapturing.get()) return

        val minBufferSize = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufferSize <= 0) {
            statusCallback?.invoke("Audio init failed")
            return
        }

        val bufferSize = max(minBufferSize, AUDIO_PACKET_BYTES * 2)
        val recorder = createAudioRecorder(bufferSize)
        if (recorder == null) {
            statusCallback?.invoke("Audio capture not available")
            return
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            statusCallback?.invoke("Audio recorder unavailable")
            return
        }

        audioRecord = recorder
        recorder.startRecording()
        isAudioCapturing.set(true)

        audioThread = Thread {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(AUDIO_PACKET_BYTES)

            while (isCapturing.get() && isConnected.get() && isAudioCapturing.get()) {
                val read = try {
                    recorder.read(buffer, 0, buffer.size)
                } catch (e: Exception) {
                    AudioRecord.ERROR_INVALID_OPERATION
                }

                if (read > 0 && isAudioConnected.get()) {
                    audioWebSocket?.send(buffer.toByteString(0, read))
                }
            }
        }.apply {
            name = "ScreenMirrorAudio"
            start()
        }
    }

    private fun createAudioRecorder(bufferSize: Int): AudioRecord? {
        // Preferred path: capture app/media playback audio via MediaProjection (Android 10+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null) {
            try {
                val audioFormat = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(AUDIO_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build()

                val playbackConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection!!)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()

                val recorder = AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes(bufferSize)
                    .setAudioPlaybackCaptureConfig(playbackConfig)
                    .build()

                statusCallback?.invoke("Streaming device audio")
                return recorder
            } catch (_: Exception) {
                // Fall back to microphone below if playback capture is unavailable/blocked.
            }
        }

        // Fallback for older Android versions or blocked playback capture.
        return try {
            statusCallback?.invoke("Streaming microphone audio")
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun stopAudioCapture() {
        isAudioCapturing.set(false)

        audioThread?.interrupt()
        audioThread = null

        try {
            audioRecord?.stop()
        } catch (_: Exception) {
        }
        audioRecord?.release()
        audioRecord = null
    }

    private fun stopCapture() {
        isCapturing.set(false)
        isConnected.set(false)
        isAudioConnected.set(false)

        stopAudioCapture()

        virtualDisplay?.release()
        virtualDisplay = null

        imageReader?.close()
        imageReader = null

        mediaProjection?.stop()
        mediaProjection = null

        webSocket?.close(1000, "User disconnected")
        webSocket = null

        audioWebSocket?.close(1000, "User disconnected")
        audioWebSocket = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Screen Mirror",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Screen mirroring service"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(text: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Screen Mirror")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, createNotification(text))
    }

    override fun onDestroy() {
        stopCapture()
        handlerThread?.quitSafely()
        super.onDestroy()
    }
}
