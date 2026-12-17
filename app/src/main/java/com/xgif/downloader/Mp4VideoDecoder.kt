package com.xgif.downloader

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import de.robv.android.xposed.XposedBridge
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Self-contained MP4 demuxer + MediaCodec + EGL/GLES20 offscreen frame decoder.
 *
 * Bypasses vendor MediaMetadataRetriever / OplusMPEG4Extractor bugs on short X/Twitter
 * `iso5` tweet_video MP4s while delivering hardware-decoded, GPU-scaled, correctly
 * cropped and B-frame-reordered RGB frames with exact presentation timestamps.
 */
object Mp4VideoDecoder {
    private const val TAG = "XGifDownloader"

    data class DecodedFrame(
        val rgb: ByteArray,
        val width: Int,
        val height: Int,
        val ptsUs: Long
    )

    data class VideoInfo(
        val width: Int,
        val height: Int,
        val targetWidth: Int,
        val targetHeight: Int,
        val durationMs: Long,
        val frames: List<DecodedFrame>
    )

    fun decodeFrames(
        mp4File: File,
        maxDimension: Int,
        maxFps: Double,
        maxFrames: Int
    ): VideoInfo {
        val demuxed = runCatching { Mp4Demuxer.parse(mp4File) }.onFailure {
            XposedBridge.log("$TAG: Pure MP4 demuxer failed: ${it.message}")
        }.getOrNull()

        return if (demuxed != null && demuxed.samples.isNotEmpty()) {
            decodeWithPureDemuxer(mp4File, demuxed, maxDimension, maxFps, maxFrames)
        } else {
            decodeWithMediaExtractor(mp4File, maxDimension, maxFps, maxFrames)
        }
    }

    private fun computeTargetSize(width: Int, height: Int, rotation: Int, maxDim: Int): Pair<Int, Int> {
        val orientedW = if (rotation == 90 || rotation == 270) height else width
        val orientedH = if (rotation == 90 || rotation == 270) width else height
        val longest = max(orientedW, orientedH)
        val scale = if (longest > maxDim) maxDim.toDouble() / longest else 1.0
        val tw = ((orientedW * scale).roundToInt().coerceAtLeast(16) + 1) and 1.inv() // even width
        val th = ((orientedH * scale).roundToInt().coerceAtLeast(16) + 1) and 1.inv() // even height
        return tw to th
    }

