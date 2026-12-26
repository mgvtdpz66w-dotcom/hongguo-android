package com.hongguo.app

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

// CENC (cenc-aes-ctr) progressive MP4 解密，与 iOS 版 CENCDecrypt.swift 同逻辑：
// senc 在 stbl，样本位置由 stsz/stsc/stco(co64) 算出，AES-CTR 原地解密，
// encv/enca 还原原始格式，sinf/senc/saiz/saio 置 free。
object Cenc {
    private class Box(val type: String, val start: Int, val size: Int, val header: Int) {
        val body get() = start + header
        val end get() = start + size
    }

    private class Sample(val offset: Int, val size: Int, val iv: ByteArray,
                         val subs: List<Pair<Int, Int>>?)

    private fun boxes(d: ByteArray, from: Int, to: Int): List<Box> {
        val out = mutableListOf<Box>()
        var p = from
        while (p + 8 <= to) {
            var size = read32(d, p).toLong()
            val type = String(d, p + 4, 4, Charsets.US_ASCII)
            var header = 8
            if (size == 1L) { size = read64(d, p + 8); header = 16 }
            else if (size == 0L) size = (to - p).toLong()
            if (size < header || p + size > to) break
            out.add(Box(type, p, size.toInt(), header))
            p += size.toInt()
        }
        return out
    }

    private fun find(d: ByteArray, box: Box, path: List<String>): Box? {
        var cur = box
        for (name in path) {
            cur = boxes(d, cur.body, cur.end).firstOrNull { it.type == name } ?: return null
        }
        return cur
    }

    private fun read32(d: ByteArray, p: Int): Int =
        ((d[p].toInt() and 0xFF) shl 24) or ((d[p + 1].toInt() and 0xFF) shl 16) or
        ((d[p + 2].toInt() and 0xFF) shl 8) or (d[p + 3].toInt() and 0xFF)

    private fun read64(d: ByteArray, p: Int): Long =
        (read32(d, p).toLong() shl 32) or (read32(d, p + 4).toLong() and 0xFFFFFFFFL)

    private fun read16(d: ByteArray, p: Int): Int =
        ((d[p].toInt() and 0xFF) shl 8) or (d[p + 1].toInt() and 0xFF)

    fun decrypt(data: ByteArray, keyHex: String): ByteArray? {
        val key = ByteArray(keyHex.length / 2)
        for (i in key.indices) {
            key[i] = keyHex.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: return null
        }
        if (key.size != 16) return null
        val d = data
        val moov = boxes(d, 0, d.size).firstOrNull { it.type == "moov" } ?: return null
        val samples = mutableListOf<Sample>()
        for (trak in boxes(d, moov.body, moov.end).filter { it.type == "trak" }) {
            samples += parseTrak(d, trak)
        }
        for (s in samples) decryptSample(d, s, key)
        return d
    }

