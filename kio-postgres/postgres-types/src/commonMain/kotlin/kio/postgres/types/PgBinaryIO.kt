package kio.postgres.types

import kotlinx.io.EOFException

/**
 * Growable big-endian byte array output supporting length-prefix backpatching
 * so nested Postgres values can be encoded directly without intermediate Buffers.
 */
internal class PgByteArrayOutput(initialCapacity: Int = 64) {
    private var data = ByteArray(initialCapacity)
    var size: Int = 0
        private set

    fun reserveInt(): Int {
        val pos = size
        ensureCapacity(4)
        size += 4
        return pos
    }

    fun patchInt(offset: Int, value: Int) {
        data[offset] = (value ushr 24).toByte()
        data[offset + 1] = (value ushr 16).toByte()
        data[offset + 2] = (value ushr 8).toByte()
        data[offset + 3] = value.toByte()
    }

    fun writeByte(value: Byte) {
        ensureCapacity(1)
        data[size++] = value
    }

    fun writeShort(value: Short) {
        ensureCapacity(2)
        val v = value.toInt()
        data[size++] = (v ushr 8).toByte()
        data[size++] = v.toByte()
    }

    fun writeInt(value: Int) {
        ensureCapacity(4)
        data[size++] = (value ushr 24).toByte()
        data[size++] = (value ushr 16).toByte()
        data[size++] = (value ushr 8).toByte()
        data[size++] = value.toByte()
    }

    fun writeLong(value: Long) {
        ensureCapacity(8)
        data[size++] = (value ushr 56).toByte()
        data[size++] = (value ushr 48).toByte()
        data[size++] = (value ushr 40).toByte()
        data[size++] = (value ushr 32).toByte()
        data[size++] = (value ushr 24).toByte()
        data[size++] = (value ushr 16).toByte()
        data[size++] = (value ushr 8).toByte()
        data[size++] = value.toByte()
    }

    fun writeFloat(value: Float) {
        writeInt(value.toRawBits())
    }

    fun writeDouble(value: Double) {
        writeLong(value.toRawBits())
    }

    fun writeBytes(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        ensureCapacity(bytes.size)
        bytes.copyInto(data, destinationOffset = size)
        size += bytes.size
    }

    fun writeUtf8Char(value: Char) {
        val code = value.code
        if (code < 0x80) {
            writeByte(code.toByte())
        } else if (code < 0x800) {
            ensureCapacity(2)
            data[size++] = (0xC0 or (code ushr 6)).toByte()
            data[size++] = (0x80 or (code and 0x3F)).toByte()
        } else {
            ensureCapacity(3)
            data[size++] = (0xE0 or (code ushr 12)).toByte()
            data[size++] = (0x80 or ((code ushr 6) and 0x3F)).toByte()
            data[size++] = (0x80 or (code and 0x3F)).toByte()
        }
    }

