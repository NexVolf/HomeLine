package com.localcall.app.ui.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Pure Kotlin QR Code encoder (Byte mode, Error Correction Level M, Versions 1..10).
 * Requires zero third-party libraries to keep APK and idle RAM minimal.
 */
object PureQrEncoder {

    data class QrMatrix(val size: Int, val modules: BooleanArray) {
        operator fun get(x: Int, y: Int): Boolean = modules[y * size + x]
    }

    // Total data codewords and EC codewords per block (1-2 blocks) for EC level M, versions 1..10
    private data class VersionSpec(
        val version: Int,
        val totalDataBytes: Int,
        val ecBytesPerBlock: Int,
        val numBlocks: Int,
        val alignmentCenters: IntArray
    )

    private val VERSIONS = listOf(
        VersionSpec(1, 16, 10, 1, intArrayOf()),
        VersionSpec(2, 28, 16, 1, intArrayOf(6, 18)),
        VersionSpec(3, 44, 26, 1, intArrayOf(6, 22)),
        VersionSpec(4, 64, 18, 2, intArrayOf(6, 26)),
        VersionSpec(5, 86, 24, 2, intArrayOf(6, 30)),
        VersionSpec(6, 108, 16, 4, intArrayOf(6, 34)),
        VersionSpec(7, 124, 18, 4, intArrayOf(6, 22, 38)),
        VersionSpec(8, 154, 22, 4, intArrayOf(6, 24, 42)),
        VersionSpec(9, 182, 22, 5, intArrayOf(6, 26, 46)),
        VersionSpec(10, 216, 26, 5, intArrayOf(6, 28, 50))
    )

    // Exact block capacities (data codewords) for versions 1..10 EC M:
    // v1:(16), v2:(28), v3:(44), v4:(32,32), v5:(43,43), v6:(27,27,27,27),
    // v7:(31,31,31,31), v8:(38,38,39,39), v9:(36,36,36,37,37), v10:(43,43,43,43,44)
    private fun blockDataSizes(spec: VersionSpec): IntArray {
        val base = spec.totalDataBytes / spec.numBlocks
        val extra = spec.totalDataBytes % spec.numBlocks
        return IntArray(spec.numBlocks) { i ->
            if (i < spec.numBlocks - extra) base else base + 1
        }
    }

    fun encode(text: String): QrMatrix {
        val utf8 = text.toByteArray(Charsets.UTF_8)
        val spec = VERSIONS.firstOrNull { spec ->
            val countBits = if (spec.version <= 9) 8 else 16
            val neededBits = 4 + countBits + utf8.size * 8
            neededBits <= spec.totalDataBytes * 8
        } ?: VERSIONS.last()

        val maxPayload = ((spec.totalDataBytes * 8) - 4 - if (spec.version <= 9) 8 else 16) / 8
        val dataBytes = if (utf8.size <= maxPayload) utf8 else utf8.copyOf(maxPayload)

        val bits = BitBuffer()
        bits.appendBits(0b0100, 4) // Byte mode
        bits.appendBits(dataBytes.size, if (spec.version <= 9) 8 else 16)
        for (b in dataBytes) {
            bits.appendBits(b.toInt() and 0xFF, 8)
        }

        val capacityBits = spec.totalDataBytes * 8
        val terminator = minOf(4, capacityBits - bits.length)
        bits.appendBits(0, terminator)
        while (bits.length % 8 != 0) bits.appendBit(0)

        var padToggle = true
        while (bits.length < capacityBits) {
            bits.appendBits(if (padToggle) 0xEC else 0x11, 8)
            padToggle = !padToggle
        }

        val rawData = bits.toByteArray()
        val dataBlocks = splitAndAddEc(rawData, spec)

        val size = spec.version * 4 + 17
        val modules = BooleanArray(size * size)
        val isFunction = BooleanArray(size * size)

        drawFunctionPatterns(spec, size, modules, isFunction)
        drawCodewords(size, dataBlocks, modules, isFunction)

        var bestMask = 0
        var bestPenalty = Int.MAX_VALUE
        for (mask in 0 until 8) {
            val candidate = modules.copyOf()
            applyMask(size, candidate, isFunction, mask)
            drawFormatBits(size, mask, candidate)
            val penalty = computePenalty(size, candidate)
            if (penalty < bestPenalty) {
                bestPenalty = penalty
                bestMask = mask
            }
        }

        applyMask(size, modules, isFunction, bestMask)
        drawFormatBits(size, bestMask, modules)
        return QrMatrix(size, modules)
    }