    private fun parseTrak(d: ByteArray, trak: Box): List<Sample> {
        val stbl = find(d, trak, listOf("mdia", "minf", "stbl")) ?: return emptyList()
        val stsd = boxes(d, stbl.body, stbl.end).firstOrNull { it.type == "stsd" }
            ?: return emptyList()
        val entry = boxes(d, stsd.body + 8, stsd.end).firstOrNull() ?: return emptyList()
        if (entry.type != "encv" && entry.type != "enca") return emptyList()
        var start = if (entry.type == "encv") 78 else 28
        if (entry.type == "enca") {
            when (read16(d, entry.body + 8)) {
                1 -> start += 16
                2 -> start += 36
            }
        }
        var format = if (entry.type == "encv") "hvc1" else "mp4a"
        var ivSize = 0
        var constIV = ByteArray(0)
        var isProtected = false
        for (b in boxes(d, entry.body + start, entry.end).filter { it.type == "sinf" }) {
            boxes(d, b.body, b.end).firstOrNull { it.type == "frma" }?.let {
                format = String(d, it.body, 4, Charsets.US_ASCII)
            }
            find(d, b, listOf("schi", "tenc"))?.let { tenc ->
                isProtected = d[tenc.body + 6].toInt() != 0
                ivSize = d[tenc.body + 7].toInt() and 0xFF
                if (isProtected && ivSize == 0 && tenc.size - tenc.header >= 25) {
                    val n = d[tenc.body + 24].toInt() and 0xFF
                    constIV = d.copyOfRange(tenc.body + 25, tenc.body + 25 + n)
                }
            }
            "free".toByteArray(Charsets.US_ASCII).copyInto(d, b.start + 4)
        }
        format.toByteArray(Charsets.US_ASCII).copyInto(d, entry.start + 4)
        if (!isProtected) return emptyList()

        var sizes = listOf<Int>()
        val stsc = mutableListOf<Pair<Int, Int>>()
        var chunkOffsets = listOf<Long>()
        val ivs = mutableListOf<ByteArray>()
        val subsList = mutableListOf<List<Pair<Int, Int>>?>()
        var hasSenc = false
        var saizDefault = 0
        var saizSizes = listOf<Int>()
        var saioOffsets = listOf<Long>()

        for (b in boxes(d, stbl.body, stbl.end)) {
            when (b.type) {
                "stsz" -> {
                    val fixed = read32(d, b.body + 4)
                    val n = read32(d, b.body + 8)
                    sizes = (0 until n).map {
                        if (fixed != 0) fixed else read32(d, b.body + 12 + 4 * it)
                    }
                }
                "stsc" -> {
                    val n = read32(d, b.body + 4)
                    for (k in 0 until n) {
                        val e = b.body + 8 + 12 * k
                        stsc.add(read32(d, e) to read32(d, e + 4))
                    }
                }
                "stco", "co64" -> {
                    val n = read32(d, b.body + 4)
                    val w = if (b.type == "co64") 8 else 4
                    chunkOffsets = (0 until n).map {
                        if (w == 4) read32(d, b.body + 8 + 4 * it).toLong() and 0xFFFFFFFFL
                        else read64(d, b.body + 8 + 8 * it)
                    }
                }
                "senc" -> {
                    hasSenc = true
                    val flags = read32(d, b.body) and 0xFFFFFF
                    val n = read32(d, b.body + 4)
                    var p = b.body + 8
                    repeat(n) {
                        if (ivSize > 0) {
                            ivs.add(d.copyOfRange(p, p + ivSize)); p += ivSize
                        } else ivs.add(constIV)
                        if (flags and 2 != 0) {
                            val m = read16(d, p); p += 2
                            val subs = mutableListOf<Pair<Int, Int>>()
                            repeat(m) {
                                subs.add(read16(d, p) to read32(d, p + 2)); p += 6
                            }
                            subsList.add(subs)
                        } else subsList.add(null)
                    }
                    "free".toByteArray(Charsets.US_ASCII).copyInto(d, b.start + 4)
                }
                "saiz" -> {
                    var p = b.body + 4
                    if (d[b.body + 3].toInt() and 1 != 0) p += 8
                    saizDefault = d[p].toInt() and 0xFF
                    val n = read32(d, p + 1)
                    if (saizDefault == 0) {
                        saizSizes = (0 until n).map { d[p + 5 + it].toInt() and 0xFF }
                    }
                    "free".toByteArray(Charsets.US_ASCII).copyInto(d, b.start + 4)
                }
                "saio" -> {
                    var p = b.body + 4
                    if (d[b.body + 3].toInt() and 1 != 0) p += 8
                    val n = read32(d, p)
                    val w = if (d[b.body].toInt() == 1) 8 else 4
                    saioOffsets = (0 until n).map {
                        if (w == 4) read32(d, p + 4 + 4 * it).toLong() and 0xFFFFFFFFL
                        else read64(d, p + 4 + 8 * it)
                    }
                    "free".toByteArray(Charsets.US_ASCII).copyInto(d, b.start + 4)
                }
            }
        }

        if (!hasSenc && saioOffsets.size == 1) {
            var p = saioOffsets[0].toInt()
            for (k in sizes.indices) {
                val infoSize = if (saizDefault != 0) saizDefault
                    else if (k < saizSizes.size) saizSizes[k] else ivSize
                val startP = p
                if (ivSize > 0) {
                    ivs.add(d.copyOfRange(p, p + ivSize)); p += ivSize
                } else ivs.add(constIV)
                if (infoSize > ivSize) {
                    val m = read16(d, p); p += 2
                    val subs = mutableListOf<Pair<Int, Int>>()
                    repeat(m) {
                        subs.add(read16(d, p) to read32(d, p + 2)); p += 6
                    }
                    subsList.add(subs)
                } else subsList.add(null)
                p = startP + infoSize
            }
        }

        val samples = mutableListOf<Sample>()
        var sampleIndex = 0
        for ((chunkIdx, chunkOffset) in chunkOffsets.withIndex()) {
            val chunkNo = chunkIdx + 1
            var perChunk = 0
            for (e in stsc) if (e.first <= chunkNo) perChunk = e.second
            var offset = chunkOffset
            repeat(perChunk) {
                if (sampleIndex >= sizes.size) return@repeat
                val size = sizes[sampleIndex]
                samples.add(Sample(
                    offset.toInt(), size,
                    if (sampleIndex < ivs.size) ivs[sampleIndex] else constIV,
                    if (sampleIndex < subsList.size) subsList[sampleIndex] else null))
                offset += size
                sampleIndex++
            }
        }
        return samples
    }

    private fun decryptSample(d: ByteArray, s: Sample, key: ByteArray) {
        if (s.offset + s.size > d.size || s.size <= 0) return
        val iv = ByteArray(16)
        s.iv.copyInto(iv, 0, 0, minOf(s.iv.size, 16))
        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        fun cryptRange(start: Int, length: Int) {
            if (length <= 0 || start + length > d.size) return
            val out = cipher.update(d, start, length)
            out?.copyInto(d, start)
        }
        if (s.subs != null) {
            var p = s.offset
            for ((clear, enc) in s.subs) {
                p += clear
                cryptRange(p, enc)
                p += enc
            }
        } else {
            cryptRange(s.offset, s.size)
        }
    }
}
