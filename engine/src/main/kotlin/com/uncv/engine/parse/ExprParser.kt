package com.uncv.engine.parse

import com.uncv.engine.lexer.Token
import com.uncv.engine.lexer.TokenKind

/**
 * Precedence-climbing parser for C++ expressions over a token range [from, to).
 * It models the operators that matter for network-condition analysis (`!`, `&&`, `||`, comparisons, calls,
 * member access, qualified names); everything else degrades to [OpaqueExpr] instead of failing.
 */
class ExprParser private constructor(private val t: List<Token>, private var pos: Int, private val to: Int) {

    companion object {
        private val BINARY_PRECEDENCE = mapOf(
            "||" to 1, "or" to 1,
            "&&" to 2, "and" to 2,
            "|" to 3, "^" to 4, "&" to 5,
            "==" to 6, "!=" to 6,
            "<" to 7, "<=" to 7, ">" to 7, ">=" to 7, "<=>" to 7,
            "<<" to 8, ">>" to 8,
            "+" to 9, "-" to 9,
            "*" to 10, "/" to 10, "%" to 10,
        )
        private val CAST_KEYWORDS = setOf("static_cast", "const_cast", "reinterpret_cast", "dynamic_cast")

        /** Parses the whole range; returns null when the range is empty. Trailing garbage yields an [OpaqueExpr]. */
        fun parse(tokens: List<Token>, from: Int, to: Int): Expr? {
            if (from >= to) return null
            val p = ExprParser(tokens, from, to)
            val e = try { p.parseBinary(0) } catch (_: ParseFailure) { null }
            if (e == null || p.pos != to) return OpaqueExpr(tokens[from].start, tokens[to - 1].end)
            return e
        }
    }

    private class ParseFailure : RuntimeException(null, null, false, false)

    private fun peek(): Token? = if (pos < to) t[pos] else null
    private fun fail(): Nothing = throw ParseFailure()

    private fun binaryOp(tok: Token?): String? {
        tok ?: return null
        if (tok.kind == TokenKind.PUNCT && tok.text in BINARY_PRECEDENCE) return tok.text
        if (tok.kind == TokenKind.IDENT && (tok.text == "and" || tok.text == "or")) return tok.text
        return null
    }

    private fun parseBinary(minPrec: Int): Expr {
        var left = parseUnary()
        while (true) {
            val tok = peek()
            if (tok != null && tok.kind == TokenKind.PUNCT && (tok.text == "?" || tok.text == "=" || tok.text.endsWith("=") && tok.text !in BINARY_PRECEDENCE)) {
                // Ternary or assignment: swallow the rest as opaque.
                val start = left.start
                pos = to
                return OpaqueExpr(start, t[to - 1].end)
            }
            val op = binaryOp(tok) ?: return left
            val prec = BINARY_PRECEDENCE.getValue(op)
            if (prec < minPrec) return left
            pos++
            val right = parseBinary(prec + 1)
            val norm = when (op) { "and" -> "&&"; "or" -> "||"; else -> op }
            left = BinaryExpr(norm, left, right, left.start, right.end)
        }
    }

    private fun parseUnary(): Expr {
        val tok = peek() ?: fail()
        if ((tok.kind == TokenKind.PUNCT && tok.text == "!") || tok.isIdent("not")) {
            pos++
            val operand = parseUnary()
            return NotExpr(operand, tok.start, operand.end)
        }
        if (tok.kind == TokenKind.PUNCT && tok.text in setOf("-", "+", "~", "*", "&", "++", "--")) {
            pos++
            val operand = parseUnary()
            return OpaqueExpr(tok.start, operand.end)
        }
        if (tok.isPunct("(")) {
            val close = findClose(pos, "(", ")") ?: fail()
            val inner = parse(t, pos + 1, close)
            pos = close + 1
            // C-style cast `(bool)Expr`: the operand follows immediately.
            val next = peek()
            if (inner is NameExpr && next != null && (next.kind == TokenKind.IDENT || next.isPunct("(") || next.isPunct("!"))) {
                return parseUnary()
            }
            return parsePostfix(inner ?: OpaqueExpr(tok.start, t[close].end))
        }
        return parsePostfix(parsePrimary())
    }

