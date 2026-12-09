package io.github.johnnycube.taloskmp.writes

/**
 * Marks the calls that change a machine: [TalosWriter], and the entry of talos-kmp-client that hands one out. Opt in
 * only in the module that is meant to write, best in its build file:
 * `compilerOptions { optIn.add("io.github.johnnycube.taloskmp.writes.TalosWriteApi") }`.
 *
 * The marker is the signal for readers and a second wall, not the fence: `@Suppress("OPT_IN_USAGE_ERROR")` opens it
 * without a word. The fence is the classpath. Once talos-kmp-client depends on this artifact with `implementation`
 * (in 0.3.0, when its own writes are gone; until then it exports this artifact with `api`), a JVM or Android module
 * that does not declare talos-kmp-writes itself cannot name a writer, and no annotation in its sources changes that.
 * On Kotlin/Native the klibs of a dependency's dependencies are visible, so there only the marker stands.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "This call changes a machine.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
@MustBeDocumented
public annotation class TalosWriteApi
