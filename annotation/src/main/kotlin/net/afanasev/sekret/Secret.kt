package net.afanasev.sekret

/**
 * Marks `data class` and `value class` properties, or the whole class, as non-printable in the
 * generated `toString()`
 */
@Target(
    AnnotationTarget.CLASS,
    AnnotationTarget.PROPERTY,
    AnnotationTarget.FIELD,
)
@Retention(AnnotationRetention.SOURCE)
annotation class Secret
