package io.github.johnnycube.taloskmp.writes

/**
 * Marks an implementation of [TalosWriter] outside this library. The writer may get a member in a minor release, so a
 * class of its own that implements it may stop compiling with any release. Who opts in accepts that.
 *
 * Tests do not need it: the writer of `FakeTalosClient` in talos-kmp-testing asks the check and records what it sent.
 *
 * Kotlin asks for this opt-in. Java, `java.lang.reflect.Proxy` and mocking libraries do not see it; the same holds for
 * them.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Only talos-kmp implements this interface: it may get members in a minor release. " +
        "For tests, take the writer of FakeTalosClient of talos-kmp-testing.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
@MustBeDocumented
public annotation class TalosWriterImplementation
