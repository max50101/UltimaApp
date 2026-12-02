package app.ultima.platform.desktop

import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.ffmpeg.global.avutil
import org.bytedeco.ffmpeg.global.swscale
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.DoublePointer
import org.bytedeco.javacpp.PointerPointer

/** One decoded picture: four bytes a pixel in the order blue, green, red, unused, row after row. */
class DecodedPicture(val width: Int, val height: Int, val bgra: ByteArray)

/**
 * Decodes the video of an emulator's screen with FFmpeg (ADR-039). One decoder serves one stream,
 * from one thread at a time, and must be closed: what it holds is outside the Java heap.
 *
 * Frames are given whole and in order, starting with a key frame. A frame that cannot be decoded
 * answers null; the caller then asks the source for a new key frame, since every later frame
 * builds on the one that failed.
 */
class H264Decoder private constructor(private val context: AVCodecContext) : AutoCloseable {
    private val packet: AVPacket = avcodec.av_packet_alloc()
    private val frame: AVFrame = avutil.av_frame_alloc()
    private val converted: AVFrame = avutil.av_frame_alloc()
    private var scaler: SwsContext? = null
    /** Width, height and pixel format the scaler was made for. */
    private var scaled = Triple(0, 0, -1)
    private var input = BytePointer((64 * 1024).toLong())
    private var closed = false

    fun decode(unit: ByteArray): DecodedPicture? {
        check(!closed) { "The decoder is closed" }
        if (unit.isEmpty() || unit.size > LIMIT) return null
        // The decoder may read a little past the end, so the frame is copied with room behind it.
        val needed = unit.size.toLong() + avcodec.AV_INPUT_BUFFER_PADDING_SIZE
        if (input.capacity() < needed) {
            input.deallocate()
            input = BytePointer(needed * 2)
        }
        input.position(0).put(unit, 0, unit.size)
        for (index in 0 until avcodec.AV_INPUT_BUFFER_PADDING_SIZE) input.put(unit.size.toLong() + index, 0)
        packet.data(input)
        packet.size(unit.size)
        if (avcodec.avcodec_send_packet(context, packet) < 0) return null
        var picture: DecodedPicture? = null
        var damaged = false
        // One frame in gives one picture out here; anything more is the same picture, newer.
        while (avcodec.avcodec_receive_frame(context, frame) == 0) {
            // A frame the decoder had to patch up would spoil every frame after it.
            if (frame.decode_error_flags() != 0) damaged = true else picture = convert() ?: picture
        }
        return picture.takeUnless { damaged }
    }

    private fun convert(): DecodedPicture? {
        val width = frame.width()
        val height = frame.height()
        if (width <= 0 || height <= 0 || width > SIDE || height > SIDE) return null
        val wanted = Triple(width, height, frame.format())
        if (scaler == null || scaled != wanted) {
            // Forgotten before anything below can fail, so a failure never leaves it half made.
            scaler?.let { swscale.sws_freeContext(it) }
            scaler = null
            avutil.av_frame_unref(converted)
            converted.format(avutil.AV_PIX_FMT_BGRA)
            converted.width(width)
            converted.height(height)
            if (avutil.av_frame_get_buffer(converted, 32) < 0) return null
            scaler =
                swscale.sws_getContext(
                    width, height, frame.format(), width, height, avutil.AV_PIX_FMT_BGRA,
                    swscale.SWS_FAST_BILINEAR, null, null, null as DoublePointer?,
                ) ?: return null
            scaled = wanted
        }
        swscale.sws_scale(scaler, frame.data(), frame.linesize(), 0, height, converted.data(), converted.linesize())
        // Rows may be longer than the picture is wide; only the picture's bytes are taken.
        val stride = converted.linesize(0)
        val row = width * 4
        val pixels = ByteArray(row * height)
        val source = converted.data(0)
        if (stride == row) source.position(0).get(pixels, 0, pixels.size)
        else for (line in 0 until height) source.position(line.toLong() * stride).get(pixels, line * row, row)
        source.position(0)
        return DecodedPicture(width, height, pixels)
    }

    override fun close() {
        if (closed) return
        closed = true
        scaler?.let { swscale.sws_freeContext(it) }
        avutil.av_frame_free(frame)
        avutil.av_frame_free(converted)
        avcodec.av_packet_free(packet)
        avcodec.avcodec_free_context(context)
        input.deallocate()
    }

    companion object {
        /** Far above any frame of a phone screen. */
        private const val LIMIT = 8 * 1024 * 1024
        private const val SIDE = 4096

        /**
         * A decoder, or null where FFmpeg cannot be used: its native part is missing for this
         * platform or does not load. The caller then shows still pictures.
         */
        fun open(): H264Decoder? =
            try {
                val codec = avcodec.avcodec_find_decoder(avcodec.AV_CODEC_ID_H264) ?: return null
                val context = avcodec.avcodec_alloc_context3(codec) ?: return null
                // A live picture: nothing is held back for reordering, and one thread keeps the
                // order of frames in and pictures out simple.
                context.flags(context.flags() or avcodec.AV_CODEC_FLAG_LOW_DELAY)
                context.thread_count(1)
                // A damaged frame is an error, not something to paint over: the caller then asks
                // for a key frame instead of showing a picture that stays wrong.
                context.err_recognition(context.err_recognition() or avcodec.AV_EF_EXPLODE)
                // No stream may make the decoder reserve more than a screen can need.
                context.max_pixels(SIDE.toLong() * SIDE)
                avutil.av_log_set_level(avutil.AV_LOG_QUIET)
                if (avcodec.avcodec_open2(context, codec, null as PointerPointer<*>?) < 0) {
                    avcodec.avcodec_free_context(context)
                    null
                } else H264Decoder(context)
            } catch (_: LinkageError) {
                null
            } catch (_: RuntimeException) {
                null
            }
    }
}
