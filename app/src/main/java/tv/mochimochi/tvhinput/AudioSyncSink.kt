package tv.mochimochi.tvhinput

import android.content.Context
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Keeps the sound in sync with the picture. Video is shown against the audio sink's clock, so the
 * two drift apart when that clock is wrong. Checked here while audio is being written:
 * - Lost audio (every buffer): Media3 corrects its clock only once more than 200 ms are missing,
 *   smaller gaps stay as an audible offset. [AudioGapTracker] has it corrected from 40 ms, with no
 *   interruption.
 * - Audio output changed (every 0.5 s), e.g. Bluetooth headphones connected: the AudioTrack carries
 *   on with the old device's timing, so a new one is opened.
 * - Clock against the device (every 5 s): when the sink's position stays away from what Android
 *   says is being heard, a new AudioTrack is opened.
 *
 * Opening a new AudioTrack skips the sound still buffered in the old one (a fraction of a second).
 * All of this runs on the playback thread.
 */
@OptIn(UnstableApi::class)
class AudioSyncSink private constructor(sink: AudioSink, tracks: TrackProvider) : ForwardingAudioSink(sink) {

    /** Creates the sink's AudioTracks as Media3 does, and tells us about each. */
    private class TrackProvider : DefaultAudioSink.AudioTrackProvider {
        var onCreated: (AudioTrack) -> Unit = {}

        override fun getAudioTrack(
            audioTrackConfig: AudioSink.AudioTrackConfig,
            audioAttributes: AudioAttributes,
            audioSessionId: Int,
            context: Context?,
        ): AudioTrack = DefaultAudioSink.AudioTrackProvider.DEFAULT
            .getAudioTrack(audioTrackConfig, audioAttributes, audioSessionId, context)
            .also { onCreated(it) }
    }

    private var track: AudioTrack? = null
    /** PCM frames written to [track], up to the current buffer. */
    private var framesInTrack = 0L
    private var deviceId: Int? = null

    // The input format; frameBytes is 0 for undecoded Dolby, whose frames can't be counted here.
    private var sampleRate = 0
    private var frameBytes = 0
    private val gaps = AudioGapTracker()

    /** The sink took only part of the last buffer, which will be passed in again. */
    private var bufferPending = false
    private var bufferFrames = 0

    private var nextDeviceCheckMs = 0L
    private var nextClockCheckMs = 0L
    /** When to open a new AudioTrack after the output changed; 0 if not needed. */
    private var reopenAtMs = 0L
    private var clockMismatches = 0
    private var clockReopens = 0
    private val timestamp = AudioTimestamp()