    private fun parsePrimary(): Expr {
        val tok = peek() ?: fail()
        when (tok.kind) {
            TokenKind.NUMBER, TokenKind.STRING, TokenKind.CHAR -> { pos++; return LiteralExpr(tok.text, tok.start, tok.end) }
            TokenKind.IDENT -> {
                if (tok.text == "true" || tok.text == "false" || tok.text == "nullptr") { pos++; return LiteralExpr(tok.text, tok.start, tok.end) }
                if (tok.text in CAST_KEYWORDS || tok.text == "Cast" || tok.text == "CastChecked") {
                    // static_cast<T>(x) / Cast<T>(x): result is the operand for our purposes when T is bool-like; keep the call shape.
                    pos++
                    if (peek()?.isPunct("<") == true) skipTemplateArgs() ?: fail()
                    if (peek()?.isPunct("(") != true) fail()
                    val close = findClose(pos, "(", ")") ?: fail()
                    val inner = parse(t, pos + 1, close) ?: OpaqueExpr(tok.start, t[close].end)
                    pos = close + 1
                    return if (tok.text in CAST_KEYWORDS) inner else CallExpr(NameExpr(listOf(tok.text), tok.start, tok.end), listOf(inner), tok.start, t[close].end)
                }
                return parseQualifiedName()
            }
            TokenKind.PUNCT -> {
                if (tok.isPunct("::")) return parseQualifiedName()
                fail()
            }
        }
    }

    private fun parseQualifiedName(): Expr {
        val parts = ArrayList<String>()
        val start = peek()!!.start
        var end = start
        if (peek()?.isPunct("::") == true) { end = t[pos].end; pos++ }
        while (true) {
            val tok = peek() ?: break
            if (tok.kind != TokenKind.IDENT) fail()
            parts += tok.text
            end = tok.end
            pos++
            // Template arguments directly after a name: Foo<T>::Bar or Foo<T>(x)
            if (peek()?.isPunct("<") == true) {
                val save = pos
                val after = skipTemplateArgs()
                val n = peek()
                if (after != null && n != null && (n.isPunct("::") || n.isPunct("("))) {
                    end = t[pos - 1].end
                } else {
                    pos = save
                }
            }
            if (peek()?.isPunct("::") == true && pos + 1 < to && t[pos + 1].kind == TokenKind.IDENT) {
                pos++
                continue
            }
            break
        }
        if (parts.isEmpty()) fail()
        return NameExpr(parts, start, end)
    }

    private fun parsePostfix(base: Expr): Expr {
        var e = base
        while (true) {
            val tok = peek() ?: return e
            when {
                tok.isPunct("(") -> {
                    val close = findClose(pos, "(", ")") ?: fail()
                    val args = splitArgs(pos + 1, close).map { (a, b) -> parse(t, a, b) ?: OpaqueExpr(t[a].start, t[b - 1].end) }
                    e = CallExpr(e, args, e.start, t[close].end)
                    pos = close + 1
                }
                tok.isPunct("->") || tok.isPunct(".") -> {
                    val name = t.getOrNull(pos + 1)
                    if (name == null || pos + 1 >= to || name.kind != TokenKind.IDENT) fail()
                    pos += 2
                    // Member template call: Foo->Bar<T>(x)
                    if (peek()?.isPunct("<") == true) {
                        val save = pos
                        if (skipTemplateArgs() == null || peek()?.isPunct("(") != true) pos = save
                    }
                    e = MemberExpr(e, name.text, e.start, name.end)
                }
                tok.isPunct("[") -> {
                    val close = findClose(pos, "[", "]") ?: fail()
                    e = OpaqueExpr(e.start, t[close].end)
                    pos = close + 1
                }
                tok.isPunct("++") || tok.isPunct("--") -> { pos++; e = OpaqueExpr(e.start, tok.end) }
                else -> return e
            }
        }
    }

    /** Skips `<...>` starting at pos; returns the new pos or null if the angle brackets do not close sensibly. */
    private fun skipTemplateArgs(): Int? {
        var depth = 0
        var i = pos
        while (i < to) {
            val tok = t[i]
            when {
                tok.isPunct("<") -> depth++
                tok.isPunct(">") -> { depth--; if (depth == 0) { pos = i + 1; return pos } }
                tok.isPunct(">>") -> { depth -= 2; if (depth <= 0) { pos = i + 1; return pos } }
                tok.isPunct("(") -> { i = findClose(i, "(", ")") ?: return null }
                tok.isPunct("&&") || tok.isPunct("||") || tok.isPunct(";") || tok.isPunct("{") -> return null
            }
            i++
        }
        return null
    }

    private fun findClose(open: Int, o: String, c: String): Int? {
        var depth = 0
        var i = open
        while (i < to) {
            val tok = t[i]
            if (tok.kind == TokenKind.PUNCT) {
                if (tok.text == o) depth++
                else if (tok.text == c) { depth--; if (depth == 0) return i }
            }
            i++
        }
        return null
    }

    private fun splitArgs(from: Int, to: Int): List<Pair<Int, Int>> {
        if (from >= to) return emptyList()
        val result = ArrayList<Pair<Int, Int>>()
        var depth = 0
        var argStart = from
        for (i in from until to) {
            val tok = t[i]
            if (tok.kind != TokenKind.PUNCT) continue
            when (tok.text) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
                "," -> if (depth == 0) { result += argStart to i; argStart = i + 1 }
            }
        }
        result += argStart to to
        return result.filter { it.first < it.second }
    }
}