    private fun decodeWithPureDemuxer(
        mp4File: File,
        track: Mp4Demuxer.VideoTrack,
        maxDimension: Int,
        maxFps: Double,
        maxFrames: Int
    ): VideoInfo {
        val (targetW, targetH) = computeTargetSize(track.width, track.height, track.rotation, maxDimension)
        val format = MediaFormat.createVideoFormat(track.mimeType, track.width, track.height)
        for ((idx, csd) in track.csdBuffers.withIndex()) {
            format.setByteBuffer("csd-$idx", ByteBuffer.wrap(csd))
        }
        if (track.rotation != 0) {
            format.setInteger(MediaFormat.KEY_ROTATION, track.rotation)
        }

        val minIntervalUs = (1_000_000.0 / maxFps).toLong()
        val frames = mutableListOf<DecodedFrame>()

        val renderer = EglFrameRenderer(targetW, targetH)
        var codec: MediaCodec? = null
        val raf = RandomAccessFile(mp4File, "r")
        try {
            codec = MediaCodec.createDecoderByType(track.mimeType)
            codec.configure(format, renderer.surface, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var sampleIdx = 0
            var inputDone = false
            var outputDone = false
            var lastKeptPtsUs = Long.MIN_VALUE
            var emptyOutputLoops = 0

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        if (sampleIdx >= track.samples.size) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val sample = track.samples[sampleIdx++]
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            inBuf.clear()
                            val annexB = readSampleAsAnnexB(raf, sample, track.nalLengthSize)
                            if (annexB.size > inBuf.remaining()) {
                                inBuf.put(annexB, 0, inBuf.remaining())
                            } else {
                                inBuf.put(annexB)
                            }
                            val flags = if (sample.isSync) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                            codec.queueInputBuffer(inIdx, 0, minOf(annexB.size, inBuf.capacity()), sample.ptsUs, flags)
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIdx >= 0 -> {
                        emptyOutputLoops = 0
                        val eos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val hasData = bufferInfo.size > 0
                        val ptsUs = bufferInfo.presentationTimeUs

                        val shouldKeep = hasData && frames.size < maxFrames && (
                            lastKeptPtsUs == Long.MIN_VALUE ||
                                (ptsUs - lastKeptPtsUs) >= (minIntervalUs * 85 / 100) ||
                                track.samples.size <= maxFrames && track.durationMs <= 1500L
                            )

                        if (shouldKeep) {
                            renderer.prepareWait()
                            codec.releaseOutputBuffer(outIdx, true)
                            if (renderer.awaitNewFrame(2500L)) {
                                val rgb = renderer.drawAndReadRgb()
                                frames.add(DecodedFrame(rgb, targetW, targetH, ptsUs))
                                lastKeptPtsUs = ptsUs
                            }
                        } else {
                            codec.releaseOutputBuffer(outIdx, false)
                        }

                        if (eos) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            emptyOutputLoops++
                            if (emptyOutputLoops > 200) {
                                XposedBridge.log("$TAG: Timed out waiting for decoder EOS after ${frames.size} frames")
                                outputDone = true
                            }
                        }
                    }
                    else -> {
                        // INFO_OUTPUT_FORMAT_CHANGED / INFO_OUTPUT_BUFFERS_CHANGED
                    }
                }
            }
        } finally {
            runCatching { raf.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            renderer.release()
        }

        // Ensure frames are sorted by presentation timestamp
        frames.sortBy { it.ptsUs }
        return VideoInfo(
            width = track.width,
            height = track.height,
            targetWidth = targetW,
            targetHeight = targetH,
            durationMs = track.durationMs.coerceAtLeast(100L),
            frames = frames
        )
    }

    private fun decodeWithMediaExtractor(
        mp4File: File,
        maxDimension: Int,
        maxFps: Double,
        maxFrames: Int
    ): VideoInfo {
        val extractor = MediaExtractor()
        extractor.setDataSource(mp4File.absolutePath)
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) {
                trackIndex = i
                format = f
                break
            }
        }
        if (trackIndex < 0 || format == null) {
            extractor.release()
            throw IllegalStateException("No video track found in MP4")
        }
        extractor.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val width = format.getInteger(MediaFormat.KEY_WIDTH)
        val height = format.getInteger(MediaFormat.KEY_HEIGHT)
        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
        val durationMs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            (format.getLong(MediaFormat.KEY_DURATION) / 1000L).coerceAtLeast(100L)
        } else {
            2000L
        }
        val (targetW, targetH) = computeTargetSize(width, height, rotation, maxDimension)
        val minIntervalUs = (1_000_000.0 / maxFps).toLong()
        val frames = mutableListOf<DecodedFrame>()

        val renderer = EglFrameRenderer(targetW, targetH)
        var codec: MediaCodec? = null
        try {
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, renderer.surface, null, 0)
            codec.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var lastKeptPtsUs = Long.MIN_VALUE
            var emptyLoops = 0

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(inBuf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime
                            val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                MediaCodec.BUFFER_FLAG_KEY_FRAME
                            } else 0
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, flags)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIdx >= 0 -> {
                        emptyLoops = 0
                        val eos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val hasData = bufferInfo.size > 0
                        val ptsUs = bufferInfo.presentationTimeUs
                        val shouldKeep = hasData && frames.size < maxFrames && (
                            lastKeptPtsUs == Long.MIN_VALUE ||
                                (ptsUs - lastKeptPtsUs) >= (minIntervalUs * 85 / 100)
                            )
                        if (shouldKeep) {
                            renderer.prepareWait()
                            codec.releaseOutputBuffer(outIdx, true)
                            if (renderer.awaitNewFrame(2500L)) {
                                val rgb = renderer.drawAndReadRgb()
                                frames.add(DecodedFrame(rgb, targetW, targetH, ptsUs))
                                lastKeptPtsUs = ptsUs
                            }
                        } else {
                            codec.releaseOutputBuffer(outIdx, false)
                        }
                        if (eos) outputDone = true
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone && ++emptyLoops > 200) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { extractor.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            renderer.release()
        }

        frames.sortBy { it.ptsUs }
        return VideoInfo(width, height, targetW, targetH, durationMs, frames)
    }

    private fun readSampleAsAnnexB(
        raf: RandomAccessFile,
        sample: Mp4Demuxer.Sample,
        nalLengthSize: Int
    ): ByteArray {
        val raw = ByteArray(sample.size)
        raf.seek(sample.offset)
        raf.readFully(raw)

        // Convert length-prefixed AVCC/HVCC NALUs to Annex-B (00 00 00 01) start codes
        val out = ByteArray(sample.size + 64)
        var srcPos = 0
        var dstPos = 0
        var result = out

        while (srcPos + nalLengthSize <= raw.size) {
            var nalLen = 0
            for (k in 0 until nalLengthSize) {
                nalLen = (nalLen shl 8) or (raw[srcPos + k].toInt() and 0xFF)
            }
            srcPos += nalLengthSize
            if (nalLen <= 0 || srcPos + nalLen > raw.size) break

            val needed = dstPos + 4 + nalLen
            if (needed > result.size) {
                result = result.copyOf(max(result.size * 2, needed))
            }
            result[dstPos++] = 0
            result[dstPos++] = 0
            result[dstPos++] = 0
            result[dstPos++] = 1
            System.arraycopy(raw, srcPos, result, dstPos, nalLen)
            srcPos += nalLen
            dstPos += nalLen
        }

        return if (dstPos > 0) result.copyOf(dstPos) else raw
    }
}

