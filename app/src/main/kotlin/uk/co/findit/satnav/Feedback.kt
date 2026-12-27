package uk.co.findit.satnav

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.sin

/**
 * What a press on a button feels like: a short vibration, or on a device that can't vibrate a short quiet blip. The blip takes no audio focus, so other sound isn't turned down for it, and it is left out while [busy]: guidance
 * is speaking or chiming. On a thread of its own, so that no press waits for it.
 */
class Feedback(context: Context, private val busy: () -> Boolean) {
    @Volatile var on = true

    private val thread = Executors.newSingleThreadExecutor { Thread(it, "feedback") }
    private val vibrator: Vibrator? = find(context)?.takeIf { it.hasVibrator() }
    private var blip: AudioTrack? = null

    fun press() {
        if (!on) return
        thread.execute {
            try {
                if (vibrator != null) vibrate(vibrator) else if (!busy()) sound()
            } catch (e: RuntimeException) {
                Log.w("FindIt", "No button feedback", e)
            }
        }
    }

    private fun find(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= 31) context.getSystemService(VibratorManager::class.java)?.defaultVibrator else context.getSystemService(Vibrator::class.java)

    @Suppress("DEPRECATION") // for Android 12 and older
    private fun vibrate(v: Vibrator) {
        val effect = if (Build.VERSION.SDK_INT >= 29) VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
        else VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE)
        if (Build.VERSION.SDK_INT >= 33) v.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        else v.vibrate(effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build())
    }

    private fun sound() {
        val track = blip ?: make().also { blip = it }
        track.stop()
        track.reloadStaticData()
        track.play()
    }

    private fun make(): AudioTrack {
        // 12 ms, swelling and fading so that it doesn't click; then silence, as some devices need more than that.
        val samples = FloatArray(RATE / 25) { i ->
            val t = i.toDouble() / RATE
            if (t > 0.012) 0f else (0.12 * sin(PI * t / 0.012) * sin(2 * PI * 1500 * t)).toFloat()
        }
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(samples.size * 4).build()
            .also { it.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING) }
    }

    private companion object {
        const val RATE = 48_000
    }
}
