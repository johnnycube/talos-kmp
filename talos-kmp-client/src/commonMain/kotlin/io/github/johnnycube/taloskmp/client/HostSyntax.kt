package io.github.johnnycube.taloskmp.client

// Which texts a TalosEndpoint takes as its host. Text rules alone: no lookup, and no parser of the platform, which reads
// more than is an address (Java takes "10.1" for 10.0.0.1). HostSyntaxTest holds them to OkHttp, which dials the host.

private const val MAX_NAME_LENGTH = 253
private const val MAX_LABEL_LENGTH = 63
private const val IPV6_GROUPS = 8
private const val IPV4_PARTS = 4
private const val PUNYCODE_PREFIX = "xn--"
private const val BASE = 36
private const val MAX_THRESHOLD = 26
private const val FIRST_BIAS = 72
private const val FIRST_CODE_POINT = 0x80L
private const val LAST_CODE_POINT = 0x10ffffL
private val SURROGATES = 0xd800L..0xdfffL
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
    return labels.all { label -> label.length in 1..MAX_LABEL_LENGTH && label.all { it in LABEL_CHARACTERS } && isAsWritten(label) } &&
        !labels.all(::isNumber)
}

/**
 * Whether [label] is the one OkHttp dials. It decodes each label that starts with `xn--`, in any case, and encodes it again. So
 * `xn--127-` would be dialled as `127` and `xn--evil-` as `evil`, and one that does not decode fails the client. What stays is a
 * label that decodes to a text with at least one character outside ASCII, in Unicode's composed form (NFC).
 */
private fun isAsWritten(label: String): Boolean {
    if (!label.startsWith(PUNYCODE_PREFIX, ignoreCase = true)) return true
    val decoded = decodePunycode(label.drop(PUNYCODE_PREFIX.length).lowercase())
    return decoded != null && isNfc(decoded)
}

/** [text] decoded as RFC 3492 says (6.2), or null when it is malformed, or is not what encoding the result would give. */
private fun decodePunycode(text: String): String? {
    val delimiter = text.lastIndexOf('-')
    // An empty part before the delimiter, or nothing after it: it would be encoded without the delimiter.
    if (delimiter == 0 || delimiter == text.lastIndex) return null
    val codePoints = text.take(maxOf(delimiter, 0)).map { it.code }.toMutableList()
    if (codePoints.any { it == '_'.code }) return null
    var position = delimiter + 1
    var n = FIRST_CODE_POINT
    var i = 0L
    var bias = FIRST_BIAS
    while (position < text.length) {
        val before = i
        var weight = 1L
        var k = BASE
        while (true) {
            val digit = text.getOrNull(position++)?.let(::punycodeDigit) ?: return null
            i += digit * weight
            val threshold = (k - bias).coerceIn(1, MAX_THRESHOLD)
            if (digit < threshold) break
            weight *= BASE - threshold
            // Further than any code point; stopping here keeps both sums within a Long.
            if (i > Int.MAX_VALUE || weight > Int.MAX_VALUE) return null
            k += BASE
        }
        val size = codePoints.size + 1
        bias = adaptedBias(i - before, size, first = before == 0L)
        val next = n + i / size
        if (next > LAST_CODE_POINT || next in SURROGATES) return null
        n = next
        i %= size
        codePoints.add(i.toInt(), n.toInt())
        i++
    }
    return buildString { codePoints.forEach(::appendUtf16) }
}

private fun punycodeDigit(character: Char): Int? = when (character) {
    in 'a'..'z' -> character - 'a'
    in DIGITS -> character - '0' + 26
    else -> null
}

private fun adaptedBias(change: Long, size: Int, first: Boolean): Int {
    var delta = change / (if (first) 700 else 2)
    delta += delta / size
    var k = 0
    while (delta > (BASE - 1) * MAX_THRESHOLD / 2) {
        delta /= BASE - 1
        k += BASE
    }
    return k + (BASE * delta / (delta + 38)).toInt()
}

private fun StringBuilder.appendUtf16(codePoint: Int) {
    if (codePoint < 0x10000) {
        append(codePoint.toChar())
    } else {
        append((0xd800 + ((codePoint - 0x10000) shr 10)).toChar())
        append((0xdc00 + ((codePoint - 0x10000) and 0x3ff)).toChar())
    }
}

/**
 * Whether [text] is in Unicode's composed form: OkHttp refuses a name whose decoded labels are not. The tables are the platform's,
 * the same that OkHttp asks; nothing else here is.
 */
internal expect fun isNfc(text: String): Boolean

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
