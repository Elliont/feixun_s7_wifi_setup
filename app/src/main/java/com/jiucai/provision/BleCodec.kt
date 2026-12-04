package com.jiucai.provision

/** ka/b.java 和 la/b.java；MAC 按显示顺序拆字节，不能反转。 */
class BleCodec(mac: String) {
    private val key: ByteArray = mac.split(':').also {
        require(it.size == 6 && it.all { part -> part.matches(Regex("[0-9a-fA-F]{2}")) })
    }.map { it.toInt(16).toByte() }.toByteArray()

    data class Frame(val opcode: Int, val payload: ByteArray)

    fun encode(opcode: Int, payload: ByteArray = byteArrayOf()): ByteArray {
        require(opcode in 0..255 && payload.size <= 16)
        val frame = byteArrayOf(0xdb.toByte(), (payload.size + 1).toByte(), opcode.toByte()) + payload + byteArrayOf(0)
        frame[frame.lastIndex] = frame.fold(0) { a, b -> a xor (b.toInt() and 255) }.toByte()
        payload.indices.forEach { frame[it + 3] = (payload[it].toInt() xor key[it % 6].toInt()).toByte() }
        return frame
    }

    fun fragments(opcode: Int, text: String): List<ByteArray> {
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= 225)
        val count = maxOf(1, (bytes.size + 14) / 15)
        return (0 until count).map { index ->
            val part = bytes.copyOfRange(index * 15, minOf(bytes.size, (index + 1) * 15))
            encode(opcode, byteArrayOf(((count shl 4) or (index + 1)).toByte()) + part)
        }
    }

    fun decode(bytes: ByteArray): Frame? {
        if (bytes.size !in 4..20 || bytes[0] != 0xbd.toByte() || (bytes[1].toInt() and 255) != bytes.size - 3) return null
        val plain = bytes.copyOf()
        for (i in 3 until plain.lastIndex) plain[i] = (plain[i].toInt() xor key[(i - 3) % 6].toInt()).toByte()
        if (plain.fold(0) { a, b -> a xor (b.toInt() and 255) } != 0) return null
        return Frame(plain[2].toInt() and 255, plain.copyOfRange(3, plain.lastIndex))
    }
}