    private fun splitAndAddEc(data: ByteArray, spec: VersionSpec): ByteArray {
        val blockSizes = blockDataSizes(spec)
        val dataBlocks = Array(spec.numBlocks) { i -> ByteArray(blockSizes[i]) }
        val ecBlocks = Array(spec.numBlocks) { ByteArray(spec.ecBytesPerBlock) }
        val divisor = reedSolomonDivisor(spec.ecBytesPerBlock)

        var offset = 0
        for (i in 0 until spec.numBlocks) {
            val len = blockSizes[i]
            System.arraycopy(data, offset, dataBlocks[i], 0, len)
            offset += len
            ecBlocks[i] = reedSolomonRemainder(dataBlocks[i], divisor)
        }

        val out = ArrayList<Byte>(spec.totalDataBytes + spec.numBlocks * spec.ecBytesPerBlock)
        val maxDataLen = blockSizes.max()
        for (col in 0 until maxDataLen) {
            for (b in 0 until spec.numBlocks) {
                if (col < dataBlocks[b].size) out.add(dataBlocks[b][col])
            }
        }
        for (col in 0 until spec.ecBytesPerBlock) {
            for (b in 0 until spec.numBlocks) {
                out.add(ecBlocks[b][col])
            }
        }
        return out.toByteArray()
    }

    private fun drawFunctionPatterns(
        spec: VersionSpec,
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        // Timing patterns
        for (i in 0 until size) {
            setFn(size, 6, i, i % 2 == 0, modules, isFunction)
            setFn(size, i, 6, i % 2 == 0, modules, isFunction)
        }

        // Finder patterns + separators
        drawFinder(size, 3, 3, modules, isFunction)
        drawFinder(size, size - 4, 3, modules, isFunction)
        drawFinder(size, 3, size - 4, modules, isFunction)

        // Alignment patterns
        val centers = spec.alignmentCenters
        for (cx in centers) {
            for (cy in centers) {
                val overlapsFinder =
                    (cx == 6 && cy == 6) ||
                        (cx == 6 && cy == centers.last()) ||
                        (cx == centers.last() && cy == 6)
                if (!overlapsFinder) {
                    drawAlignment(size, cx, cy, modules, isFunction)
                }
            }
        }

        // Reserve format info & dark module
        for (i in 0..8) {
            if (i != 6) {
                setFn(size, 8, i, false, modules, isFunction)
                setFn(size, i, 8, false, modules, isFunction)
            }
        }
        for (i in 0..7) {
            setFn(size, size - 1 - i, 8, false, modules, isFunction)
            setFn(size, 8, size - 1 - i, false, modules, isFunction)
        }
        setFn(size, 8, size - 8, true, modules, isFunction)

        // Version info (versions >= 7)
        if (spec.version >= 7) {
            var rem = spec.version
            for (i in 0 until 12) {
                rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
            }
            val bits = (spec.version shl 12) or rem
            for (i in 0 until 18) {
                val bit = ((bits ushr i) and 1) != 0
                val a = size - 11 + (i % 3)
                val b = i / 3
                setFn(size, a, b, bit, modules, isFunction)
                setFn(size, b, a, bit, modules, isFunction)
            }
        }
    }

    private fun drawFinder(
        size: Int,
        cx: Int,
        cy: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        for (dy in -4..4) {
            for (dx in -4..4) {
                val x = cx + dx
                val y = cy + dy
                if (x in 0 until size && y in 0 until size) {
                    val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    val dark = dist != 2 && dist != 4
                    setFn(size, x, y, dark, modules, isFunction)
                }
            }
        }
    }