/**
 * Pure-Kotlin ISO BMFF / MP4 video track parser supporting `avc1`/`avc3` (H.264) and `hvc1`/`hev1` (HEVC).
 */
private object Mp4Demuxer {

    data class Sample(
        val offset: Long,
        val size: Int,
        val ptsUs: Long,
        val isSync: Boolean
    )

    data class VideoTrack(
        val mimeType: String,
        val width: Int,
        val height: Int,
        val rotation: Int,
        val durationMs: Long,
        val nalLengthSize: Int,
        val csdBuffers: List<ByteArray>,
        val samples: List<Sample>
    )

    private class Box(val type: String, val contentStart: Int, val end: Int)

    fun parse(file: File): VideoTrack? {
        val data = file.readBytes()
        if (data.size < 32) return null

        val moov = findChildBox(data, 0, data.size, "moov") ?: return null
        val traks = findAllChildBoxes(data, moov.contentStart, moov.end, "trak")

        for (trak in traks) {
            val mdia = findChildBox(data, trak.contentStart, trak.end, "mdia") ?: continue
            val hdlr = findChildBox(data, mdia.contentStart, mdia.end, "hdlr") ?: continue
            if (hdlr.contentStart + 12 > hdlr.end) continue
            val handlerType = readFourCC(data, hdlr.contentStart + 8)
            if (handlerType != "vide") continue

            val tkhd = findChildBox(data, trak.contentStart, trak.end, "tkhd")
            val mdhd = findChildBox(data, mdia.contentStart, mdia.end, "mdhd") ?: continue
            val minf = findChildBox(data, mdia.contentStart, mdia.end, "minf") ?: continue
            val stbl = findChildBox(data, minf.contentStart, minf.end, "stbl") ?: continue
            val stsd = findChildBox(data, stbl.contentStart, stbl.end, "stsd") ?: continue
            val stts = findChildBox(data, stbl.contentStart, stbl.end, "stts") ?: continue
            val stsc = findChildBox(data, stbl.contentStart, stbl.end, "stsc") ?: continue
            val stsz = findChildBox(data, stbl.contentStart, stbl.end, "stsz") ?: continue
            val stco = findChildBox(data, stbl.contentStart, stbl.end, "stco")
            val co64 = findChildBox(data, stbl.contentStart, stbl.end, "co64")
            if (stco == null && co64 == null) continue

            val ctts = findChildBox(data, stbl.contentStart, stbl.end, "ctts")
            val stss = findChildBox(data, stbl.contentStart, stbl.end, "stss")

            // Parse mdhd timescale & duration
            val mdhdVer = data[mdhd.contentStart].toInt() and 0xFF
            val timescale: Long
            val mdhdDur: Long
            if (mdhdVer == 1) {
                timescale = readUInt32(data, mdhd.contentStart + 20)
                mdhdDur = readInt64(data, mdhd.contentStart + 24)
            } else {
                timescale = readUInt32(data, mdhd.contentStart + 12)
                mdhdDur = readUInt32(data, mdhd.contentStart + 16)
            }
            if (timescale <= 0L) continue

            // Parse tkhd width, height, rotation
            var tkWidth = 0
            var tkHeight = 0
            var rotation = 0
            if (tkhd != null) {
                val ver = data[tkhd.contentStart].toInt() and 0xFF
                val matrixOff = if (ver == 1) tkhd.contentStart + 44 else tkhd.contentStart + 32
                val dimOff = matrixOff + 36
                if (dimOff + 8 <= tkhd.end) {
                    val a = readInt32(data, matrixOff)
                    val b = readInt32(data, matrixOff + 4)
                    rotation = when {
                        a == 0 && b > 0 -> 90
                        a == 0 && b < 0 -> 270
                        a < 0 && b == 0 -> 180
                        else -> 0
                    }
                    tkWidth = (readUInt32(data, dimOff) ushr 16).toInt()
                    tkHeight = (readUInt32(data, dimOff + 4) ushr 16).toInt()
                }
            }

            // Parse stsd visual sample entry
            if (stsd.contentStart + 16 > stsd.end) continue
            val entryOff = stsd.contentStart + 8
            val entrySize = readUInt32(data, entryOff).toInt()
            val codecType = readFourCC(data, entryOff + 4)
            val entryEnd = minOf(entryOff + entrySize, stsd.end)
            val stsdWidth = readUInt16(data, entryOff + 32)
            val stsdHeight = readUInt16(data, entryOff + 34)
            val width = if (stsdWidth > 0) stsdWidth else tkWidth
            val height = if (stsdHeight > 0) stsdHeight else tkHeight
            if (width <= 0 || height <= 0) continue

            val mimeType: String
            val nalLengthSize: Int
            val csdBuffers: List<ByteArray>

            when (codecType) {
                "avc1", "avc3" -> {
                    mimeType = MediaFormat.MIMETYPE_VIDEO_AVC
                    val avcC = findChildBox(data, entryOff + 86, entryEnd, "avcC") ?: continue
                    val parsed = parseAvcC(data, avcC.contentStart, avcC.end) ?: continue
                    nalLengthSize = parsed.first
                    csdBuffers = parsed.second
                }
                "hvc1", "hev1" -> {
                    mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC
                    val hvcC = findChildBox(data, entryOff + 86, entryEnd, "hvcC") ?: continue
                    val parsed = parseHvcC(data, hvcC.contentStart, hvcC.end) ?: continue
                    nalLengthSize = parsed.first
                    csdBuffers = parsed.second
                }
                else -> continue
            }

            // Parse stsz (sample sizes)
            val defaultSize = readUInt32(data, stsz.contentStart + 4).toInt()
            val sampleCount = readUInt32(data, stsz.contentStart + 8).toInt()
            if (sampleCount <= 0) continue
            val sampleSizes = IntArray(sampleCount) { i ->
                if (defaultSize != 0) defaultSize
                else readUInt32(data, stsz.contentStart + 12 + i * 4).toInt()
            }

            // Parse stco / co64 (chunk offsets)
            val chunkOffsets: LongArray = if (stco != null) {
                val cnt = readUInt32(data, stco.contentStart + 4).toInt()
                LongArray(cnt) { i -> readUInt32(data, stco.contentStart + 8 + i * 4) }
            } else {
                val c64 = co64!!
                val cnt = readUInt32(data, c64.contentStart + 4).toInt()
                LongArray(cnt) { i -> readInt64(data, c64.contentStart + 8 + i * 8) }
            }

            // Parse stsc (sample-to-chunk) -> compute byte offset for each sample
            val stscCount = readUInt32(data, stsc.contentStart + 4).toInt()
            val firstChunk = IntArray(stscCount)
            val samplesPerChunk = IntArray(stscCount)
            for (i in 0 until stscCount) {
                val p = stsc.contentStart + 8 + i * 12
                firstChunk[i] = readUInt32(data, p).toInt()
                samplesPerChunk[i] = readUInt32(data, p + 4).toInt()
            }

            val sampleOffsets = LongArray(sampleCount)
            var sIdx = 0
            for (chunkIdx in chunkOffsets.indices) {
                val chunkNum1Based = chunkIdx + 1
                var spc = samplesPerChunk.lastOrNull() ?: 1
                for (r in 0 until stscCount) {
                    val nextFirst = if (r + 1 < stscCount) firstChunk[r + 1] else Int.MAX_VALUE
                    if (chunkNum1Based >= firstChunk[r] && chunkNum1Based < nextFirst) {
                        spc = samplesPerChunk[r]
                        break
                    }
                }
                var curOff = chunkOffsets[chunkIdx]
                for (k in 0 until spc) {
                    if (sIdx >= sampleCount) break
                    sampleOffsets[sIdx] = curOff
                    curOff += sampleSizes[sIdx]
                    sIdx++
                }
                if (sIdx >= sampleCount) break
            }

            // Parse stts (decode durations -> DTS)
            val sttsCount = readUInt32(data, stts.contentStart + 4).toInt()
            val dts = LongArray(sampleCount)
            var curDts = 0L
            var dIdx = 0
            for (i in 0 until sttsCount) {
                val p = stts.contentStart + 8 + i * 8
                val cnt = readUInt32(data, p).toInt()
                val delta = readUInt32(data, p + 4)
                for (k in 0 until cnt) {
                    if (dIdx >= sampleCount) break
                    dts[dIdx++] = curDts
                    curDts += delta
                }
            }

            // Parse ctts (composition time offsets -> PTS = DTS + CTO)
            val cto = LongArray(sampleCount)
            if (ctts != null) {
                val cttsVer = data[ctts.contentStart].toInt() and 0xFF
                val cttsCount = readUInt32(data, ctts.contentStart + 4).toInt()
                var cIdx = 0
                for (i in 0 until cttsCount) {
                    val p = ctts.contentStart + 8 + i * 8
                    val cnt = readUInt32(data, p).toInt()
                    val offsetVal = if (cttsVer == 1) readInt32(data, p + 4).toLong() else readUInt32(data, p + 4)
                    for (k in 0 until cnt) {
                        if (cIdx >= sampleCount) break
                        cto[cIdx++] = offsetVal
                    }
                }
            }

            // Normalize PTS so earliest PTS >= 0
            var minPts = Long.MAX_VALUE
            val rawPts = LongArray(sampleCount) { i ->
                val v = dts[i] + cto[i]
                if (v < minPts) minPts = v
                v
            }
            if (minPts == Long.MAX_VALUE) minPts = 0L

            // Parse stss (sync/keyframe 1-based indices)
            val syncSet = HashSet<Int>()
            if (stss != null) {
                val cnt = readUInt32(data, stss.contentStart + 4).toInt()
                for (i in 0 until cnt) {
                    syncSet.add(readUInt32(data, stss.contentStart + 8 + i * 4).toInt() - 1)
                }
            } else {
                for (i in 0 until sampleCount) syncSet.add(i)
            }

            val samples = ArrayList<Sample>(sampleCount)
            for (i in 0 until sampleCount) {
                val ptsUs = ((rawPts[i] - minPts) * 1_000_000L) / timescale
                samples.add(
                    Sample(
                        offset = sampleOffsets[i],
                        size = sampleSizes[i],
                        ptsUs = ptsUs,
                        isSync = syncSet.contains(i)
                    )
                )
            }

            val durationMs = max((mdhdDur * 1000L) / timescale, (curDts * 1000L) / timescale)
            return VideoTrack(
                mimeType = mimeType,
                width = width,
                height = height,
                rotation = rotation,
                durationMs = durationMs,
                nalLengthSize = nalLengthSize,
                csdBuffers = csdBuffers,
                samples = samples
            )
        }
        return null
    }

