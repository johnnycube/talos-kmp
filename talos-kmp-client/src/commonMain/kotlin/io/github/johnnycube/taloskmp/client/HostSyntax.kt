package io.github.johnnycube.taloskmp.client

// Which texts a TalosEndpoint takes as its host. Text rules alone: no lookup, and no parser of the platform, which reads
// more than is an address (Java takes "10.1" for 10.0.0.1). HostSyntaxTest holds them to OkHttp, which dials the host.

private const val MAX_NAME_LENGTH = 253
private const val MAX_LABEL_LENGTH = 63
private const val IPV6_GROUPS = 8
private const val IPV4_PARTS = 4
private val DIGITS = '0'..'9'
private val HEX_DIGITS = (DIGITS + ('a'..'f') + ('A'..'F')).toSet()
private val LABEL_CHARACTERS = (DIGITS + ('a'..'z') + ('A'..'Z') + listOf('-', '_')).toSet()

/** Whether [text] is an IPv6 address (it has a `:`), an IPv4 address or a name. */
internal fun isHost(text: String): Boolean = if (':' in text) isIpv6(text) else isIpv4(text) || isName(text)

/**
 * A name of labels with 1 to 63 characters each, 253 in all. One dot may follow the last label: that is how DNS writes a
 * name that gets no search domain, and both talosctl and OkHttp look it up as written. It counts as a character, as in OkHttp.
 *
 * Not a name is one whose labels are all numbers, decimal or `0x` and hex. The system's resolver reads up to four of them as
 * an IPv4 address in an old notation, and not each the same one: `10.1` is 10.0.0.1, `010.0.0.1` is 10.0.0.1 in Java and
 * 8.0.0.1 in C, `0x7f.1` is 127.0.0.1 in C. The other ones, such as `10.0.0.256`, are a mistyped address.
 */
private fun isName(text: String): Boolean {
    if (text.length > MAX_NAME_LENGTH) return false
    val labels = text.removeSuffix(".").split('.')
    return labels.all { label -> label.length in 1..MAX_LABEL_LENGTH && label.all { it in LABEL_CHARACTERS } } && !labels.all(::isNumber)
}

private fun isNumber(label: String): Boolean {
    if (label.all { it in DIGITS }) return true
    return label.length > 2 && label.startsWith("0x", ignoreCase = true) && label.drop(2).all { it in HEX_DIGITS }
}

/** Four parts from 0 to 255, without a leading zero, which some readers take for octal. */
private fun isIpv4(text: String): Boolean {
    val parts = text.split('.')
    return parts.size == IPV4_PARTS &&
        parts.all { part -> part.length in 1..3 && part.all { it in DIGITS } && part.toInt() <= 255 && (part == "0" || part[0] != '0') }
}

/**
 * Eight groups of 1 to 4 hex digits, or fewer with one `::` in place of at least one group. An IPv4 address may stand for the
 * last two groups. No brackets and no zone.
 */
private fun isIpv6(text: String): Boolean {
    val halves = text.split("::")
    if (halves.size > 2) return false
    var groups = 0
    halves.forEachIndexed { half, part ->
        if (part.isEmpty()) return@forEachIndexed
        val pieces = part.split(':')
        pieces.forEachIndexed { index, piece ->
            val last = half == halves.lastIndex && index == pieces.lastIndex
            groups += when {
                piece.length in 1..4 && piece.all { it in HEX_DIGITS } -> 1
                last && isIpv4(piece) -> 2
                else -> return false
            }
        }
    }
    return if (halves.size == 2) groups < IPV6_GROUPS else groups == IPV6_GROUPS
}
