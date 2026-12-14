package com.uncv.engine.lexer

enum class TokenKind { IDENT, NUMBER, STRING, CHAR, PUNCT }

/** A C++ token. [start]/[end] are document offsets (end exclusive). */
class Token(val kind: TokenKind, val text: String, val start: Int, val end: Int) {
    fun isIdent(s: String) = kind == TokenKind.IDENT && text == s
    fun isPunct(s: String) = kind == TokenKind.PUNCT && text == s
    override fun toString() = "$kind($text)@$start"
}

/** A preprocessor directive line (with continuations), e.g. `#if UE_SERVER`. */
class Directive(val keyword: String, val text: String, val start: Int, val end: Int)

class LexResult(val tokens: List<Token>, val directives: List<Directive>)

/**
 * Hand-written C++ lexer. Handles comments, string/char literals (including prefixes and raw strings),
 * numbers with digit separators and preprocessor directives.
 *
 * Preprocessor conditionals are resolved with a fixed policy so that brace structure stays balanced:
 * only the first branch of `#if/#elif/#else` chains is kept, except `#if 0` whose first branch is dropped.
 * Tokens from dropped branches are not emitted.
 */
object CppLexer {
    private val PUNCT3 = arrayOf("<<=", ">>=", "...", "->*", "<=>")
    private val PUNCT2 = arrayOf(
        "::", "->", "&&", "||", "==", "!=", "<=", ">=", "<<", ">>", "++", "--",
        "+=", "-=", "*=", "/=", "%=", "&=", "|=", "^=", ".*", "##",
    )
    private val STRING_PREFIXES = setOf("L", "u", "U", "u8", "R", "LR", "uR", "UR", "u8R")
    private val CHAR_PREFIXES = setOf("L", "u", "U", "u8")

    private class CondFrame(val parentActive: Boolean, var branchTaken: Boolean, var active: Boolean)

    fun tokenize(text: CharSequence): LexResult {
        val tokens = ArrayList<Token>(text.length / 5)
        val directives = ArrayList<Directive>()
        val conds = ArrayList<CondFrame>()
        var active = true
        val n = text.length
        var i = 0
        var atLineStart = true

        while (i < n) {
            val c = text[i]
            if (c == '\n') { atLineStart = true; i++; continue }
            if (c == ' ' || c == '\t' || c == '\r' || c == '\u000C' || c == '\u000B') { i++; continue }
            if (c == '\\' && i + 1 < n && (text[i + 1] == '\n' || text[i + 1] == '\r')) { i += 2; continue }

            if (c == '/' && i + 1 < n && text[i + 1] == '/') {
                i = skipLineComment(text, i)
                continue
            }
            if (c == '/' && i + 1 < n && text[i + 1] == '*') {
                val close = indexOf(text, "*/", i + 2)
                i = if (close < 0) n else close + 2
                continue
            }

            if (c == '#' && atLineStart) {
                val end = directiveEnd(text, i)
                val raw = text.subSequence(i, end).toString()
                val body = stripComments(raw.substring(1)).replace("\\\n", " ").replace("\\\r\n", " ").trim()
                val keyword = body.takeWhile { it.isLetter() }
                val rest = body.substring(keyword.length).trim()
                directives += Directive(keyword, body, i, end)
                when (keyword) {
                    "if", "ifdef", "ifndef" -> {
                        val isZero = keyword == "if" && rest == "0"
                        val frame = CondFrame(active, branchTaken = !isZero, active = active && !isZero)
                        conds += frame
                        active = frame.active
                    }
                    "elif", "elifdef", "elifndef", "else" -> {
                        val frame = conds.lastOrNull()
                        if (frame != null) {
                            frame.active = frame.parentActive && !frame.branchTaken
                            frame.branchTaken = true
                            active = frame.active
                        }
                    }
                    "endif" -> {
                        val frame = conds.removeLastOrNull()
                        if (frame != null) active = frame.parentActive
                    }
                }
                i = end
                atLineStart = true
                continue
            }
            atLineStart = false

            val start = i
            if (isIdentStart(c)) {
                while (i < n && isIdentPart(text[i])) i++
                val word = text.subSequence(start, i).toString()
                if (i < n && text[i] == '"' && word in STRING_PREFIXES) {
                    i = if (word.endsWith("R")) skipRawString(text, i) else skipQuoted(text, i, '"')
                    if (active) tokens += Token(TokenKind.STRING, text.subSequence(start, i).toString(), start, i)
                    continue
                }
                if (i < n && text[i] == '\'' && word in CHAR_PREFIXES) {
                    i = skipQuoted(text, i, '\'')
                    if (active) tokens += Token(TokenKind.CHAR, text.subSequence(start, i).toString(), start, i)
                    continue
                }
                if (active) tokens += Token(TokenKind.IDENT, word, start, i)
                continue
            }
            if (c.isDigit() || (c == '.' && i + 1 < n && text[i + 1].isDigit())) {
                i++
                while (i < n) {
                    val d = text[i]
                    if (isIdentPart(d) || d == '.') { i++; continue }
                    if (d == '\'' && i + 1 < n && isIdentPart(text[i + 1])) { i++; continue }
                    if ((d == '+' || d == '-') && (text[i - 1] == 'e' || text[i - 1] == 'E' || text[i - 1] == 'p' || text[i - 1] == 'P')) { i++; continue }
                    break
                }
                if (active) tokens += Token(TokenKind.NUMBER, text.subSequence(start, i).toString(), start, i)
                continue
            }
            if (c == '"') {
                i = skipQuoted(text, i, '"')
                if (active) tokens += Token(TokenKind.STRING, text.subSequence(start, i).toString(), start, i)
                continue
            }
            if (c == '\'') {
                i = skipQuoted(text, i, '\'')
                if (active) tokens += Token(TokenKind.CHAR, text.subSequence(start, i).toString(), start, i)
                continue
            }

            val p = matchPunct(text, i)
            i += p.length
            if (active) tokens += Token(TokenKind.PUNCT, p, start, i)
        }
        return LexResult(tokens, directives)
    }