    private fun parseAvcC(data: ByteArray, start: Int, end: Int): Pair<Int, List<ByteArray>>? {
        if (start + 7 > end) return null
        val nalLenSize = (data[start + 4].toInt() and 0x03) + 1
        val numSps = data[start + 5].toInt() and 0x1F
        var pos = start + 6
        val spsOut = java.io.ByteArrayOutputStream()
        for (i in 0 until numSps) {
            if (pos + 2 > end) return null
            val len = readUInt16(data, pos); pos += 2
            if (pos + len > end) return null
            spsOut.write(byteArrayOf(0, 0, 0, 1))
            spsOut.write(data, pos, len)
            pos += len
        }
        if (pos + 1 > end) return null
        val numPps = data[pos++].toInt() and 0xFF
        val ppsOut = java.io.ByteArrayOutputStream()
        for (i in 0 until numPps) {
            if (pos + 2 > end) return null
            val len = readUInt16(data, pos); pos += 2
            if (pos + len > end) return null
            ppsOut.write(byteArrayOf(0, 0, 0, 1))
            ppsOut.write(data, pos, len)
            pos += len
        }
        return nalLenSize to listOf(spsOut.toByteArray(), ppsOut.toByteArray())
    }

    private fun parseHvcC(data: ByteArray, start: Int, end: Int): Pair<Int, List<ByteArray>>? {
        if (start + 23 > end) return null
        val nalLenSize = (data[start + 21].toInt() and 0x03) + 1
        val numArrays = data[start + 22].toInt() and 0xFF
        var pos = start + 23
        val csdOut = java.io.ByteArrayOutputStream()
        for (a in 0 until numArrays) {
            if (pos + 3 > end) break
            pos += 1 // array_completeness + NAL_unit_type
            val numNalus = readUInt16(data, pos); pos += 2
            for (n in 0 until numNalus) {
                if (pos + 2 > end) break
                val len = readUInt16(data, pos); pos += 2
                if (pos + len > end) break
                csdOut.write(byteArrayOf(0, 0, 0, 1))
                csdOut.write(data, pos, len)
                pos += len
            }
        }
        return nalLenSize to listOf(csdOut.toByteArray())
    }

