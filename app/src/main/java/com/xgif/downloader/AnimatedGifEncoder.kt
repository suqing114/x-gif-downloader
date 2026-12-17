package com.xgif.downloader

import android.graphics.Bitmap
import java.io.IOException
import java.io.OutputStream

/**
 * Pure-Kotlin GIF89a animated encoder with NeuQuant 256-color quantization
 * and standard variable-length LZW compression.
 *
 * Uses consistent RGB byte order end-to-end (no R/B channel swap) and writes
 * the NETSCAPE2.0 application extension for universal infinite looping.
 */
class AnimatedGifEncoder {
    private var width = 0
    private var height = 0
    private var delayCentis = 7 // default ~15 fps (70ms)
    private var repeat = 0 // 0 = loop forever
    private var sampleFactor = 10 // 1..30 (lower = higher quality, slower)

    private var out: OutputStream? = null
    private var started = false
    private var firstFrame = true
    private var sizeSet = false

    private var pixels: ByteArray? = null
    private var indexedPixels: ByteArray? = null
    private var colorTab: ByteArray? = null
    private var colorDepth = 8
    private var palSize = 7 // 2^(7+1) = 256 colors

    fun setDelay(ms: Int) {
        delayCentis = ((ms + 5) / 10).coerceAtLeast(2)
    }

    fun setRepeat(iter: Int) {
        if (iter >= 0) repeat = iter
    }

    fun setQuality(quality: Int) {
        sampleFactor = quality.coerceIn(1, 30)
    }

    fun setSize(w: Int, h: Int) {
        if (started && !firstFrame) return
        width = w.coerceAtLeast(1)
        height = h.coerceAtLeast(1)
        sizeSet = true
    }

    fun start(os: OutputStream): Boolean {
        out = os
        firstFrame = true
        return try {
            writeString("GIF89a")
            started = true
            true
        } catch (_: IOException) {
            started = false
            false
        }
    }

    fun addRgbFrame(rgb: ByteArray, w: Int, h: Int, delayMs: Int? = null): Boolean {
        if (!started || out == null) return false
        return try {
            if (delayMs != null) {
                setDelay(delayMs)
            }
            if (!sizeSet) {
                setSize(w, h)
            }
            if (rgb.size != width * height * 3) return false
            pixels = rgb
            analyzePixels()
            if (firstFrame) {
                writeLSD()
                writePalette()
                if (repeat >= 0) {
                    writeNetscapeExt()
                }
            }
            writeGraphicCtrlExt()
            writeImageDesc()
            if (!firstFrame) {
                writePalette()
            }
            writePixels()
            firstFrame = false
            true
        } catch (_: IOException) {
            false
        }
    }

    fun addFrame(bitmap: Bitmap): Boolean {
        if (!started || out == null) return false
        return try {
            if (!sizeSet) {
                setSize(bitmap.width, bitmap.height)
            }
            val frameBmp = if (bitmap.width != width || bitmap.height != height) {
                Bitmap.createScaledBitmap(bitmap, width, height, true)
            } else {
                bitmap
            }
            try {
                extractRgbPixels(frameBmp)
            } finally {
                if (frameBmp !== bitmap) {
                    frameBmp.recycle()
                }
            }
            analyzePixels()
            if (firstFrame) {
                writeLSD()
                writePalette()
                if (repeat >= 0) {
                    writeNetscapeExt()
                }
            }
            writeGraphicCtrlExt()
            writeImageDesc()
            if (!firstFrame) {
                writePalette()
            }
            writePixels()
            firstFrame = false
            true
        } catch (_: IOException) {
            false
        }
    }

    fun finish(): Boolean {
        if (!started) return false
        val os = out ?: return false
        var ok = true
        started = false
        try {
            os.write(0x3B) // GIF trailer
            os.flush()
        } catch (_: IOException) {
            ok = false
        }
        out = null
        pixels = null
        indexedPixels = null
        colorTab = null
        firstFrame = true
        sizeSet = false
        return ok
    }

