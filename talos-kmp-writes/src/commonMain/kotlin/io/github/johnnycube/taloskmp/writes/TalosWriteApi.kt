package io.github.johnnycube.taloskmp.writes

/**
 * Marks the calls that change a machine: [TalosWriter] and what hands one out. A module that means to write opts in,
 * best in its build file (`optIn.add("io.github.johnnycube.taloskmp.writes.TalosWriteApi")`), so that the one place
 * that writes is visible there.
 *
 * The marker is a signal, not a fence: `@Suppress` can switch an opt-in error off. The fence is the classpath: a
 * module that does not declare `talos-kmp-writes` cannot name a [TalosWriter] at all.
 */
@RequiresOptIn(level = RequiresOptIn.Level.ERROR, message = "This call changes a machine.")
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.PROPERTY, AnnotationTarget.TYPEALIAS)
public annotation class TalosWriteApi