    private fun findChildBox(data: ByteArray, start: Int, end: Int, target: String): Box? {
        var off = start
        while (off + 8 <= end) {
            val sz32 = readUInt32(data, off)
            val type = readFourCC(data, off + 4)
            var headerSize = 8
            val boxSize: Long = when (sz32) {
                0L -> (end - off).toLong()
                1L -> {
                    if (off + 16 > end) return null
                    headerSize = 16
                    readInt64(data, off + 8)
                }
                else -> sz32
            }
            if (boxSize < headerSize || off + boxSize > end) return null
            val boxEnd = (off + boxSize).toInt()
            if (type == target) return Box(type, off + headerSize, boxEnd)
            off = boxEnd
        }
        return null
    }

    private fun findAllChildBoxes(data: ByteArray, start: Int, end: Int, target: String): List<Box> {
        val list = mutableListOf<Box>()
        var off = start
        while (off + 8 <= end) {
            val sz32 = readUInt32(data, off)
            val type = readFourCC(data, off + 4)
            var headerSize = 8
            val boxSize: Long = when (sz32) {
                0L -> (end - off).toLong()
                1L -> {
                    if (off + 16 > end) break
                    headerSize = 16
                    readInt64(data, off + 8)
                }
                else -> sz32
            }
            if (boxSize < headerSize || off + boxSize > end) break
            val boxEnd = (off + boxSize).toInt()
            if (type == target) list.add(Box(type, off + headerSize, boxEnd))
            off = boxEnd
        }
        return list
    }