    private fun extractRgbPixels(bitmap: Bitmap) {
        val count = width * height
        val argb = IntArray(count)
        bitmap.getPixels(argb, 0, width, 0, 0, width, height)
        val rgb = pixels?.takeIf { it.size == count * 3 } ?: ByteArray(count * 3).also { pixels = it }
        var j = 0
        for (i in 0 until count) {
            val c = argb[i]
            rgb[j++] = ((c shr 16) and 0xFF).toByte() // R
            rgb[j++] = ((c shr 8) and 0xFF).toByte()  // G
            rgb[j++] = (c and 0xFF).toByte()          // B
        }
    }

    private fun analyzePixels() {
        val rgb = pixels!!
        val len = rgb.size
        val nPix = len / 3
        val idxBuf = indexedPixels?.takeIf { it.size == nPix } ?: ByteArray(nPix).also { indexedPixels = it }

        val nq = NeuQuantRgb(rgb, len, sampleFactor)
        colorTab = nq.process()
        var k = 0
        for (i in 0 until nPix) {
            val r = rgb[k++].toInt() and 0xFF
            val g = rgb[k++].toInt() and 0xFF
            val b = rgb[k++].toInt() and 0xFF
            idxBuf[i] = nq.map(r, g, b).toByte()
        }
        colorDepth = 8
        palSize = 7
    }

    private fun writeGraphicCtrlExt() {
        val os = out!!
        os.write(0x21) // extension introducer
        os.write(0xF9) // GCE label
        os.write(4)    // block size
        os.write(0)    // packed: no disposal, no transparency
        writeShort(delayCentis)
        os.write(0)    // transparent color index
        os.write(0)    // block terminator
    }

    private fun writeImageDesc() {
        val os = out!!
        os.write(0x2C) // image separator
        writeShort(0)  // left
        writeShort(0)  // top
        writeShort(width)
        writeShort(height)
        if (firstFrame) {
            os.write(0) // use Global Color Table
        } else {
            os.write(0x80 or palSize) // Local Color Table, 256 entries
        }
    }

    private fun writeLSD() {
        val os = out!!
        writeShort(width)
        writeShort(height)
        os.write(0x80 or 0x70 or palSize) // GCT present, 8-bit color res, 256 colors
        os.write(0) // background color index
        os.write(0) // pixel aspect ratio
    }

    private fun writeNetscapeExt() {
        val os = out!!
        os.write(0x21)
        os.write(0xFF)
        os.write(11)
        writeString("NETSCAPE2.0")
        os.write(3)
        os.write(1)
        writeShort(repeat)
        os.write(0)
    }

    private fun writePalette() {
        val os = out!!
        val tab = colorTab!!
        os.write(tab, 0, tab.size)
        val n = (3 * 256) - tab.size
        for (i in 0 until n) {
            os.write(0)
        }
    }

    private fun writePixels() {
        val encoder = GifLzwEncoder(width, height, indexedPixels!!, colorDepth)
        encoder.encode(out!!)
    }

    private fun writeShort(value: Int) {
        val os = out!!
        os.write(value and 0xFF)
        os.write((value ushr 8) and 0xFF)
    }

    private fun writeString(s: String) {
        val os = out!!
        for (ch in s) {
            os.write(ch.code)
        }
    }
}

/**
 * Anthony Dekker's NeuQuant neural-net color quantizer, operating in RGB order.
 */
