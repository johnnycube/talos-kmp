package io.github.johnnycube.taloskmp.client

import platform.Foundation.NSString
import platform.Foundation.precomposedStringWithCanonicalMapping

internal actual fun isNfc(text: String): Boolean {
    // A Kotlin string is an NSString there, which the compiler knows only of an object of any type.
    val string: Any = text
    return (string as NSString).precomposedStringWithCanonicalMapping == text
}
