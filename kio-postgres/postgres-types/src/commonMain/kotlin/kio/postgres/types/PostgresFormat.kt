package kio.postgres.types

import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.modules.SerializersModule

object PostgresFormat : BinaryFormat {
    override val serializersModule: SerializersModule = SerializersModule {
        contextual(PgBool::class, PostgresBoolSerializer)
    }

    override fun <T> encodeToByteArray(
        serializer: SerializationStrategy<T>,
        value: T
    ): ByteArray {
        val output = PgByteArrayOutput()
        val encoder = PostgresEncoder(this, output)
        encoder.encodeSerializableValue(serializer, value)
        return output.toByteArray()
    }

    override fun <T> decodeFromByteArray(
        deserializer: DeserializationStrategy<T>,
        bytes: ByteArray
    ): T {
        val input = PgByteArrayInput(bytes)
        val reader = PostgresDecoder(this, input)
        return reader.decodeSerializableValue(deserializer)
    }
}
