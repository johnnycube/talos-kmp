package io.github.johnnycube.taloskmp.client

/**
 * The code of a Kotlin source as [LiveWriteSourceTest] scans it: a rule that matches a name must see every use of the
 * name, and nothing that only talks about it. The same as in poctos and pock8s.
 *
 * - Comments go, nested block comments included, so a KDoc that names a call is not one. A block comment leaves a
 *   space and the line breaks it held: the compiler reads `expect/* c */class` as two words, and so must the scan.
 * - A string literal becomes `""`, but the code of its templates stays: `"${client.reboot(node)}"` and `"$writes"` run
 *   code, and the scan sees `client.reboot(node)` and `writes` beside the empty literal.
 * - Backticks go: ``client.`reboot`(node)`` is `client.reboot(node)` to the compiler, so it is to the scan as well.
 * - A character literal becomes `' '`, so `'"'` opens no string.
 *
 * Line breaks outside strings stay where they were, a block comment's included, so a rule may still work line by line
 * (imports) and a line keeps its number.
 */
internal object KotlinSource {
    fun code(source: String): String = Lexer(source).run { code(inTemplate = false) }

    private class Lexer(private val text: String) {
        private var at = 0
        private val out = StringBuilder()

        fun run(block: Lexer.() -> Unit): String {
            block()
            return out.toString()
        }

        /** Code up to the end, or up to the brace that closes a `${…}` template when [inTemplate]. */
        fun code(inTemplate: Boolean) {
            var depth = 0
            while (at < text.length) {
                when {
                    text.startsWith("//", at) -> skipLineComment()
                    text.startsWith("/*", at) -> skipBlockComment()
                    text.startsWith("\"\"\"", at) -> string(raw = true)
                    text[at] == '"' -> string(raw = false)
                    text[at] == '\'' -> character()
                    text[at] == '`' -> backticked()
                    text[at] == '{' -> {
                        depth++
                        out.append(text[at++])
                    }
                    text[at] == '}' -> {
                        if (inTemplate && depth == 0) {
                            at++
                            return
                        }
                        depth--
                        out.append(text[at++])
                    }
                    else -> out.append(text[at++])
                }
            }
        }

        private fun skipLineComment() {
            while (at < text.length && text[at] != '\n') at++
        }

        /** A space for the comment, then each line break it held: it parts the words around it, as for the compiler. */
        private fun skipBlockComment() {
            var depth = 0
            var breaks = 0
            out.append(' ')
            while (at < text.length) {
                when {
                    text.startsWith("/*", at) -> {
                        depth++
                        at += 2
                    }
                    text.startsWith("*/", at) -> {
                        depth--
                        at += 2
                        if (depth == 0) break
                    }
                    else -> if (text[at++] == '\n') breaks++
                }
            }
            repeat(breaks) { out.append('\n') }
        }

        /** `""`, then the code of each template, each set apart by spaces. */
        private fun string(raw: Boolean) {
            at += if (raw) 3 else 1
            out.append("\"\"")
            while (at < text.length) {
                val char = text[at]
                when {
                    raw && text.startsWith("\"\"\"", at) -> {
                        // A raw string ends at the last quote of its closing run: `""""` is a quote and the end.
                        while (text.startsWith("\"\"\"\"", at)) at++
                        at += 3
                        return
                    }
                    !raw && char == '"' -> {
                        at++
                        return
                    }
                    !raw && char == '\n' -> return
                    !raw && char == '\\' -> at += 2
                    text.startsWith("\${", at) -> {
                        at += 2
                        out.append(' ')
                        code(inTemplate = true)
                        out.append(' ')
                    }
                    char == '$' && at + 1 < text.length && (text[at + 1] == '`' || text[at + 1].isIdentifierStart()) -> {
                        at++
                        out.append(' ')
                        if (text[at] ==
                            '`'
                        ) {
                            backticked()
                        } else {
                            while (at < text.length && text[at].isIdentifierPart()) out.append(text[at++])
                        }
                        out.append(' ')
                    }
                    else -> at++
                }
            }
        }

        private fun character() {
            at++
            while (at < text.length && text[at] != '\'' && text[at] != '\n') at += if (text[at] == '\\') 2 else 1
            if (at < text.length && text[at] == '\'') at++
            out.append("' '")
        }

        private fun backticked() {
            at++
            val start = at
            while (at < text.length && text[at] != '`' && text[at] != '\n') at++
            val name = text.substring(start, at)
            if (at < text.length && text[at] == '`') at++
            out.append(name)
        }

        private fun Char.isIdentifierStart() = this == '_' || isLetter()

        private fun Char.isIdentifierPart() = this == '_' || isLetterOrDigit()
    }
}
