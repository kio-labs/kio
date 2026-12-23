package kio.postgres.types

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.SerializersModule

@OptIn(ExperimentalSerializationApi::class)
internal class PostgresEncoder(
    private val postgres: PostgresFormat,
    private val output: PgByteArrayOutput,
) : AbstractEncoder(), Encoder, CompositeEncoder {
    override val serializersModule: SerializersModule = postgres.serializersModule

    override fun encodeNull() {
        output.writeInt(-1)
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
        return when ((descriptor as? PgSerialDescriptor)?.pgKind) {
            PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveEncoder(postgres, output).apply { reserveLength() }
            }

            PgTypeKind.ARRAY -> {
                PostgresArrayEncoder(postgres, output)
            }

            else -> {
                output.writeShort(descriptor.elementsCount.toShort())
                PostgresRowEncoder(postgres, output)
            }
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
private class PostgresRowEncoder(
    private val postgres: PostgresFormat,
    private val output: PgByteArrayOutput,
) : AbstractEncoder(), Encoder, CompositeEncoder {
    override val serializersModule: SerializersModule = postgres.serializersModule

    override fun <T : Any> encodeNullableSerializableElement(
        descriptor: SerialDescriptor,
        index: Int,
        serializer: SerializationStrategy<T>,
        value: T?
    ) {
        if (value == null) {
            encodeNull()
        } else {
            encodeSerializableElement(descriptor, index, serializer, value)
        }
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
        return when ((descriptor as? PgSerialDescriptor)?.pgKind) {
            PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveEncoder(postgres, output).apply { reserveLength() }
            }

            PgTypeKind.MULTI_RANGE -> {
                PostgresMultiRangeEncoder(output, postgres)
            }

            PgTypeKind.ARRAY -> {
                PostgresArrayEncoder(postgres, output)
            }

            PgTypeKind.RANGE -> {
                PostgresRangeEncoder(output, postgres)
            }

            null -> this
        }
    }

    @ExperimentalSerializationApi
    override fun encodeNull() {
        output.writeInt(-1)
    }
}

@OptIn(ExperimentalSerializationApi::class)
private class PostgresMultiRangeEncoder(
    private val output: PgByteArrayOutput,
    private val postgres: PostgresFormat,
) : AbstractEncoder(), Encoder, CompositeEncoder {
    override val serializersModule: SerializersModule = postgres.serializersModule

    private val lengthPos = output.reserveInt()

    override fun encodeInt(value: Int) {
        output.writeInt(value)
    }

    override fun <T> encodeSerializableElement(
        descriptor: SerialDescriptor,
        index: Int,
        serializer: SerializationStrategy<T>,
        value: T
    ) {
        val elementDescriptor = serializer.descriptor
        val encoder = when ((elementDescriptor as? PgSerialDescriptor)?.pgKind) {
            PgTypeKind.RANGE -> {
                PostgresRangeEncoder(output, postgres)
            }

            else -> error("not support encode ${elementDescriptor.serialName} in multi-range encoder.")
        }
        encoder.encodeSerializableValue(serializer, value)
    }

    override fun endStructure(descriptor: SerialDescriptor) {
        output.patchInt(lengthPos, output.size - lengthPos - 4)
    }
}

@OptIn(ExperimentalSerializationApi::class)
private class PostgresRangeEncoder(
    private val output: PgByteArrayOutput,
    private val postgres: PostgresFormat,
) : AbstractEncoder(), Encoder, CompositeEncoder {
    override val serializersModule: SerializersModule = postgres.serializersModule

    private val lengthPos = output.reserveInt()

    override fun encodeByte(value: Byte) {
        output.writeByte(value)
    }

    override fun <T> encodeSerializableElement(
        descriptor: SerialDescriptor,
        index: Int,
        serializer: SerializationStrategy<T>,
        value: T
    ) {
        val elementDescriptor = descriptor.getElementDescriptor(index)
        val encoder = when (elementDescriptor.asPgDescriptor()?.pgKind) {
            PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveEncoder(postgres, output).apply { reserveLength() }
            }
            else -> error("not support type for ${elementDescriptor.serialName} in range encoder")
        }
        encoder.encodeSerializableValue(serializer, value)
    }

    override fun endStructure(descriptor: SerialDescriptor) {
        output.patchInt(lengthPos, output.size - lengthPos - 4)
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class PostgresArrayEncoder(
    private val postgres: PostgresFormat,
    private val output: PgByteArrayOutput,
) : AbstractEncoder(), Encoder, CompositeEncoder {
    override val serializersModule: SerializersModule = postgres.serializersModule

    fun <T> encodePgArray(
        serializer: SerializationStrategy<T>,
        pgArray: PgArray<T>,
    ) {
        val elementOid = serializer.descriptor.asPgDescriptor()?.oid
            ?: error("Unsupported array element descriptor: ${serializer.descriptor.serialName}")
        val collectionSize = pgArray.values.size
        val ndim = pgArray.dimension

        val totalSizePos = output.reserveInt()

        // write array header
        output.writeInt(ndim)
        val hasNullPos = output.reserveInt()
        output.writeInt(elementOid)

        if (ndim == 1) {
            val dimLength = pgArray.lengths.getOrNull(0)
                ?: collectionSize.div(ndim)
            output.writeInt(dimLength)
            val lowerBound = pgArray.lowerBounds.getOrNull(0) ?: 1
            output.writeInt(lowerBound)
        } else {
            repeat(ndim) { i ->
                val dimLength = pgArray.lengths.getOrNull(i)
                    ?: error("dimension length is required when setting array for $ndim dimension.")
                output.writeInt(dimLength)
                val lowerBound = pgArray.lowerBounds.getOrNull(i) ?: 1
                output.writeInt(lowerBound)
            }
        }

        // write array elements directly into output, reusing a single primitive encoder
        var hasNull = false
        val elementEncoder = PostgresPrimitiveEncoder(postgres, output)
        for (value in pgArray.values) {
            elementEncoder.encodeSerializableValue(serializer, value)
            if (elementEncoder.isMarkedNull) {
                hasNull = true
            }
        }

        output.patchInt(hasNullPos, if (hasNull) 1 else 0)
        output.patchInt(totalSizePos, output.size - totalSizePos - 4)
    }
}

internal interface PgEncoder : Encoder {
    fun encodeByteArray(value: ByteArray)
}

internal interface PgCompositeEncoder : CompositeEncoder {
    fun encodeByteArrayElement(descriptor: SerialDescriptor, index: Int, value: ByteArray)
}

@OptIn(ExperimentalSerializationApi::class)
private class PostgresPrimitiveEncoder(
    postgres: PostgresFormat,
    private val output: PgByteArrayOutput,
) : AbstractEncoder(), PgEncoder, PgCompositeEncoder {
    override val serializersModule: SerializersModule = postgres.serializersModule

    private var lengthPos = -1
    var isMarkedNull = false

    fun reserveLength() {
        isMarkedNull = false
        lengthPos = output.reserveInt()
    }

    override fun encodeByteArrayElement(descriptor: SerialDescriptor, index: Int, value: ByteArray) {
        if (encodeElement(descriptor, index)) encodeByteArray(value)
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
        if (lengthPos == -1) {
            reserveLength()
        }
        return this
    }

    override fun endStructure(descriptor: SerialDescriptor) {
        if (!isMarkedNull) {
            output.patchInt(lengthPos, output.size - lengthPos - 4)
        }
        lengthPos = -1
    }

    override fun encodeByteArray(value: ByteArray) {
        output.writeBytes(value)
    }

    override fun encodeBoolean(value: Boolean) {
        val code = if (value) 1 else 0
        output.writeByte(code.toByte())
    }

    override fun encodeChar(value: Char) {
        output.writeUtf8Char(value)
    }

    override fun encodeLong(value: Long) {
        output.writeLong(value)
    }

    override fun encodeInt(value: Int) {
        output.writeInt(value)
    }

    override fun encodeByte(value: Byte) {
        output.writeByte(value)
    }

    override fun encodeShort(value: Short) {
        output.writeShort(value)
    }

    override fun encodeString(value: String) {
        output.writeString(value)
    }

    override fun encodeFloat(value: Float) {
        output.writeFloat(value)
    }

    override fun encodeDouble(value: Double) {
        output.writeDouble(value)
    }

    @ExperimentalSerializationApi
    override fun encodeNull() {
        isMarkedNull = true
        if (lengthPos != -1) {
            output.patchInt(lengthPos, -1)
            lengthPos = -1
        } else {
            output.writeInt(-1)
        }
    }
}