    private fun isIdentStart(c: Char) = c == '_' || c == '$' || c.isLetter()
    private fun isIdentPart(c: Char) = c == '_' || c == '$' || c.isLetterOrDigit()

    private fun matchPunct(text: CharSequence, i: Int): String {
        for (p in PUNCT3) if (regionMatches(text, i, p)) return p
        for (p in PUNCT2) if (regionMatches(text, i, p)) return p
        return text[i].toString()
    }

    private fun regionMatches(text: CharSequence, i: Int, s: String): Boolean {
        if (i + s.length > text.length) return false
        for (k in s.indices) if (text[i + k] != s[k]) return false
        return true
    }

    private fun indexOf(text: CharSequence, s: String, from: Int): Int {
        var i = from
        while (i <= text.length - s.length) {
            if (regionMatches(text, i, s)) return i
            i++
        }
        return -1
    }

    private fun skipLineComment(text: CharSequence, from: Int): Int {
        var i = from
        while (i < text.length && text[i] != '\n') i++
        return i
    }

    /** Skips a quoted literal starting at [from] (which points at the quote). Stops at an unescaped newline. */
    private fun skipQuoted(text: CharSequence, from: Int, quote: Char): Int {
        var i = from + 1
        while (i < text.length) {
            val c = text[i]
            if (c == '\\') { i += 2; continue }
            if (c == quote) return i + 1
            if (c == '\n') return i
            i++
        }
        return text.length
    }

    /** Raw string `R"delim( ... )delim"`; [from] points at the opening quote. */
    private fun skipRawString(text: CharSequence, from: Int): Int {
        val open = indexOf(text, "(", from + 1)
        if (open < 0 || open - from - 1 > 16) return skipQuoted(text, from, '"')
        val delim = text.subSequence(from + 1, open).toString()
        val close = indexOf(text, ")$delim\"", open + 1)
        return if (close < 0) text.length else close + delim.length + 2
    }

    /** End offset (exclusive, before the newline) of a directive, honoring line continuations and block comments. */
    private fun directiveEnd(text: CharSequence, from: Int): Int {
        var i = from
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && text[i + 1] == '\n') { i += 2; continue }
            if (c == '\\' && i + 2 < text.length && text[i + 1] == '\r' && text[i + 2] == '\n') { i += 3; continue }
            if (c == '/' && i + 1 < text.length && text[i + 1] == '*') {
                val close = indexOf(text, "*/", i + 2)
                i = if (close < 0) text.length else close + 2
                continue
            }
            if (c == '/' && i + 1 < text.length && text[i + 1] == '/') return skipLineComment(text, i)
            if (c == '\n') return i
            i++
        }
        return i
    }

    private fun stripComments(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s.startsWith("//", i)) break
            if (s.startsWith("/*", i)) {
                val close = s.indexOf("*/", i + 2)
                i = if (close < 0) s.length else close + 2
                sb.append(' ')
                continue
            }
            sb.append(s[i]); i++
        }
        return sb.toString()
    }
}
