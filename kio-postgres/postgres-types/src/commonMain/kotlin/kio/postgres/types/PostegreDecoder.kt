package kio.postgres.types

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.modules.SerializersModule

internal interface PgDecoder : Decoder {
    fun decodeByteArray(): ByteArray
}

internal interface PgCompositeDecoder : CompositeDecoder {
    fun decodeByteArrayElement(descriptor: SerialDescriptor, index: Int): ByteArray
}

@OptIn(ExperimentalSerializationApi::class)
internal class PostgresDecoder(
    val postgres: PostgresFormat,
    private val input: PgByteArrayInput
) : AbstractDecoder(), Decoder, CompositeDecoder {
    override val serializersModule: SerializersModule = postgres.serializersModule

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        TODO("Not yet implemented")
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        return when ((descriptor as? PgSerialDescriptor)?.pgKind) {
            PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveDecoder(postgres, input)
            }

            PgTypeKind.ARRAY -> {
                PostgresArrayDecoder(postgres, input)
            }

            else -> {
                PostgresRowDecoder(postgres, input)
            }
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
private class PostgresRowDecoder(
    private val postegre: PostgresFormat,
    private val input: PgByteArrayInput,
) : AbstractDecoder(), Decoder, CompositeDecoder {
    private val elementCount = input.readShort().toInt()

    override val serializersModule: SerializersModule = postegre.serializersModule

    override fun decodeSequentially(): Boolean = true

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        TODO("Not yet implemented")
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        val pg = descriptor as? PgSerialDescriptor
        return when (pg?.pgKind) {
            PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveDecoder(postegre, input)
            }

            PgTypeKind.RANGE -> {
                PostgresRangeDecoder(postegre, input)
            }

            PgTypeKind.MULTI_RANGE -> {
                PostgresMultiRangeDecoder(postegre, input)
            }

            PgTypeKind.ARRAY -> {
                PostgresArrayDecoder(postegre, input)
            }

            null -> {
                if (descriptor.kind == StructureKind.CLASS) {
                    val length = input.readInt()
                    check(length >= 0) { "Unexpected null composite value" }
                    PostgresCompositeDecoder(postegre, descriptor, input)
                } else {
                    error("Not support ${descriptor.serialName}")
                }
            }
        }
    }

    override fun decodeNotNullMark(): Boolean {
        input.require(4)
        val size = input.peekInt()
        if (size == -1) {
            input.skip(4)
            return false
        }

        return true
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class PostgresCompositeDecoder(
    val postegre: PostgresFormat,
    descriptor: SerialDescriptor,
    val input: PgByteArrayInput,
) : AbstractDecoder(), Decoder, CompositeDecoder {
    override val serializersModule: SerializersModule = postegre.serializersModule

    init {
        check(input.readInt() == descriptor.elementsCount)
    }

    override fun decodeSequentially(): Boolean = true

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        TODO("Not yet implemented")
    }

    override fun <T> decodeSerializableElement(
        descriptor: SerialDescriptor,
        index: Int,
        deserializer: DeserializationStrategy<T>,
        previousValue: T?
    ): T {
        val elementDescriptor = descriptor.getElementDescriptor(index)
        val oid = input.readInt()
        val pgElement = elementDescriptor.asPgDescriptor()
        val decoder = when {
            pgElement?.pgKind == PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveDecoder(postegre, input)
            }

            elementDescriptor.kind == StructureKind.CLASS -> {
                val length = input.readInt()
                check(length >= 0) { "Unexpected null composite element" }
                PostgresCompositeDecoder(postegre, elementDescriptor, input)
            }

            else -> this
        }

        return decoder.decodeSerializableValue(deserializer, previousValue)
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class PostgresMultiRangeDecoder(
    val postegre: PostgresFormat,
    val input: PgByteArrayInput,
) : AbstractDecoder(), Decoder, CompositeDecoder {
    private val size = input.readInt()

    override val serializersModule: SerializersModule = postegre.serializersModule

    override fun decodeSequentially(): Boolean = true

    override fun decodeInt(): Int {
        return input.readInt()
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        return when ((descriptor as? PgSerialDescriptor)?.pgKind) {
            PgTypeKind.RANGE -> {
                PostgresRangeDecoder(postegre, input)
            }

            else -> error("not support decode ${descriptor.serialName} in multi-range decoder")
        }
    }

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        TODO("Not yet implemented")
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class PostgresRangeDecoder(
    val postegre: PostgresFormat,
    val input: PgByteArrayInput,
) : AbstractDecoder(), Decoder, CompositeDecoder {
    private val size = input.readInt()
    private val endOffset = input.offset + size

    override val serializersModule: SerializersModule = postegre.serializersModule

    override fun decodeByte(): Byte {
        return input.readByte()
    }

    override fun decodeNotNullMark(): Boolean {
        return input.offset < endOffset
    }

    override fun decodeSequentially(): Boolean = true

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        TODO("Not yet implemented")
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        return when ((descriptor as? PgSerialDescriptor)?.pgKind) {
            PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveDecoder(postegre, input)
            }

            else -> error("not support ${descriptor.serialName} in range decoder")
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
internal class PostgresArrayDecoder(
    val postgres: PostgresFormat,
    val input: PgByteArrayInput,
) : AbstractDecoder(), Decoder, CompositeDecoder {
    private val size = input.readInt()

    private val remainingBeforeArray = input.remaining
    private val ndm = input.readInt()
    private val hasNull = input.readInt() != 0
    private val elementOid = input.readInt()

    private val dimensionLengthArray = IntArray(ndm)
    private val lowerBoundArray = IntArray(ndm)

    init {
        repeat(ndm) { i ->
            dimensionLengthArray[i] = input.readInt()
            lowerBoundArray[i] = input.readInt()
        }
    }

    override val serializersModule: SerializersModule = postgres.serializersModule

    override fun decodeSequentially(): Boolean = true

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        TODO("Not yet implemented")
    }

    override fun decodeCollectionSize(descriptor: SerialDescriptor): Int {
        if (ndm == 0) return 0
        return dimensionLengthArray.fold(1) { acc, i -> acc * i }
    }

    override fun <T> decodeSerializableElement(
        descriptor: SerialDescriptor,
        index: Int,
        deserializer: DeserializationStrategy<T>,
        previousValue: T?
    ): T {
        val elementDescriptor = descriptor.getElementDescriptor(index)
        if (hasNull) {
            check(elementDescriptor.isNullable) {
                "source data has null element but $elementDescriptor is not nullable."
            }
        }

        val pgElement = elementDescriptor.asPgDescriptor()
        check(pgElement != null && elementOid == pgElement.oid) {
            "required oid is $elementOid. ${elementDescriptor.serialName}"
        }

        val decoder = when (pgElement.pgKind) {
            PgTypeKind.PRIMITIVE -> {
                PostgresPrimitiveDecoder(postgres, input)
            }

            else -> this
        }

        return decoder.decodeSerializableValue(deserializer, previousValue)
    }

    fun <T> decodePgArray(
        deserializer: KSerializer<T>,
    ): PgArray<T> {
        val values = decodeSerializableValue(
            ListSerializer(deserializer),
        )

        val consumed = remainingBeforeArray - input.remaining
        check(consumed == size) {
            "Array size mismatch: expected $size bytes, consumed $consumed"
        }

        return PgArray(
            values = values,
            lengths = dimensionLengthArray.toList(),
            lowerBounds = lowerBoundArray.toList(),
        )
    }
}

@OptIn(ExperimentalSerializationApi::class)
private class PostgresPrimitiveDecoder(
    postegre: PostgresFormat,
    private val input: PgByteArrayInput,
) : AbstractDecoder(), PgDecoder, PgCompositeDecoder {
    override val serializersModule: SerializersModule = postegre.serializersModule

    private val size = input.readInt()

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        TODO("Not yet implemented")
    }

    override fun decodeByteArrayElement(descriptor: SerialDescriptor, index: Int): ByteArray =
        decodeByteArray()

    override fun decodeByteArray(): ByteArray {
        return input.readByteArray(size)
    }

    override fun decodeChar(): Char {
        return input.readUtf8CodePoint().toChar()
    }

    override fun decodeBoolean(): Boolean {
        return input.readByte() == 1.toByte()
    }

    override fun decodeLong(): Long {
        return input.readLong()
    }

    override fun decodeByte(): Byte {
        return input.readByte()
    }

    override fun decodeInt(): Int {
        return input.readInt()
    }

    override fun decodeShort(): Short {
        return input.readShort()
    }

    override fun decodeString(): String {
        return input.readString(size)
    }

    override fun decodeFloat(): Float {
        return input.readFloat()
    }

    override fun decodeDouble(): Double {
        return input.readDouble()
    }

    override fun decodeNotNullMark(): Boolean {
        return size != -1
    }
}