    private fun readFourCC(data: ByteArray, off: Int): String =
        String(data, off, 4, Charsets.ISO_8859_1)

    private fun readUInt16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    private fun readInt32(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 24) or
            ((data[off + 1].toInt() and 0xFF) shl 16) or
            ((data[off + 2].toInt() and 0xFF) shl 8) or
            (data[off + 3].toInt() and 0xFF)

    private fun readUInt32(data: ByteArray, off: Int): Long =
        readInt32(data, off).toLong() and 0xFFFFFFFFL

    private fun readInt64(data: ByteArray, off: Int): Long =
        (readUInt32(data, off) shl 32) or readUInt32(data, off + 4)
}

/**
 * Offscreen EGL PBuffer + SurfaceTexture + GLES20 renderer that converts decoded OES
 * video frames to GPU-scaled top-down RGB byte arrays via glReadPixels.
 */
private class EglFrameRenderer(
    private val width: Int,
    private val height: Int
) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var textureId = 0
    private var program = 0
    private var aPositionLoc = 0
    private var aTexCoordLoc = 0
    private var uTexMatrixLoc = 0

    private val handlerThread = HandlerThread("XGifFrameListener").apply { start() }
    private val surfaceTexture: SurfaceTexture
    val surface: Surface

    private val frameSync = Object()
    @Volatile
    private var frameAvailable = false

    private val stMatrix = FloatArray(16)
    private val rgbaBuf: ByteBuffer = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.nativeOrder())

    // Quad vertices: (ndcX, ndcY, texU, texV)
    // Maps video top (texV=1 -> stMatrix -> 0) to framebuffer row 0 (ndcY=-1),
    // so glReadPixels outputs right-side-up top-to-bottom rows directly!
    private val vertexData: FloatBuffer = ByteBuffer.allocateDirect(4 * 4 * 4)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
            put(
                floatArrayOf(
                    -1f, -1f, 0f, 1f,
                    1f, -1f, 1f, 1f,
                    -1f, 1f, 0f, 0f,
                    1f, 1f, 1f, 0f
                )
            )
            position(0)
        }

    init {
        initEgl()
        initGl()
        surfaceTexture = SurfaceTexture(textureId)
        surfaceTexture.setOnFrameAvailableListener({
            synchronized(frameSync) {
                frameAvailable = true
                frameSync.notifyAll()
            }
        }, Handler(handlerThread.looper))
        surface = Surface(surfaceTexture)
    }

    private fun initEgl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val version = IntArray(2)
        if (!EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
            throw RuntimeException("eglInitialize failed")
        }
        val configAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
            throw RuntimeException("eglChooseConfig failed")
        }
        val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
        val surfAttribs = intArrayOf(EGL14.EGL_WIDTH, width, EGL14.EGL_HEIGHT, height, EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreatePbufferSurface(eglDisplay, configs[0], surfAttribs, 0)
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw RuntimeException("eglMakeCurrent failed")
        }
    }

    private fun initGl() {
        val vs = """
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = (uTexMatrix * aTexCoord).xy;
            }
        """.trimIndent()

        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
        """.trimIndent()

        val vShader = compileShader(GLES20.GL_VERTEX_SHADER, vs)
        val fShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fs)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vShader)
        GLES20.glAttachShader(program, fShader)
        GLES20.glLinkProgram(program)
        aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
        aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
        uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")

        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        textureId = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        return shader
    }

    fun prepareWait() {
        synchronized(frameSync) {
            frameAvailable = false
        }
    }

    fun awaitNewFrame(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(frameSync) {
            while (!frameAvailable) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0L) return false
                frameSync.wait(left)
            }
            frameAvailable = false
        }
        surfaceTexture.updateTexImage()
        return true
    }

    fun drawAndReadRgb(): ByteArray {
        surfaceTexture.getTransformMatrix(stMatrix)

        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

        vertexData.position(0)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 16, vertexData)
        GLES20.glEnableVertexAttribArray(aPositionLoc)

        vertexData.position(2)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 16, vertexData)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)

        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, stMatrix, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glFinish()

        rgbaBuf.rewind()
        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgbaBuf)
        rgbaBuf.rewind()

        val pixCount = width * height
        val rgb = ByteArray(pixCount * 3)
        var s = 0
        var d = 0
        while (d < rgb.size) {
            rgb[d++] = rgbaBuf.get(s++)
            rgb[d++] = rgbaBuf.get(s++)
            rgb[d++] = rgbaBuf.get(s++)
            s++ // skip alpha
        }
        return rgb
    }

    fun release() {
        runCatching { surface.release() }
        runCatching { surfaceTexture.release() }
        runCatching { handlerThread.quitSafely() }
        if (eglDisplay !== EGL14.EGL_NO_DISPLAY) {
            runCatching {
                EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (eglSurface !== EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                if (eglContext !== EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                EGL14.eglTerminate(eglDisplay)
            }
        }
    }
}