    init {
        tracks.onCreated = {
            track = it
            framesInTrack = 0
            deviceId = null
            reopenAtMs = 0
            clockMismatches = 0
            nextClockCheckMs = SystemClock.elapsedRealtime() + CLOCK_CHECK_MS
        }
    }

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        super.configure(inputFormat, specifiedBufferSize, outputChannels)
        val pcm = inputFormat.sampleMimeType == MimeTypes.AUDIO_RAW
        sampleRate = inputFormat.sampleRate
        frameBytes = if (pcm) Util.getPcmFrameSize(inputFormat.pcmEncoding, inputFormat.channelCount) else 0
        gaps.reset()
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!bufferPending) {
            bufferFrames = if (frameBytes > 0) buffer.remaining() / frameBytes else 0
            // Only between buffers: the sink must not be flushed halfway through one.
            if (track != null && needsNewTrack(presentationTimeUs)) flush()
            if (bufferFrames > 0) {
                val offsetUs = gaps.onBuffer(presentationTimeUs, bufferFrames, sampleRate)
                if (offsetUs != 0L) {
                    Log.i(TAG, "Audio was ${offsetUs / 1000} ms off its timestamps: clock corrected")
                    super.handleDiscontinuity()
                }
            }
        }
        val handled = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        bufferPending = !handled
        if (handled) framesInTrack += bufferFrames
        return handled
    }

    override fun handleDiscontinuity() {
        gaps.reset()
        super.handleDiscontinuity()
    }

    override fun flush() {
        forgetTrack()
        super.flush()
    }

    override fun reset() {
        forgetTrack()
        clockReopens = 0
        super.reset()
    }

    private fun forgetTrack() {
        track = null
        bufferPending = false
        gaps.reset()
    }

    private fun needsNewTrack(nextBufferUs: Long): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now >= nextDeviceCheckMs) {
            nextDeviceCheckMs = now + DEVICE_CHECK_MS
            checkDevice(now)
        }
        if (reopenAtMs != 0L) {
            if (now < reopenAtMs) return false
            Log.i(TAG, "Audio output changed: opening a new audio track")
            clockReopens = 0
            return true
        }
        if (now < nextClockCheckMs) return false
        nextClockCheckMs = now + CLOCK_CHECK_MS
        return isClockWrong(nextBufferUs)
    }

    private fun checkDevice(now: Long) {
        val id = track?.routedDevice?.id ?: return // not playing yet, or between two devices
        val previous = deviceId
        deviceId = id
        // Give the new output a moment to settle before measuring its timing afresh.
        if (previous != null && previous != id) reopenAtMs = now + DEVICE_SETTLE_MS
    }

    /** Compares the sink's position with the one Android reports for the sound being heard. */
    private fun isClockWrong(nextBufferUs: Long): Boolean {
        val track = track ?: return false
        if (frameBytes == 0 || track.playState != AudioTrack.PLAYSTATE_PLAYING || !track.getTimestamp(timestamp)) return false
        val heardUs = heardPositionUs(
            nextBufferUs, framesInTrack, sampleRate, timestamp.framePosition, timestamp.nanoTime, System.nanoTime(),
        ) ?: return false
        val clockUs = getCurrentPositionUs(false)
        if (clockUs == AudioSink.CURRENT_POSITION_NOT_SET) return false
        val errorUs = clockUs - heardUs
        if (abs(errorUs) < MAX_CLOCK_ERROR_US) {
            clockMismatches = 0
            return false
        }
        // Media3 re-reads the device's timing every 10 s and may fix this by itself: let it try. If
        // new tracks don't help either, the device's numbers are unreliable: leave the sound alone.
        if (++clockMismatches < CLOCK_MISMATCHES || clockReopens >= MAX_CLOCK_REOPENS) return false
        clockReopens++
        Log.w(TAG, "Audio clock ${errorUs / 1000} ms away from the sound heard: opening a new audio track")
        return true
    }

    companion object {
        private const val TAG = "AudioSyncSink"
        private const val DEVICE_CHECK_MS = 500L
        private const val DEVICE_SETTLE_MS = 1000L
        private const val CLOCK_CHECK_MS = 5000L
        private const val CLOCK_MISMATCHES = 4
        private const val MAX_CLOCK_REOPENS = 2
        private const val MAX_CLOCK_ERROR_US = 80_000L

        /** Finishes [builder] and wraps its sink. */
        fun build(builder: DefaultAudioSink.Builder): AudioSyncSink {
            val tracks = TrackProvider()
            return AudioSyncSink(builder.setAudioTrackProvider(tracks).build(), tracks)
        }
    }
}

/**
 * The media time being heard at [nowNs], given that the device played frame [playedFrame] at
 * [playedAtNs] and that the next buffer, starting at [nextBufferUs], follows [writtenFrames] frames.
 * Null when the device's numbers are too old or make no sense.
 */
internal fun heardPositionUs(
    nextBufferUs: Long, writtenFrames: Long, sampleRate: Int, playedFrame: Long, playedAtNs: Long, nowNs: Long,
): Long? {
    val ageUs = (nowNs - playedAtNs) / 1000
    if (playedFrame <= 0 || abs(ageUs) > 1_000_000L) return null
    // Some devices count played frames in 32 bits, which wrap after a day.
    val bufferedUs = ((writtenFrames - playedFrame) and 0xFFFFFFFFL) * 1_000_000L / sampleRate
    if (bufferedUs > 5_000_000L) return null
    return nextBufferUs - bufferedUs + ageUs
}

/**
 * Compares each audio buffer's timestamp with where the audio written so far ends. A difference
 * means audio was lost (or repeated) on the way, and everything after it plays early (or late).
 */
internal class AudioGapTracker {

    private var anchorUs = 0L
    private var anchored = false
    private var frames = 0L
    private var offBuffers = 0

    /** Takes the next buffer's time as the new reference. */
    fun reset() {
        anchored = false
    }

    /** Returns the offset to correct before writing this buffer, or 0. */
    fun onBuffer(timeUs: Long, bufferFrames: Int, sampleRate: Int): Long {
        var correction = 0L
        if (anchored) {
            val offsetUs = timeUs - (anchorUs + frames * 1_000_000L / sampleRate)
            offBuffers = if (abs(offsetUs) >= MIN_OFFSET_US) offBuffers + 1 else 0
            // A few in a row, so a single odd timestamp changes nothing; big jumps at once.
            if (offBuffers >= OFF_BUFFERS || abs(offsetUs) > BIG_OFFSET_US) {
                correction = offsetUs
                anchored = false
            }
        }
        if (!anchored) {
            anchored = true
            anchorUs = timeUs
            frames = 0
            offBuffers = 0
        }
        frames += bufferFrames
        return correction
    }

    private companion object {
        const val MIN_OFFSET_US = 40_000L
        /** Where Media3 corrects by itself. */
        const val BIG_OFFSET_US = 200_000L
        const val OFF_BUFFERS = 5
    }
}
