package kio.postgres.types

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SealedSerializationApi
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor

internal enum class PgTypeKind {
    PRIMITIVE,
    ARRAY,
    RANGE,
    MULTI_RANGE,
}

@OptIn(ExperimentalSerializationApi::class, SealedSerializationApi::class)
internal class PgSerialDescriptor(
    private val delegate: SerialDescriptor,
    val oid: Int,
    val arrayOid: Int,
    val pgKind: PgTypeKind,
    val isBinary: Boolean = true,
) : SerialDescriptor by delegate {

    companion object {
        private val registry = HashMap<String, PgSerialDescriptor>(64)

        internal fun register(descriptor: PgSerialDescriptor): PgSerialDescriptor {
            registry[descriptor.serialName] = descriptor
            return descriptor
        }

        internal fun findByName(serialName: String): PgSerialDescriptor? = registry[serialName]
    }
}

internal fun pgPrimitiveDescriptor(
    serialName: String,
    oid: Int,
    arrayOid: Int,
    isBinary: Boolean = true,
): PgSerialDescriptor = PgSerialDescriptor.register(
    PgSerialDescriptor(
        delegate = buildClassSerialDescriptor(serialName) {},
        oid = oid,
        arrayOid = arrayOid,
        pgKind = PgTypeKind.PRIMITIVE,
        isBinary = isBinary,
    )
)

internal fun pgRangeDescriptor(
    serialName: String,
    oid: Int,
    arrayOid: Int,
    elementDescriptor: SerialDescriptor,
    isBinary: Boolean = true,
): PgSerialDescriptor = PgSerialDescriptor.register(
    PgSerialDescriptor(
        delegate = buildClassSerialDescriptor(serialName) {
            element("lower", elementDescriptor)
            element("upper", elementDescriptor)
        },
        oid = oid,
        arrayOid = arrayOid,
        pgKind = PgTypeKind.RANGE,
        isBinary = isBinary,
    )
)

internal fun pgMultiRangeDescriptor(
    serialName: String,
    oid: Int,
    arrayOid: Int,
    isBinary: Boolean = true,
): PgSerialDescriptor = PgSerialDescriptor.register(
    PgSerialDescriptor(
        delegate = buildClassSerialDescriptor(serialName) {},
        oid = oid,
        arrayOid = arrayOid,
        pgKind = PgTypeKind.MULTI_RANGE,
        isBinary = isBinary,
    )
)

internal fun SerialDescriptor.asPgDescriptor(): PgSerialDescriptor? {
    if (this is PgSerialDescriptor) return this
    if (isNullable) {
        return PgSerialDescriptor.findByName(serialName.removeSuffix("?"))
    }
    return null
}