    private fun drawAlignment(
        size: Int,
        cx: Int,
        cy: Int,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        for (dy in -2..2) {
            for (dx in -2..2) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFn(size, cx + dx, cy + dy, dist != 1, modules, isFunction)
            }
        }
    }

    private fun setFn(
        size: Int,
        x: Int,
        y: Int,
        dark: Boolean,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        val idx = y * size + x
        modules[idx] = dark
        isFunction[idx] = true
    }

    private fun drawCodewords(
        size: Int,
        codewords: ByteArray,
        modules: BooleanArray,
        isFunction: BooleanArray
    ) {
        var bitIndex = 0
        val totalBits = codewords.size * 8
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                for (j in 0 until 2) {
                    val x = right - j
                    val upward = ((right + 1) and 2) == 0
                    val y = if (upward) size - 1 - vert else vert
                    val idx = y * size + x
                    if (!isFunction[idx] && bitIndex < totalBits) {
                        val b = codewords[bitIndex ushr 3].toInt() and 0xFF
                        modules[idx] = ((b ushr (7 - (bitIndex and 7))) and 1) != 0
                        bitIndex++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyMask(
        size: Int,
        modules: BooleanArray,
        isFunction: BooleanArray,
        mask: Int
    ) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (isFunction[idx]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> ((y / 2) + (x / 3)) % 2 == 0
                    5 -> ((x * y) % 2) + ((x * y) % 3) == 0
                    6 -> (((x * y) % 2) + ((x * y) % 3)) % 2 == 0
                    else -> (((x + y) % 2) + ((x * y) % 3)) % 2 == 0
                }
                if (invert) modules[idx] = !modules[idx]
            }
        }
    }

    private fun drawFormatBits(size: Int, mask: Int, modules: BooleanArray) {
        // EC Level M = 00
        val data = (0b00 shl 3) or mask
        var rem = data
        for (i in 0 until 10) {
            rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
        }
        val bits = ((data shl 10) or rem) xor 0x5412

        for (i in 0..5) {
            modules[i * size + 8] = ((bits ushr i) and 1) != 0
        }
        modules[7 * size + 8] = ((bits ushr 6) and 1) != 0
        modules[8 * size + 8] = ((bits ushr 7) and 1) != 0
        modules[8 * size + 7] = ((bits ushr 8) and 1) != 0
        for (i in 9..14) {
            modules[8 * size + (14 - i)] = ((bits ushr i) and 1) != 0
        }

        for (i in 0..7) {
            modules[8 * size + (size - 1 - i)] = ((bits ushr i) and 1) != 0
        }
        for (i in 8..14) {
            modules[(size - 15 + i) * size + 8] = ((bits ushr i) and 1) != 0
        }
    }

    private fun computePenalty(size: Int, modules: BooleanArray): Int {
        var penalty = 0
        // Rule 1: horizontal/vertical runs >= 5
        for (y in 0 until size) {
            var runColor = false
            var runLen = 0
            for (x in 0 until size) {
                val c = modules[y * size + x]
                if (x == 0 || c != runColor) {
                    if (runLen >= 5) penalty += runLen - 2
                    runColor = c
                    runLen = 1
                } else {
                    runLen++
                }
            }
            if (runLen >= 5) penalty += runLen - 2
        }
        for (x in 0 until size) {
            var runColor = false
            var runLen = 0
            for (y in 0 until size) {
                val c = modules[y * size + x]
                if (y == 0 || c != runColor) {
                    if (runLen >= 5) penalty += runLen - 2
                    runColor = c
                    runLen = 1
                } else {
                    runLen++
                }
            }
            if (runLen >= 5) penalty += runLen - 2
        }
        // Rule 2: 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = modules[y * size + x]
                if (c == modules[y * size + x + 1] &&
                    c == modules[(y + 1) * size + x] &&
                    c == modules[(y + 1) * size + x + 1]
                ) {
                    penalty += 3
                }
            }
        }
        // Rule 4: dark ratio balance
        var darkCount = 0
        for (m in modules) if (m) darkCount++
        val pct = (darkCount * 100) / modules.size
        penalty += (kotlin.math.abs(pct - 50) / 5) * 10
        return penalty
    }

    private fun reedSolomonDivisor(degree: Int): ByteArray {
        val result = ByteArray(degree)
        result[degree - 1] = 1
        var root = 1
        for (i in 0 until degree) {
            for (j in 0 until degree) {
                result[j] = gfMultiply(result[j].toInt() and 0xFF, root).toByte()
                if (j + 1 < degree) {
                    result[j] = ((result[j].toInt() and 0xFF) xor (result[j + 1].toInt() and 0xFF)).toByte()
                }
            }
            root = gfMultiply(root, 0x02)
        }
        return result
    }

    private fun reedSolomonRemainder(data: ByteArray, divisor: ByteArray): ByteArray {
        val result = ByteArray(divisor.size)
        for (b in data) {
            val factor = (b.toInt() and 0xFF) xor (result[0].toInt() and 0xFF)
            System.arraycopy(result, 1, result, 0, result.size - 1)
            result[result.size - 1] = 0
            for (i in divisor.indices) {
                result[i] = ((result[i].toInt() and 0xFF) xor
                    gfMultiply(divisor[i].toInt() and 0xFF, factor)).toByte()
            }
        }
        return result
    }

    private fun gfMultiply(x: Int, y: Int): Int {
        var a = x
        var b = y
        var z = 0
        for (bit in 0 until 8) {
            if ((b and 1) != 0) z = z xor a
            val hi = a and 0x80
            a = (a shl 1) and 0xFF
            if (hi != 0) a = a xor 0x1D
            b = b ushr 1
        }
        return z
    }

    private class BitBuffer {
        private val bytes = ArrayList<Byte>()
        var length: Int = 0
            private set

        fun appendBit(bit: Int) {
            if (length % 8 == 0) bytes.add(0)
            if (bit != 0) {
                val idx = length ushr 3
                val cur = bytes[idx].toInt() and 0xFF
                bytes[idx] = (cur or (1 shl (7 - (length and 7)))).toByte()
            }
            length++
        }

        fun appendBits(value: Int, bitLen: Int) {
            for (i in bitLen - 1 downTo 0) {
                appendBit((value ushr i) and 1)
            }
        }

        fun toByteArray(): ByteArray = bytes.toByteArray()
    }
}

@Composable
fun QrCodeCanvas(
    payload: String,
    modifier: Modifier = Modifier
) {
    val matrix = remember(payload) { PureQrEncoder.encode(payload) }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .padding(14.dp)
    ) {
        Canvas(modifier = Modifier.matchParentSize()) {
            val quietModules = 2
            val total = matrix.size + quietModules * 2
            val cellSize = size.minDimension / total.toFloat()
            val offsetX = (size.width - cellSize * total) / 2f
            val offsetY = (size.height - cellSize * total) / 2f

            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix[x, y]) {
                        drawRect(
                            color = Color(0xFF111111),
                            topLeft = Offset(
                                x = offsetX + (x + quietModules) * cellSize,
                                y = offsetY + (y + quietModules) * cellSize
                            ),
                            size = Size(cellSize + 0.3f, cellSize + 0.3f)
                        )
                    }
                }
            }
        }
    }
}
