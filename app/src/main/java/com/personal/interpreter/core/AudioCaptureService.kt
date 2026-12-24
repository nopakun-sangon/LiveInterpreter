package com.personal.interpreter.core

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.personal.interpreter.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicReference

fun interface AudioFrameListener {
    fun onAudioFrame(pcm16Data: ByteArray, bytesRead: Int)
}

class AudioCaptureService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var mediaProjection: MediaProjection? = null
    private var audioRecord: AudioRecord? = null
    private var captureJob: Job? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system")
            stopCaptureInternal()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopCaptureInternal()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                startAsForeground()
                startProjectionCapture(resultCode, resultData)
            }
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        createNotificationChannel()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Live Interpreter: กำลังดักจับเสียงระบบ")
            .setContentText("กำลังรับเสียงจาก YouTube / แอปสื่อเพื่อแปลภาษา")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("MissingPermission")
    private fun startProjectionCapture(resultCode: Int, data: Intent) {
        stopCaptureInternal()

        val projectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return
        }
        mediaProjection = projection
        projection.registerCallback(projectionCallback, null)

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val minBufferSize = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val record = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(minBufferSize * 2)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "AudioRecord failed to initialize for AudioPlaybackCapture")
            record.release()
            stopCaptureInternal()
            stopSelf()
            return
        }

        audioRecord = record
        record.startRecording()
        _isCapturing.value = true

        captureJob = serviceScope.launch {
            val buffer = ByteArray(3200) // ~100ms of 16kHz mono 16-bit PCM
            while (isActive) {
                val read = record.read(buffer, 0, buffer.size)
                if (read > 0) {
                    // 1. Write to active Android 13+ SpeechRecognizer audio pipe (for YouTube live captions)
                    val pipeOut = activePipeOutput.get()
                    if (pipeOut != null) {
                        try {
                            pipeOut.write(buffer, 0, read)
                        } catch (_: Exception) {
                            closeActivePipe()
                        }
                    }

                    // 2. Broadcast PCM frames to any registered external AudioFrameListener
                    if (frameListeners.isNotEmpty()) {
                        val copy = buffer.copyOf(read)
                        for (listener in frameListeners) {
                            listener.onAudioFrame(copy, read)
                        }
                    }
                }
            }
        }
    }

    private fun stopCaptureInternal() {
        _isCapturing.value = false
        captureJob?.cancel()
        captureJob = null
        closeActivePipe()

        audioRecord?.let { record ->
            runCatching { record.stop() }
            runCatching { record.release() }
        }
        audioRecord = null

        mediaProjection?.let { projection ->
            runCatching { projection.unregisterCallback(projectionCallback) }
            runCatching { projection.stop() }
        }
        mediaProjection = null
    }

    override fun onDestroy() {
        stopCaptureInternal()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "System Audio Capture",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "แสดงสถานะขณะดักจับเสียงภายในระบบเพื่อแปลภาษา"
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        private const val TAG = "AudioCaptureService"
        const val SAMPLE_RATE = 16_000
        private const val CHANNEL_ID = "audio_capture_channel"
        private const val NOTIFICATION_ID = 2001

        const val ACTION_START = "com.personal.interpreter.ACTION_START_AUDIO_CAPTURE"
        const val ACTION_STOP = "com.personal.interpreter.ACTION_STOP_AUDIO_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private val _isCapturing = MutableStateFlow(false)
        val isCapturing: StateFlow<Boolean> = _isCapturing.asStateFlow()

        private val frameListeners = CopyOnWriteArraySet<AudioFrameListener>()
        private val activePipeOutput = AtomicReference<OutputStream?>(null)

        fun addAudioFrameListener(listener: AudioFrameListener) {
            frameListeners.add(listener)
        }

        fun removeAudioFrameListener(listener: AudioFrameListener) {
            frameListeners.remove(listener)
        }

        /**
         * Creates a fresh PCM pipe so Android 13+ SpeechRecognizer (EXTRA_AUDIO_SOURCE)
         * can read YouTube/system audio continuously across recognition cycles.
         */
        fun openAudioPipe(): ParcelFileDescriptor? {
            closeActivePipe()
            return try {
                val pipe = ParcelFileDescriptor.createPipe()
                val readEnd = pipe[0]
                val writeEnd = pipe[1]
                activePipeOutput.set(ParcelFileDescriptor.AutoCloseOutputStream(writeEnd))
                readEnd
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open audio pipe", e)
                null
            }
        }

        fun closeActivePipe() {
            val out = activePipeOutput.getAndSet(null)
            runCatching { out?.close() }
        }
    }
}