    fun writeString(value: String) {
        if (value.isEmpty()) return
        // Every UTF-16 code unit produces at most 3 UTF-8 bytes (surrogate pairs produce 4 for 2 units).
        ensureCapacity(value.length * 3)
        var i = 0
        val len = value.length
        while (i < len) {
            val c = value[i].code
            if (c < 0x80) {
                data[size++] = c.toByte()
            } else if (c < 0x800) {
                data[size++] = (0xC0 or (c ushr 6)).toByte()
                data[size++] = (0x80 or (c and 0x3F)).toByte()
            } else if (c in 0xD800..0xDBFF && i + 1 < len) {
                val low = value[i + 1].code
                if (low in 0xDC00..0xDFFF) {
                    val cp = 0x10000 + ((c - 0xD800) shl 10) + (low - 0xDC00)
                    data[size++] = (0xF0 or (cp ushr 18)).toByte()
                    data[size++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                    data[size++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                    data[size++] = (0x80 or (cp and 0x3F)).toByte()
                    i++
                } else {
                    writeReplacementChar()
                }
            } else if (c in 0xD800..0xDFFF) {
                writeReplacementChar()
            } else {
                data[size++] = (0xE0 or (c ushr 12)).toByte()
                data[size++] = (0x80 or ((c ushr 6) and 0x3F)).toByte()
                data[size++] = (0x80 or (c and 0x3F)).toByte()
            }
            i++
        }
    }

    fun toByteArray(): ByteArray {
        return if (size == data.size) data else data.copyOf(size)
    }

    private fun writeReplacementChar() {
        data[size++] = 0xEF.toByte()
        data[size++] = 0xBF.toByte()
        data[size++] = 0xBD.toByte()
    }

    private fun ensureCapacity(additional: Int) {
        val required = size + additional
        if (required <= data.size) return
        var newCapacity = data.size * 2
        while (newCapacity < required) {
            newCapacity *= 2
        }
        data = data.copyOf(newCapacity)
    }
}

/**
 * Zero-copy big-endian cursor over a [ByteArray] for Postgres binary decoding.
 */
internal class PgByteArrayInput(private val data: ByteArray) {
    var offset: Int = 0
        private set

    val remaining: Int get() = data.size - offset

    fun exhausted(): Boolean = offset >= data.size

    fun require(byteCount: Int) {
        if (remaining < byteCount) {
            throw EOFException("Expected $byteCount bytes, but only $remaining remaining")
        }
    }

    fun skip(byteCount: Int) {
        require(byteCount)
        offset += byteCount
    }

    fun peekInt(): Int {
        require(4)
        return ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)
    }

    fun readByte(): Byte {
        require(1)
        return data[offset++]
    }

    fun readShort(): Short {
        require(2)
        val result = ((data[offset].toInt() and 0xFF) shl 8) or
            (data[offset + 1].toInt() and 0xFF)
        offset += 2
        return result.toShort()
    }

    fun readInt(): Int {
        val result = peekInt()
        offset += 4
        return result
    }

    fun readLong(): Long {
        require(8)
        val result = ((data[offset].toLong() and 0xFF) shl 56) or
            ((data[offset + 1].toLong() and 0xFF) shl 48) or
            ((data[offset + 2].toLong() and 0xFF) shl 40) or
            ((data[offset + 3].toLong() and 0xFF) shl 32) or
            ((data[offset + 4].toLong() and 0xFF) shl 24) or
            ((data[offset + 5].toLong() and 0xFF) shl 16) or
            ((data[offset + 6].toLong() and 0xFF) shl 8) or
            (data[offset + 7].toLong() and 0xFF)
        offset += 8
        return result
    }

    fun readFloat(): Float = Float.fromBits(readInt())

    fun readDouble(): Double = Double.fromBits(readLong())

    fun readByteArray(length: Int): ByteArray {
        require(length)
        val result = data.copyOfRange(offset, offset + length)
        offset += length
        return result
    }

    fun readString(length: Int): String {
        require(length)
        val result = data.decodeToString(offset, offset + length)
        offset += length
        return result
    }

    fun readUtf8CodePoint(): Int {
        require(1)
        val b0 = data[offset].toInt() and 0xFF
        return when {
            b0 < 0x80 -> {
                offset += 1
                b0
            }
            (b0 and 0xE0) == 0xC0 -> {
                require(2)
                val b1 = data[offset + 1].toInt() and 0x3F
                offset += 2
                ((b0 and 0x1F) shl 6) or b1
            }
            (b0 and 0xF0) == 0xE0 -> {
                require(3)
                val b1 = data[offset + 1].toInt() and 0x3F
                val b2 = data[offset + 2].toInt() and 0x3F
                offset += 3
                ((b0 and 0x0F) shl 12) or (b1 shl 6) or b2
            }
            (b0 and 0xF8) == 0xF0 -> {
                require(4)
                val b1 = data[offset + 1].toInt() and 0x3F
                val b2 = data[offset + 2].toInt() and 0x3F
                val b3 = data[offset + 3].toInt() and 0x3F
                offset += 4
                ((b0 and 0x07) shl 18) or (b1 shl 12) or (b2 shl 6) or b3
            }
            else -> {
                offset += 1
                0xFFFD
            }
        }
    }
}