private class NeuQuantRgb(
    private val thepicture: ByteArray,
    private val lengthcount: Int,
    sample: Int
) {
    private val netsize = 256
    private val prime1 = 499
    private val prime2 = 491
    private val prime3 = 487
    private val prime4 = 503
    private val minpicturebytes = 3 * prime4

    private val maxnetpos = netsize - 1
    private val netbiasshift = 4
    private val ncycles = 100

    private val intbiasshift = 16
    private val intbias = 1 shl intbiasshift
    private val gammashift = 10
    private val betashift = 10
    private val beta = intbias shr betashift
    private val betagamma = intbias shl (gammashift - betashift)

    private val initrad = netsize shr 3
    private val radiusbiasshift = 6
    private val radiusbias = 1 shl radiusbiasshift
    private val initradius = initrad * radiusbias
    private val radiusdec = 30

    private val alphabiasshift = 10
    private val initalpha = 1 shl alphabiasshift
    private val radbiasshift = 8
    private val radbias = 1 shl radbiasshift
    private val alpharadbshift = alphabiasshift + radbiasshift
    private val alpharadbias = 1 shl alpharadbshift

    private var samplefac = sample.coerceIn(1, 30)
    private val network = Array(netsize) { IntArray(4) }
    private val netindex = IntArray(256)
    private val bias = IntArray(netsize)
    private val freq = IntArray(netsize)
    private val radpower = IntArray(initrad)

    init {
        for (i in 0 until netsize) {
            val p = network[i]
            val v = (i shl (netbiasshift + 8)) / netsize
            p[0] = v
            p[1] = v
            p[2] = v
            freq[i] = intbias / netsize
            bias[i] = 0
        }
    }

    fun process(): ByteArray {
        learn()
        unbiasnet()
        inxbuild()
        return colorMap()
    }

    private fun colorMap(): ByteArray {
        val map = ByteArray(3 * netsize)
        val index = IntArray(netsize)
        for (i in 0 until netsize) {
            index[network[i][3]] = i
        }
        var k = 0
        for (i in 0 until netsize) {
            val j = index[i]
            map[k++] = network[j][0].coerceIn(0, 255).toByte()
            map[k++] = network[j][1].coerceIn(0, 255).toByte()
            map[k++] = network[j][2].coerceIn(0, 255).toByte()
        }
        return map
    }

    private fun inxbuild() {
        var previouscol = 0
        var startpos = 0
        for (i in 0 until netsize) {
            val p = network[i]
            var smallpos = i
            var smallval = p[1] // green channel
            for (j in i + 1 until netsize) {
                val q = network[j]
                if (q[1] < smallval) {
                    smallpos = j
                    smallval = q[1]
                }
            }
            val q = network[smallpos]
            if (i != smallpos) {
                for (c in 0..3) {
                    val t = q[c]
                    q[c] = p[c]
                    p[c] = t
                }
            }
            if (smallval != previouscol) {
                netindex[previouscol] = (startpos + i) shr 1
                for (j in previouscol + 1 until smallval) {
                    netindex[j] = i
                }
                previouscol = smallval
                startpos = i
            }
        }
        netindex[previouscol] = (startpos + maxnetpos) shr 1
        for (j in previouscol + 1 until 256) {
            netindex[j] = maxnetpos
        }
    }

    private fun learn() {
        if (lengthcount < minpicturebytes) samplefac = 1
        val alphadec = 30 + ((samplefac - 1) / 3)
        var pix = 0
        val lim = lengthcount
        val samplepixels = lengthcount / (3 * samplefac)
        var delta = samplepixels / ncycles
        if (delta == 0) delta = 1
        var alpha = initalpha
        var radius = initradius

        var rad = radius shr radiusbiasshift
        if (rad <= 1) rad = 0
        for (i in 0 until rad) {
            radpower[i] = alpha * (((rad * rad - i * i) * radbias) / (rad * rad))
        }

        val step = when {
            lengthcount < minpicturebytes -> 3
            lengthcount % prime1 != 0 -> 3 * prime1
            lengthcount % prime2 != 0 -> 3 * prime2
            lengthcount % prime3 != 0 -> 3 * prime3
            else -> 3 * prime4
        }

        var i = 0
        while (i < samplepixels) {
            val r = (thepicture[pix].toInt() and 0xFF) shl netbiasshift
            val g = (thepicture[pix + 1].toInt() and 0xFF) shl netbiasshift
            val b = (thepicture[pix + 2].toInt() and 0xFF) shl netbiasshift
            val j = contest(r, g, b)

            altersingle(alpha, j, r, g, b)
            if (rad != 0) {
                alterneigh(rad, j, r, g, b)
            }

            pix += step
            if (pix >= lim) pix -= lengthcount

            i++
            if (i % delta == 0) {
                alpha -= alpha / alphadec
                radius -= radius / radiusdec
                rad = radius shr radiusbiasshift
                if (rad <= 1) rad = 0
                for (k in 0 until rad) {
                    radpower[k] = alpha * (((rad * rad - k * k) * radbias) / (rad * rad))
                }
            }
        }
    }

    fun map(r: Int, g: Int, b: Int): Int {
        var bestd = 1000
        var best = -1
        var i = netindex[g]
        var j = i - 1

        while (i < netsize || j >= 0) {
            if (i < netsize) {
                val p = network[i]
                var dist = p[1] - g
                if (dist >= bestd) {
                    i = netsize
                } else {
                    i++
                    if (dist < 0) dist = -dist
                    var a = p[0] - r
                    if (a < 0) a = -a
                    dist += a
                    if (dist < bestd) {
                        a = p[2] - b
                        if (a < 0) a = -a
                        dist += a
                        if (dist < bestd) {
                            bestd = dist
                            best = p[3]
                        }
                    }
                }
            }
            if (j >= 0) {
                val p = network[j]
                var dist = g - p[1]
                if (dist >= bestd) {
                    j = -1
                } else {
                    j--
                    if (dist < 0) dist = -dist
                    var a = p[0] - r
                    if (a < 0) a = -a
                    dist += a
                    if (dist < bestd) {
                        a = p[2] - b
                        if (a < 0) a = -a
                        dist += a
                        if (dist < bestd) {
                            bestd = dist
                            best = p[3]
                        }
                    }
                }
            }
        }
        return if (best >= 0) best else 0
    }

    private fun unbiasnet() {
        for (i in 0 until netsize) {
            network[i][0] = network[i][0] shr netbiasshift
            network[i][1] = network[i][1] shr netbiasshift
            network[i][2] = network[i][2] shr netbiasshift
            network[i][3] = i
        }
    }

    private fun alterneigh(rad: Int, i: Int, r: Int, g: Int, b: Int) {
        val lo = (i - rad).coerceAtLeast(-1)
        val hi = (i + rad).coerceAtMost(netsize)
        var j = i + 1
        var k = i - 1
        var m = 1
        while (j < hi || k > lo) {
            val a = radpower[m++]
            if (j < hi) {
                val p = network[j++]
                p[0] -= (a * (p[0] - r)) / alpharadbias
                p[1] -= (a * (p[1] - g)) / alpharadbias
                p[2] -= (a * (p[2] - b)) / alpharadbias
            }
            if (k > lo) {
                val p = network[k--]
                p[0] -= (a * (p[0] - r)) / alpharadbias
                p[1] -= (a * (p[1] - g)) / alpharadbias
                p[2] -= (a * (p[2] - b)) / alpharadbias
            }
        }
    }

    private fun altersingle(alpha: Int, i: Int, r: Int, g: Int, b: Int) {
        val n = network[i]
        n[0] -= (alpha * (n[0] - r)) / initalpha
        n[1] -= (alpha * (n[1] - g)) / initalpha
        n[2] -= (alpha * (n[2] - b)) / initalpha
    }

    private fun contest(r: Int, g: Int, b: Int): Int {
        var bestd = Int.MAX_VALUE
        var bestbiasd = bestd
        var bestpos = -1
        var bestbiaspos = bestpos

        for (i in 0 until netsize) {
            val n = network[i]
            var dist = n[0] - r
            if (dist < 0) dist = -dist
            var a = n[1] - g
            if (a < 0) a = -a
            dist += a
            a = n[2] - b
            if (a < 0) a = -a
            dist += a
            if (dist < bestd) {
                bestd = dist
                bestpos = i
            }
            val biasdist = dist - (bias[i] shr (intbiasshift - netbiasshift))
            if (biasdist < bestbiasd) {
                bestbiasd = biasdist
                bestbiaspos = i
            }
            val betafreq = freq[i] shr betashift
            freq[i] -= betafreq
            bias[i] += betafreq shl gammashift
        }
        freq[bestpos] += beta
        bias[bestpos] -= betagamma
        return bestbiaspos
    }
}

