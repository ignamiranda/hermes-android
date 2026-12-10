package io.github.ignamiranda.hermesandroid.auth

/**
 * One JavaScript string literal, escaped so it cannot close the `<script>` element it is written
 * into or break out of the expression around it.
 *
 * Shared by the two places the shell hands a string to JavaScript: the sessionStorage write in
 * [SessionCredential] and the small JSON bodies of [NativeSignIn]. A token is base64url in
 * practice, but nothing here relies on that.
 */
internal object JsLiteral {

    fun string(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '<' -> append("\\u003c")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> if (ch < ' ' || ch.isISOControl()) {
                    append("\\u%04x".format(ch.code))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }
}
