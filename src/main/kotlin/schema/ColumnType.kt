package schema

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import kotlin.reflect.KClass
import kotlin.uuid.Uuid

enum class ColumnType(val jvmType: KClass<*>) {
    INT(Int::class),
    LONG(Long::class),
    STRING(String::class),
    BOOLEAN(Boolean::class),
    BYTE(Byte::class),
    SHORT(Short::class),
    FLOAT(Float::class),
    DOUBLE(Double::class),
    LOCAL_DATE(LocalDate::class),
    LOCAL_DATE_TIME(LocalDateTime::class),
    INSTANT(Instant::class),
    UUID(Uuid::class),
    BYTES(ByteArray::class),
    ;

    fun accepts(value: Any): Boolean = jvmType.isInstance(value)
}
