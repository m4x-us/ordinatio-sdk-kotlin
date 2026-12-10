package ai.ordinatio.sdk

/**
 * A property of a change (PATCH) body that can be left out, cleared, or set.
 *
 * The API tells these apart: leaving a key out keeps the stored value, sending `null` clears it, sending a value sets it.
 * A plain Kotlin nullable cannot say all three, so changes use `Field` for every property the contract marks as clearable.
 */
public sealed class Field<out T> {
    /** The key is left out of the request. The stored value stays as it is. */
    public data object Absent : Field<Nothing>()

    /** The key is sent as `null`. The stored value is cleared. */
    public data object Null : Field<Nothing>()

    /** The key is sent with this value. */
    public data class Value<out T>(public val value: T) : Field<T>()

    public companion object {
        /** `Value(v)` for a value and `Null` for null. Use `Absent` to leave the key out. */
        public fun <T : Any> of(value: T?): Field<T> = if (value == null) Null else Value(value)
    }
}
