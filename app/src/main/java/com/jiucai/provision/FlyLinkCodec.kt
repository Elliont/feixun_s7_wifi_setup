package com.jiucai.provision

/** s4/a.java d/e/f/g/n/o/x/z + s4/b.java。凭据编码在包长，不是报文正文。 */
object FlyLinkCodec {
    const val PORT = 28888
    const val INTERVAL_MS = 15L
    val guide: List<Int> = listOf(767, 768, 767, 768)

    fun crc8(data: ByteArray): Int {
        var crc = 0
        for (b in data) {
            crc = crc xor (b.toInt() and 255)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0x8c else crc ushr 1 }
        }
        return crc
    }

    fun lengths(password: String): List<Int> {
        require(password.length <= 63 && password.all { it.code in 32..126 })
        val bytes = password.toByteArray(Charsets.UTF_8)
        val direct = bytes.all { it.toInt() and 0xc0 == 0 }
        val values = mutableListOf<Int>()
        if (direct) values.addAll(bytes.map { it.toInt() and 255 })
        else {
            var accumulator = 0
            var bits = 0
            for (b in bytes) {
                accumulator = (accumulator shl 8) or (b.toInt() and 255)
                bits += 8
                while (bits >= 6) {
                    bits -= 6
                    values.add(accumulator ushr bits)
                    accumulator = accumulator and ((1 shl bits) - 1)
                }
            }
            if (bits > 0) values.add(accumulator shl (6 - bits))
        }
        // 原版调用 J(null, password, null, context)：不附加 SSID，不启用 AES。
        val blocks = (values.size + 7) / 8 + 1
        val flags = if (direct) 1 else 0
        val header = listOf(blocks or 64, flags or 128, bytes.size or 192, 767, 768)
        val checks = mutableListOf(blocks and 63, flags, bytes.size and 63)
        val data = mutableListOf<Int>()
        values.chunked(8).forEachIndexed { index, block ->
            val marker = (528 + index * 16) or (block.size - if (block.first() == 0) 2 else 1)
            data.add(marker); data.add(marker)
            block.forEachIndexed { offset, value ->
                if (offset != 0 || value != 0) {
                    data.add((offset shl 6) or value)
                    checks.add(value and 63)
                }
            }
            data.add(767); data.add(768)
        }
        val crc = crc8(checks.map { it.toByte() }.toByteArray()) and 63
        val prefix = if (crc == 0) listOf(523) else listOf(515, crc)
        return guide + prefix + header + data
    }

    fun packet(length: Int): ByteArray {
        require(length in 1..768)
        // s4/a.o: HAProxyConstants.AF_UNIX_BYTE = 0x30，其余字节为 0。
        return ByteArray(length).also { it[0] = 0x30 }
    }
}