/**
 * Standard GIF LZW raster data encoder (variable 9..12-bit codes).
 */
private class GifLzwEncoder(
    private val imgW: Int,
    private val imgH: Int,
    private val pixAry: ByteArray,
    colorDepth: Int
) {
    private val initCodeSize = colorDepth.coerceAtLeast(2)
    private var remaining = 0
    private var curPixel = 0

    private val bits = 12
    private val hsize = 5003
    private var nBits = 0
    private val maxBits = bits
    private var maxCode = 0
    private val maxMaxCode = 1 shl bits

    private val htab = IntArray(hsize)
    private val codetab = IntArray(hsize)
    private var freeEnt = 0
    private var clearFlg = false

    private var gInitBits = 0
    private var clearCode = 0
    private var eofCode = 0

    private var curAccum = 0
    private var curBits = 0
    private val masks = intArrayOf(
        0x0000, 0x0001, 0x0003, 0x0007, 0x000F, 0x001F, 0x003F, 0x007F,
        0x00FF, 0x01FF, 0x03FF, 0x07FF, 0x0FFF, 0x1FFF, 0x3FFF, 0x7FFF, 0xFFFF
    )

    private var aCount = 0
    private val accum = ByteArray(256)

    @Throws(IOException::class)
    fun encode(os: OutputStream) {
        os.write(initCodeSize)
        remaining = imgW * imgH
        curPixel = 0
        compress(initCodeSize + 1, os)
        os.write(0) // block terminator
    }

    @Throws(IOException::class)
    private fun charOut(c: Byte, outs: OutputStream) {
        accum[aCount++] = c
        if (aCount >= 254) flushChar(outs)
    }

    @Throws(IOException::class)
    private fun clBlock(outs: OutputStream) {
        clHash(hsize)
        freeEnt = clearCode + 2
        clearFlg = true
        output(clearCode, outs)
    }

    private fun clHash(hsize: Int) {
        htab.fill(-1, 0, hsize)
    }

    @Throws(IOException::class)
    private fun compress(initBits: Int, outs: OutputStream) {
        gInitBits = initBits
        clearFlg = false
        nBits = gInitBits
        maxCode = maxCode(nBits)

        clearCode = 1 shl (initBits - 1)
        eofCode = clearCode + 1
        freeEnt = clearCode + 2
        aCount = 0

        var ent = nextPixel()
        var hshift = 0
        var fcode = hsize
        while (fcode < 65536) {
            hshift++
            fcode *= 2
        }
        hshift = 8 - hshift
        val hsizeReg = hsize
        clHash(hsizeReg)

        output(clearCode, outs)

        outer@ while (true) {
            val c = nextPixel()
            if (c == -1) break
            fcode = (c shl maxBits) + ent
            var i = (c shl hshift) xor ent

            if (htab[i] == fcode) {
                ent = codetab[i]
                continue
            } else if (htab[i] >= 0) {
                var disp = hsizeReg - i
                if (i == 0) disp = 1
                do {
                    i -= disp
                    if (i < 0) i += hsizeReg
                    if (htab[i] == fcode) {
                        ent = codetab[i]
                        continue@outer
                    }
                } while (htab[i] >= 0)
            }
            output(ent, outs)
            ent = c
            if (freeEnt < maxMaxCode) {
                codetab[i] = freeEnt++
                htab[i] = fcode
            } else {
                clBlock(outs)
            }
        }
        output(ent, outs)
        output(eofCode, outs)
    }

    @Throws(IOException::class)
    private fun flushChar(outs: OutputStream) {
        if (aCount > 0) {
            outs.write(aCount)
            outs.write(accum, 0, aCount)
            aCount = 0
        }
    }

    private fun maxCode(nBits: Int): Int = (1 shl nBits) - 1

    private fun nextPixel(): Int {
        if (remaining == 0) return -1
        remaining--
        return pixAry[curPixel++].toInt() and 0xFF
    }

    @Throws(IOException::class)
    private fun output(code: Int, outs: OutputStream) {
        curAccum = curAccum and masks[curBits]
        curAccum = if (curBits > 0) {
            curAccum or (code shl curBits)
        } else {
            code
        }
        curBits += nBits

        while (curBits >= 8) {
            charOut((curAccum and 0xFF).toByte(), outs)
            curAccum = curAccum ushr 8
            curBits -= 8
        }

        if (freeEnt > maxCode || clearFlg) {
            if (clearFlg) {
                nBits = gInitBits
                maxCode = maxCode(nBits)
                clearFlg = false
            } else {
                nBits++
                maxCode = if (nBits == maxBits) maxMaxCode else maxCode(nBits)
            }
        }

        if (code == eofCode) {
            while (curBits > 0) {
                charOut((curAccum and 0xFF).toByte(), outs)
                curAccum = curAccum ushr 8
                curBits -= 8
            }
            flushChar(outs)
        }
    }
}
