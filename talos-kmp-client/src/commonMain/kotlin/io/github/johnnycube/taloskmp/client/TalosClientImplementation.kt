package io.github.johnnycube.taloskmp.client

/**
 * Marks an implementation of [TalosClient] or [TalosWriterProvider] outside this library. Both may get members in a minor
 * release, so a class of its own that implements one, also by delegation with `by`, may stop compiling with any
 * release, and one already compiled may fail when the new member is called. Who opts in accepts that.
 *
 * Tests do not need it: `FakeTalosClient` of talos-kmp-testing is open, and a new member has an implementation there.
 *
 * Kotlin asks for this opt-in. Java, `java.lang.reflect.Proxy` and mocking libraries do not see it; the same holds for
 * them.
 */
@RequiresOptIn(
    level = RequiresOptIn.Level.ERROR,
    message = "Only talos-kmp implements this interface: it may get members in a minor release. " +
        "For tests, extend FakeTalosClient of talos-kmp-testing.",
)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS)
@MustBeDocumented
public annotation class TalosClientImplementation
