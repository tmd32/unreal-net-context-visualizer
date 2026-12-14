package com.uncv.engine.parse

import com.uncv.engine.lexer.CppLexer
import com.uncv.engine.lexer.Token
import com.uncv.engine.lexer.TokenKind

/**
 * Error-tolerant structural parser for C++ source and Unreal headers.
 *
 * It is not a full C++ front end (no macro expansion, no name resolution, no templates instantiation). It recognizes:
 *  - namespaces, class/struct bodies with base lists and Unreal reflection macros (UCLASS/USTRUCT/UINTERFACE),
 *  - `UFUNCTION(...)` and `UPROPERTY(...)` declarations inside class bodies,
 *  - function definitions (free, out-of-class qualified, inline in class bodies, constructors with init lists),
 *  - statements inside function bodies: blocks, if/else (incl. C++17 init-statements), loops, switch, labels,
 *    jumps (return/throw/break/continue/goto), lambdas and const local declarations.
 *
 * Unknown constructs are skipped using balanced-bracket matching, so a parse never throws.
 */
class CppStructureParser private constructor(private val t: List<Token>) {

    companion object {
        fun parse(text: CharSequence): ParsedFile = parseTokens(CppLexer.tokenize(text).tokens)

        fun parseTokens(tokens: List<Token>): ParsedFile = CppStructureParser(tokens).run()

        private val ACCESS = setOf("public", "private", "protected")
        private val BODY_MACROS = setOf(
            "GENERATED_BODY", "GENERATED_UCLASS_BODY", "GENERATED_USTRUCT_BODY",
            "GENERATED_UINTERFACE_BODY", "GENERATED_IINTERFACE_BODY",
        )
        private val REFLECTION_CLASS_MACROS = setOf("UCLASS", "USTRUCT", "UINTERFACE")
        private val FUNCTION_QUALIFIERS = setOf("const", "volatile", "override", "final", "mutable", "constexpr", "&", "&&", "noexcept", "throw")
        private val STATEMENT_KEYWORDS = setOf("if", "for", "while", "do", "switch", "return", "try")
        private val CALL_KEYWORDS = setOf(
            "if", "for", "while", "switch", "return", "sizeof", "alignof", "decltype", "catch", "static_assert", "typeid",
            "static_cast", "const_cast", "reinterpret_cast", "dynamic_cast", "noexcept", "throw", "new", "delete",
            "co_await", "co_yield", "co_return", "requires", "operator", "template", "alignas", "TEXT",
        )
        /** Lower-case UE assertion / logging macros: their arguments are still scanned for calls. */
        private val ASSERTION_MACROS = setOf(
            "check", "checkf", "checkSlow", "checkfSlow", "checkNoEntry", "checkNoReentry", "checkNoRecursion", "verify",
            "verifyf", "ensure", "ensureMsgf", "ensureAlways", "ensureAlwaysMsgf", "unimplemented",
        )
        /** Keywords that may directly precede a call expression (so `return Foo()` is a call, not a declaration). */
        private val CALL_PRECEDING_KEYWORDS = setOf("return", "else", "co_return", "co_await", "throw", "case", "do", "not", "and", "or")
        private val FUNCTION_NAME_MACROS = setOf("GET_FUNCTION_NAME_CHECKED", "GET_FUNCTION_NAME_STRING_CHECKED")
        private val UFUNCTION_BINDERS = setOf("BindUFunction", "AddUFunction", "CreateUFunction", "BindUFunctionWithArgs")
        private val MEMBER_SKIP_KEYWORDS = setOf(
            "using", "typedef", "friend", "enum", "static_assert", "template", "namespace", "class", "struct", "union",
            "operator", "return", "public", "private", "protected",
        )
        private val TYPE_SKIP_KEYWORDS = setOf(
            "const", "constexpr", "static", "mutable", "volatile", "inline", "class", "struct", "typename", "unsigned",
            "signed", "extern", "thread_local", "register", "virtual", "explicit",
        )
        /** Wrappers whose template argument is the object type a member access acts on. */
        private val POINTER_WRAPPERS = setOf("TObjectPtr", "TWeakObjectPtr", "TStrongObjectPtr", "TSharedPtr", "TSharedRef", "TWeakPtr", "TUniquePtr")
        /** Template factories whose argument names the created / cast type: `Cast<T>(...)`, `NewObject<T>(...)`. */
        private val TEMPLATE_FACTORIES = setOf(
            "Cast", "CastChecked", "ExactCast", "NewObject", "CreateDefaultSubobject", "SpawnActor", "SpawnActorDeferred",
            "FindComponentByClass", "GetComponentByClass", "NewAbilityTask",
        )
        private val NON_FUNCTION_NAMES = setOf(
            "if", "for", "while", "switch", "return", "sizeof", "alignof", "decltype", "catch", "static_assert",
            "alignas", "__declspec", "__attribute__", "noexcept", "throw", "requires",
        )
    }

    /** Matching bracket index for (), [] and {}; -1 when unmatched. */
    private val match = IntArray(t.size) { -1 }

    private val functions = ArrayList<FunctionDef>()
    private val classes = ArrayList<ClassDecl>()
    private val ufunctions = ArrayList<UFunctionDecl>()
    private val repNotifies = ArrayList<RepNotifyDecl>()
    private val methods = ArrayList<MethodDecl>()
    private val members = ArrayList<MemberVarDecl>()
    private val delegateTypes = ArrayList<String>()

    private fun run(): ParsedFile {
        computeMatches()
        parseDeclScope(0, t.size, null)
        return ParsedFile(functions, classes, ufunctions, repNotifies, methods, members, delegateTypes)
    }

    private fun computeMatches() {
        val stack = ArrayList<Int>()
        for (i in t.indices) {
            val tok = t[i]
            if (tok.kind != TokenKind.PUNCT) continue
            when (tok.text) {
                "(", "[", "{" -> stack += i
                ")", "]", "}" -> {
                    val open = when (tok.text) { ")" -> "("; "]" -> "["; else -> "{" }
                    // Recover from mismatches: pop to the nearest matching opener if one exists.
                    val k = stack.indexOfLast { t[it].text == open }
                    if (k >= 0) {
                        val o = stack[k]
                        while (stack.size > k) stack.removeAt(stack.size - 1)
                        match[o] = i
                        match[i] = o
                    }
                }
            }
        }
    }

    private fun isP(i: Int, s: String) = i in t.indices && t[i].kind == TokenKind.PUNCT && t[i].text == s
    private fun isI(i: Int, s: String) = i in t.indices && t[i].kind == TokenKind.IDENT && t[i].text == s
    private fun isIdent(i: Int) = i in t.indices && t[i].kind == TokenKind.IDENT
    private fun closeOf(i: Int, limit: Int): Int = match[i].let { if (it < 0 || it >= limit) limit - 1 else it }

    // ---------------------------------------------------------------------------------------------------------
    // Declaration scopes
    // ---------------------------------------------------------------------------------------------------------

    private class PendingMacro(val name: String, val specifiers: List<String>, val rawArgs: Map<String, String>)

    private fun parseDeclScope(from: Int, to: Int, scopeClass: String?) {
        var i = from
        var declStart = i
        var pending: PendingMacro? = null
        while (i < to) {
            val tok = t[i]
            if (tok.kind == TokenKind.PUNCT) {
                when (tok.text) {
                    ";" -> {
                        finishDeclaration(declStart, i, scopeClass, pending)
                        pending = null
                        i++; declStart = i; continue
                    }
                    "(", "[" -> { i = closeOf(i, to) + 1; continue }
                    "{" -> {
                        val close = closeOf(i, to)
                        if (isMemberBraceInit(declStart, i)) { i = close + 1; continue }
                        if (pending?.name == "UFUNCTION") finishDeclaration(declStart, i, scopeClass, pending, recordMethod = false)
                        handleBrace(declStart, i, close, scopeClass, pending)
                        pending = null
                        i = close + 1
                        // `class X {...} ;` / `= {...};` : let the following ';' finish the declaration harmlessly.
                        declStart = i
                        continue
                    }
                    "}" -> { i++; declStart = i; pending = null; continue }
                }
            } else if (tok.kind == TokenKind.IDENT) {
                if (tok.text in ACCESS && isP(i + 1, ":")) { i += 2; declStart = i; pending = null; continue }
                if (tok.text in BODY_MACROS && isP(i + 1, "(")) { i = closeOf(i + 1, to) + 1; declStart = i; continue }
                if (tok.text.startsWith("DECLARE_") && isP(i + 1, "(") && ("DELEGATE" in tok.text || "EVENT" in tok.text)) {
                    val close = closeOf(i + 1, to)
                    readDelegateDeclaration(tok.text, i + 2, close)?.let { delegateTypes += it }
                    i = close + 1; declStart = i; pending = null; continue
                }
                if ((tok.text == "UFUNCTION" || tok.text == "UPROPERTY") && isP(i + 1, "(")) {
                    val close = closeOf(i + 1, to)
                    pending = readMacro(tok.text, i + 2, close)
                    i = close + 1; declStart = i; continue
                }
            }
            i++
        }
    }

    /** `Ctor() : Member{0}, Other{} {` — the brace belongs to a member initializer, not to the constructor body. */
    private fun isMemberBraceInit(declStart: Int, brace: Int): Boolean {
        val prev = t.getOrNull(brace - 1) ?: return false
        if (brace - 1 < declStart || !(prev.kind == TokenKind.IDENT || prev.isPunct(">"))) return false
        val p = findParamGroup(declStart, brace, allowBodyFollow = true) ?: return false
        var k = match[p] + 1
        while (k < brace && !isP(k, ":")) {
            if (isP(k, "(")) { k = (match[k].takeIf { it > k } ?: k) + 1; continue }
            k++
        }
        return isP(k, ":")
    }

    /** Reads `Server, Reliable, Category = "X", meta = (...)` into flat specifiers and key=value pairs. */
    private fun readMacro(name: String, from: Int, to: Int): PendingMacro {
        val specs = ArrayList<String>()
        val kv = HashMap<String, String>()
        var i = from
        while (i < to) {
            if (isIdent(i)) {
                val key = t[i].text
                if (isP(i + 1, "=")) {
                    // value: everything until the next top-level comma
                    var j = i + 2
                    val sb = StringBuilder()
                    while (j < to && !isP(j, ",")) {
                        if (isP(j, "(")) { j = closeOf(j, to) + 1; continue }
                        sb.append(t[j].text); j++
                    }
                    kv[key] = sb.toString().trim('"')
                    i = j
                    continue
                }
                specs += key
            } else if (isP(i, "(")) {
                i = closeOf(i, to) + 1; continue
            }
            i++
        }
        return PendingMacro(name, specs, kv)
    }

    /** Name declared by `DECLARE_DYNAMIC_MULTICAST_DELEGATE_OneParam(FOnDied, ...)` and friends. */
    private fun readDelegateDeclaration(macro: String, from: Int, to: Int): String? {
        val args = splitArgsAt(from, to)
        val idx = when {
            "SPARSE" in macro -> 0
            "RetVal" in macro -> 1
            "DERIVED_EVENT" in macro -> 2
            "EVENT" in macro -> 1
            else -> 0
        }
        val r = args.getOrNull(idx) ?: return null
        return if (r.first == r.last && isIdent(r.first)) t[r.first].text else null
    }

    private fun finishDeclaration(from: Int, to: Int, scopeClass: String?, pending: PendingMacro?, recordMethod: Boolean = true) {
        if (from >= to) return
        val method = if (recordMethod && scopeClass != null && pending?.name != "UPROPERTY") recordMethodDecl(from, to, scopeClass, pending, allowBodyFollow = false) else null
        if (scopeClass != null && method == null && pending?.name != "UFUNCTION") recordMemberVar(from, to, scopeClass, pending)
        if (pending == null) return
        when (pending.name) {
            "UFUNCTION" -> {
                val p = findParamGroup(from, to, allowBodyFollow = false) ?: return
                val segs = nameBefore(p, from) ?: return
                ufunctions += UFunctionDecl(scopeClass, segs.last(), pending.specifiers, pending.rawArgs, t[p - 1].start)
            }
            "UPROPERTY" -> {
                val fn = pending.rawArgs["ReplicatedUsing"] ?: return
                // property name: last identifier before an optional initializer / bitfield / array suffix
                var end = to
                for (k in from until to) if (isP(k, "=") || isP(k, "{") || isP(k, "[") || isP(k, ":")) { end = k; break }
                val nameTok = (end - 1 downTo from).firstOrNull { isIdent(it) } ?: return
                repNotifies += RepNotifyDecl(scopeClass, t[nameTok].text, fn, t[nameTok].start)
            }
        }
    }

    /** Records `Type Name;` / `Type* Name = ...;` / `TObjectPtr<T> Name{};` in a class body (not functions, typedefs, friends...). */
    private fun recordMemberVar(from: Int, to: Int, scopeClass: String, pending: PendingMacro?) {
        val first = t[from]
        if (first.kind == TokenKind.IDENT && first.text in MEMBER_SKIP_KEYWORDS) return
        var end = to
        for (k in from until to) {
            if (isP(k, "=") || isP(k, "{") || isP(k, "[") || isP(k, ":")) { end = k; break }
            if (isP(k, "(")) return // function pointer, macro invocation or a declaration we do not model
        }
        if (end - from < 2 || !isIdent(end - 1)) return
        val type = typeName(from, end - 1) ?: return
        val specs = if (pending?.name == "UPROPERTY") pending.specifiers + pending.rawArgs.keys else null
        members += MemberVarDecl(scopeClass, t[end - 1].text, type, specs, t[end - 1].start)
    }

    /**
     * Core class name of a type in [from, to): qualifiers, `*`, `&`, API macros and `class`/`struct` are skipped,
     * smart-pointer wrappers (TObjectPtr<T>, TWeakObjectPtr<T>...) are unwrapped, `A::B` yields B. Null for `auto`.
     */
    private fun typeName(from: Int, to: Int): String? {
        var k = from
        while (k < to) {
            val tok = t[k]
            if (tok.kind == TokenKind.IDENT) {
                val s = tok.text
                when {
                    s == "auto" -> return null
                    s in TYPE_SKIP_KEYWORDS || s.endsWith("_API") -> {}
                    isP(k + 1, "::") -> {}
                    s in POINTER_WRAPPERS && isP(k + 1, "<") -> {
                        val after = skipAngles(k + 1, to + 1) ?: return null
                        return typeName(k + 2, after - 1)
                    }
                    else -> return s
                }
            }
            k++
        }
        return null
    }

    /** Records a member function declaration (virtual/override/static, parameter counts, UFUNCTION specifiers). */
    private fun recordMethodDecl(from: Int, to: Int, scopeClass: String, pending: PendingMacro?, allowBodyFollow: Boolean): MethodDecl? {
        val p = findParamGroup(from, to, allowBodyFollow) ?: return null
        val segs = nameBefore(p, from) ?: return null
        val name = segs.last()
        if (name in NON_FUNCTION_NAMES) return null
        val close = match[p]
        val isVirtual = (from until p).any { isI(it, "virtual") }
        val isStatic = (from until p).any { isI(it, "static") }
        val isOverride = (close + 1 until to).any { isI(it, "override") }
        val (min, max) = paramInfo(p)
        val specs = if (pending?.name == "UFUNCTION") pending.specifiers + pending.rawArgs.keys else null
        val decl = MethodDecl(scopeClass, name, isVirtual, isOverride, isStatic, min, max, specs, t[p - 1].start)
        methods += decl
        return decl
    }

    /** (parameters without default, all parameters) of the parameter group at [p]. */
    private fun paramInfo(p: Int): Pair<Int, Int> {
        val close = match[p]
        if (close <= p + 1) return 0 to 0
        if (close == p + 2 && isI(p + 1, "void")) return 0 to 0
        var count = 1
        var defaults = 0
        var hasDefault = false
        var depth = 0
        for (k in p + 1 until close) {
            val tok = t[k]
            if (tok.kind != TokenKind.PUNCT) continue
            when (tok.text) {
                "(", "[", "{", "<" -> depth++
                ")", "]", "}", ">" -> depth--
                ">>" -> depth -= 2
                "," -> if (depth == 0) { count++; if (hasDefault) defaults++; hasDefault = false }
                "=" -> if (depth == 0) hasDefault = true
            }
        }
        if (hasDefault) defaults++
        return (count - defaults) to count
    }

    private fun handleBrace(declStart: Int, brace: Int, close: Int, scopeClass: String?, pending: PendingMacro? = null) {
        var from = declStart
        // Skip `template < ... >` prefixes.
        while (isI(from, "template") && isP(from + 1, "<")) {
            from = skipAngles(from + 1, brace) ?: break
        }
        if (from >= brace) return // bare block at namespace scope: ignore

        // namespace / extern "C"
        for (k in from until brace) {
            if (isI(k, "namespace")) { parseDeclScope(brace + 1, close, null); return }
        }
        if (isI(from, "extern") && from + 1 < brace && t[from + 1].kind == TokenKind.STRING) {
            parseDeclScope(brace + 1, close, scopeClass); return
        }

        // enum: skip entirely
        for (k in from until brace) if (isI(k, "enum")) return

        // class / struct / union with a body
        val classKw = (from until brace).firstOrNull { (isI(it, "class") || isI(it, "struct") || isI(it, "union")) && depthZero(from, it) }
        if (classKw != null && !hasParamGroupAfter(classKw, brace)) {
            val decl = readClassHead(from, classKw, brace)
            if (decl != null) classes += decl
            parseDeclScope(brace + 1, close, decl?.name ?: scopeClass)
            return
        }

        // function definition
        val p = findParamGroup(from, brace, allowBodyFollow = true) ?: return
        val segs = nameBefore(p, from) ?: return
        if (segs.last() in NON_FUNCTION_NAMES) return
        val nameTok = p - 1
        val inClassDecl = if (scopeClass != null && segs.size == 1) recordMethodDecl(from, brace, scopeClass, pending, allowBodyFollow = true) else null
        val body = parseBlock(brace, close)
        val params = paramInfo(p).second
        functions += FunctionDef(
            segs, scopeClass, t[nameTok].start, t[nameTok].end, t[from].start, body, params,
            isVirtual = inClassDecl?.isVirtual ?: false, isOverride = inClassDecl?.isOverride ?: false,
            paramTypes = paramTypes(p),
        )
    }

    /** Parameter name -> core type name for `(AEnemy* Enemy, const FHitResult& Hit = {})`. */
    private fun paramTypes(p: Int): Map<String, String> {
        val close = match[p]
        if (close <= p + 1) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (r in splitArgsAt(p + 1, close)) {
            var end = r.last + 1
            for (k in r) if (isP(k, "=")) { end = k; break }
            if (end - r.first < 2 || !isIdent(end - 1)) continue
            val type = typeName(r.first, end - 1) ?: continue
            out[t[end - 1].text] = type
        }
        return out
    }

    private fun depthZero(from: Int, idx: Int): Boolean {
        var depth = 0
        for (k in from until idx) {
            if (isP(k, "(") || isP(k, "[") || isP(k, "<")) depth++
            if (isP(k, ")") || isP(k, "]") || isP(k, ">")) depth--
        }
        return depth == 0
    }

    private fun hasParamGroupAfter(classKw: Int, brace: Int): Boolean {
        // `struct FFoo MakeFoo() {` is a function returning a struct.
        var k = classKw + 1
        while (k < brace) {
            if (isP(k, ":") ) return false
            if (isP(k, "(")) {
                val prev = t.getOrNull(k - 1)
                // macros like alignas(16) / DEPRECATED(...) / MYGAME_API are not param groups
                if (prev != null && prev.kind == TokenKind.IDENT && !isMacroLike(prev.text) && prev.text != "alignas") return true
                k = match[k].takeIf { it in k until brace } ?: return false
            }
            k++
        }
        return false
    }

    private fun readClassHead(from: Int, kw: Int, brace: Int): ClassDecl? {
        var reflection: String? = null
        val reflectionSpecs = ArrayList<String>()
        for (k in from until kw) {
            if (isIdent(k) && t[k].text in REFLECTION_CLASS_MACROS) {
                reflection = t[k].text
                if (isP(k + 1, "(")) {
                    val c = match[k + 1].takeIf { it > k + 1 } ?: (k + 1)
                    var depth = 0
                    for (s in k + 2 until c) {
                        if (isP(s, "(")) depth++ else if (isP(s, ")")) depth--
                        else if (depth == 0 && isIdent(s) && !isP(s - 1, "=")) reflectionSpecs += t[s].text
                    }
                }
            }
        }
        // name: identifiers after the keyword, skipping API macros, attributes and alignas(...)
        var k = kw + 1
        var name: String? = null
        var nameOffset = t[kw].start
        while (k < brace) {
            when {
                isP(k, "[") -> { k = (match[k].takeIf { it > k } ?: k) + 1; continue }
                isP(k, "(") -> { k = (match[k].takeIf { it > k } ?: k) + 1; continue }
                isP(k, ":") || isP(k, "<") -> break
                isI(k, "final") -> { k++; continue }
                isIdent(k) -> {
                    val s = t[k].text
                    if (!s.endsWith("_API") && s != "alignas" && s != "DEPRECATED" && s != "UE_DEPRECATED") { name = s; nameOffset = t[k].start }
                }
            }
            k++
        }
        if (name == null) return null
        val bases = ArrayList<String>()
        // advance to the base-clause colon
        while (k < brace && !isP(k, ":")) {
            if (isP(k, "<")) { k = skipAngles(k, brace) ?: brace; continue }
            k++
        }
        if (isP(k, ":")) {
            k++
            var lastIdent: String? = null
            while (k < brace) {
                when {
                    isP(k, ",") -> { lastIdent?.let { bases += it }; lastIdent = null }
                    isP(k, "<") -> { k = skipAngles(k, brace) ?: brace; continue }
                    isIdent(k) && t[k].text !in ACCESS && t[k].text != "virtual" -> lastIdent = t[k].text
                }
                k++
            }
            lastIdent?.let { bases += it }
        }
        return ClassDecl(name, bases, reflection, nameOffset, reflectionSpecs)
    }

    /** Returns the index after the closing `>` of an angle group starting at [open], or null. */
    private fun skipAngles(open: Int, limit: Int): Int? {
        var depth = 0
        var k = open
        while (k < limit) {
            when {
                isP(k, "<") -> depth++
                isP(k, ">") -> { depth--; if (depth == 0) return k + 1 }
                isP(k, ">>") -> { depth -= 2; if (depth <= 0) return k + 1 }
                isP(k, "(") || isP(k, "[") -> { k = (match[k].takeIf { it > k } ?: k) }
                isP(k, ";") || isP(k, "{") -> return null
            }
            k++
        }
        return null
    }

    private fun isMacroLike(s: String) = s.length > 1 && s.all { it.isUpperCase() || it.isDigit() || it == '_' }

    /**
     * Finds the parameter list of a function declarator within [from, to). A candidate `( ... )` must be preceded by
     * a name and followed (after cv/ref/virt-specifiers, noexcept, attributes) by: the end of the declaration, `=`,
     * a trailing return `->`, an UE macro, or — for definitions — a constructor init list `:` / `try`.
     */
    private fun findParamGroup(from: Int, to: Int, allowBodyFollow: Boolean): Int? {
        var k = from
        while (k < to) {
            if (isP(k, "<") && k > from && isIdent(k - 1)) {
                val after = skipAngles(k, to)
                if (after != null) { k = after; continue }
            }
            if (isP(k, "[")) { k = (match[k].takeIf { it in k until to } ?: k) + 1; continue }
            if (isP(k, "(")) {
                val close = match[k]
                if (close < 0 || close >= to) return null
                val prev = t.getOrNull(k - 1)
                val named = prev != null && k > from && (prev.kind == TokenKind.IDENT || isOperatorName(k - 1, from))
                if (named && prev!!.text !in NON_FUNCTION_NAMES && !(prev.kind == TokenKind.IDENT && isMacroLike(prev.text) && prev.text != "operator")) {
                    if (followedByDeclaratorEnd(close + 1, to, allowBodyFollow)) return k
                }
                k = close + 1
                continue
            }
            k++
        }
        return null
    }

    private fun isOperatorName(idx: Int, from: Int): Boolean {
        for (j in idx downTo maxOf(from, idx - 3)) if (isI(j, "operator")) return true
        return false
    }

    private fun followedByDeclaratorEnd(start: Int, to: Int, allowBodyFollow: Boolean): Boolean {
        var k = start
        while (k < to) {
            val tok = t[k]
            when {
                tok.kind == TokenKind.IDENT && tok.text in FUNCTION_QUALIFIERS -> {
                    k++
                    if (isP(k, "(") && (tok.text == "noexcept" || tok.text == "throw")) k = (match[k].takeIf { it > 0 } ?: k) + 1
                    continue
                }
                tok.kind == TokenKind.PUNCT && (tok.text == "&" || tok.text == "&&") -> { k++; continue }
                isP(k, "[") -> { k = (match[k].takeIf { it > k } ?: k) + 1; continue }
                isP(k, "=") || isP(k, "->") -> return true
                allowBodyFollow && (isP(k, ":") || isI(k, "try")) -> return true
                tok.kind == TokenKind.IDENT && isMacroLike(tok.text) -> return true // PURE_VIRTUAL(...), UE_DEPRECATED ...
                tok.kind == TokenKind.IDENT && tok.text == "requires" -> return true
                else -> return false
            }
        }
        return true
    }

    /** Qualified name ending right before the parameter group at [paren]. */
    private fun nameBefore(paren: Int, from: Int): List<String>? {
        var k = paren - 1
        if (k < from) return null
        if (!isIdent(k)) {
            // operator overloads
            for (j in k downTo maxOf(from, k - 3)) if (isI(j, "operator")) return listOf("operator")
            return null
        }
        val segs = ArrayList<String>()
        segs += t[k].text
        if (isP(k - 1, "~") && k - 1 >= from) { segs[0] = "~" + segs[0]; k-- }
        while (k - 2 >= from && isP(k - 1, "::")) {
            var q = k - 2
            if (isP(q, ">")) {
                // TFoo<T>::Bar — walk back over the template argument list
                var depth = 0
                while (q >= from) {
                    if (isP(q, ">")) depth++
                    if (isP(q, "<")) { depth--; if (depth == 0) break }
                    q--
                }
                q--
            }
            if (!isIdent(q)) break
            segs.add(0, t[q].text)
            k = q
        }
        return segs
    }

    // ---------------------------------------------------------------------------------------------------------
    // Statements
    // ---------------------------------------------------------------------------------------------------------

    private fun parseBlock(open: Int, close: Int): BlockStmt {
        val stmts = parseStmtSeq(open + 1, close)
        val innerStart = if (open + 1 < close) t[open + 1].start else t[open].end
        val innerEnd = if (open + 1 < close) t[close - 1].end else t[close].start
        return BlockStmt(t[open].start, t[close].end, stmts, innerStart, innerEnd)
    }

    private fun parseStmtSeq(from: Int, to: Int): List<Stmt> {
        val out = ArrayList<Stmt>()
        var i = from
        while (i < to) {
            if (isP(i, ";")) { i++; continue }
            val (s, next) = parseStmt(i, to)
            if (s != null) out += s
            i = if (next > i) next else i + 1
        }
        return out
    }

    /** Parses one statement starting at [i]; returns it and the index after it. */
    private fun parseStmt(i: Int, to: Int): Pair<Stmt?, Int> {
        val tok = t[i]
        if (tok.kind == TokenKind.PUNCT && tok.text == "{") {
            val close = closeOf(i, to + 1).coerceAtMost(to)
            if (close >= to || !isP(close, "}")) {
                val stmts = parseStmtSeq(i + 1, to)
                return BlockStmt(tok.start, t[to - 1].end, stmts, t[minOf(i + 1, to - 1)].start, t[to - 1].end) to to
            }
            return parseBlock(i, close) to close + 1
        }
        if (tok.kind == TokenKind.IDENT) {
            when (tok.text) {
                "if" -> return parseIf(i, to)
                "for", "while", "switch" -> {
                    if (isP(i + 1, "(")) {
                        val close = closeOf(i + 1, to)
                        val header = collectCalls(i + 2, close)
                        if (close + 1 >= to) return CompoundStmt(tok.start, t[close].end, tok.text, emptyList(), header) to close + 1
                        val (body, next) = parseStmt(close + 1, to)
                        return CompoundStmt(tok.start, t[next - 1].end, tok.text, listOfNotNull(body), header) to next
                    }
                }
                "do" -> {
                    if (i + 1 >= to) return null to to
                    val (body, next) = parseStmt(i + 1, to)
                    var k = next
                    var header = CallsInRange.EMPTY
                    if (isI(k, "while") && isP(k + 1, "(")) {
                        val c = closeOf(k + 1, to)
                        header = collectCalls(k + 2, c)
                        k = c + 1
                        if (isP(k, ";")) k++
                    }
                    return CompoundStmt(tok.start, t[k - 1].end, "do", listOfNotNull(body), header) to k
                }
                "try" -> {
                    val bodies = ArrayList<Stmt>()
                    var k = i + 1
                    if (isP(k, "{")) { val c = closeOf(k, to); bodies += parseBlock(k, c); k = c + 1 }
                    while (isI(k, "catch") && isP(k + 1, "(")) {
                        k = closeOf(k + 1, to) + 1
                        if (isP(k, "{")) { val c = closeOf(k, to); bodies += parseBlock(k, c); k = c + 1 }
                    }
                    return CompoundStmt(tok.start, t[k - 1].end, "try", bodies) to k
                }
                "return", "co_return", "throw", "break", "continue", "goto" -> {
                    val (end, lambdas) = scanToSemicolon(i, to)
                    val kind = when (tok.text) {
                        "throw" -> JumpKind.THROW; "break" -> JumpKind.BREAK; "continue" -> JumpKind.CONTINUE
                        "goto" -> JumpKind.GOTO; else -> JumpKind.RETURN
                    }
                    return JumpStmt(tok.start, t[end - 1].end, kind, lambdas, collectCalls(i + 1, end)) to end
                }
                "case", "default" -> {
                    var k = i + 1
                    while (k < to && !(isP(k, ":"))) {
                        if (isP(k, "(")) { k = closeOf(k, to) + 1; continue }
                        k++
                    }
                    val end = minOf(k + 1, to)
                    return LabelStmt(tok.start, t[end - 1].end) to end
                }
            }
            // goto label `name:` (not `name::`)
            if (isP(i + 1, ":") && tok.text !in ACCESS) return LabelStmt(tok.start, t[i + 1].end) to i + 2
        }
        val (end, lambdas) = scanToSemicolon(i, to)
        val constDecl = readConstDecl(i, end)
        return SimpleStmt(tok.start, t[end - 1].end, lambdas, constDecl, collectCalls(i, end), readAssignment(i, end), readLocalVar(i, end)) to end
    }

    /**
     * `T* X = Init;`, `auto* X = Init;`, `T X;`, `X = Init;` (also `this->X = Init;`). Only the variable name, its
     * declared type and an initializer of the form `Q::Fn(...)` / `Cast<T>(...)` are kept.
     */
    private fun readLocalVar(from: Int, end: Int): LocalVarSyntax? {
        val last = if (isP(end - 1, ";")) end - 1 else end
        var eq = -1
        var k0 = from
        while (k0 < last) {
            if (isP(k0, "=")) { eq = k0; break }
            if (isP(k0, "->") && k0 == from + 1 && isI(from, "this")) { k0++; continue }
            if (isP(k0, "(") || isP(k0, "[") || isP(k0, "{") || isP(k0, ".") || isP(k0, "->")) return null
            k0++
        }
        val headEnd = if (eq >= 0) eq else last
        if (headEnd <= from || !isIdent(headEnd - 1)) return null
        val name = t[headEnd - 1].text
        val thisAssign = isI(from, "this") && isP(from + 1, "->") && headEnd == from + 3
        val isDecl = headEnd - from >= 2 && !thisAssign
        if (!isDecl && eq < 0) return null
        if (isDecl && (isI(from, "return") || isI(from, "delete") || isI(from, "goto"))) return null
        val declared = if (isDecl) typeName(from, headEnd - 1) else null
        if (isDecl && declared == null && (from until headEnd - 1).none { isI(it, "auto") }) return null
        var q: String? = null
        var fn: String? = null
        var tmpl: String? = null
        if (eq >= 0) {
            val v = eq + 1
            if (isIdent(v) && isP(v + 1, "::") && isIdent(v + 2) && isP(v + 3, "(")) { q = t[v].text; fn = t[v + 2].text }
            for (k in v until last - 2) {
                if (isIdent(k) && t[k].text in TEMPLATE_FACTORIES && isP(k + 1, "<")) {
                    var a = k + 2
                    if (isI(a, "class") || isI(a, "const")) a++
                    if (isIdent(a)) tmpl = t[a].text
                    break
                }
            }
        }
        return LocalVarSyntax(name, declared, q, fn, tmpl, isDecl)
    }

    private fun parseIf(i: Int, to: Int): Pair<Stmt?, Int> {
        var k = i + 1
        var isConstexpr = false
        if (isI(k, "constexpr")) { isConstexpr = true; k++ }
        if (isP(k, "!") ) k++
        if (isI(k, "consteval")) {
            // `if consteval { ... }` — no condition
            k++
            if (k >= to) return null to to
            val (thenS, next) = parseStmt(k, to)
            return CompoundStmt(t[i].start, t[next - 1].end, "if-consteval", listOfNotNull(thenS)) to next
        }
        if (!isP(k, "(")) {
            val (end, lambdas) = scanToSemicolon(i, to)
            return SimpleStmt(t[i].start, t[end - 1].end, lambdas, null, collectCalls(i, end)) to end
        }
        val close = closeOf(k, to)
        // C++17 init-statement: the condition is what follows the last top-level ';'
        var condFrom = k + 1
        var j = k + 1
        while (j < close) {
            if (isP(j, "(") || isP(j, "[") || isP(j, "{")) { j = (match[j].takeIf { it in j..close } ?: j) + 1; continue }
            if (isP(j, ";")) condFrom = j + 1
            j++
        }
        val cond = ExprParser.parse(t, condFrom, close)
        val condStart = if (condFrom < close) t[condFrom].start else t[k].end
        val condEnd = if (condFrom < close) t[close - 1].end else t[close].start
        if (close + 1 >= to) {
            val emptyThen = BlockStmt(t[close].end, t[close].end, emptyList(), t[close].end, t[close].end)
            return IfStmt(t[i].start, t[close].end, cond, condStart, condEnd, emptyThen, null, isConstexpr, collectCalls(k + 1, close)) to close + 1
        }
        val (thenS, afterThen) = parseStmt(close + 1, to)
        val thenStmt = thenS ?: BlockStmt(t[close].end, t[close].end, emptyList(), t[close].end, t[close].end)
        var elseStmt: Stmt? = null
        var next = afterThen
        if (isI(next, "else") && next + 1 < to) {
            val (e, afterElse) = parseStmt(next + 1, to)
            elseStmt = e
            next = afterElse
        }
        return IfStmt(t[i].start, t[next - 1].end, cond, condStart, condEnd, thenStmt, elseStmt, isConstexpr, collectCalls(k + 1, close)) to next
    }

    /**
     * Scans an expression statement until the terminating `;` at depth 0 (exclusive end index returned is after `;`).
     * Collects lambda bodies. Recovers from macro invocations lacking a semicolon (`MACRO(x) if (...)`).
     */
    private fun scanToSemicolon(from: Int, to: Int): Pair<Int, List<LambdaDef>> {
        val lambdas = ArrayList<LambdaDef>()
        var depth = 0
        var k = from
        while (k < to) {
            val tok = t[k]
            if (tok.kind == TokenKind.PUNCT) {
                when (tok.text) {
                    ";" -> if (depth == 0) return (k + 1) to lambdas
                    "(", "[" -> depth++
                    ")", "]" -> { depth--; if (depth < 0) return k to lambdas }
                    "{" -> {
                        val close = match[k]
                        if (close < 0 || close >= to) return to to lambdas
                        if (isLambdaBody(k)) lambdas += LambdaDef(tok.start, parseBlock(k, close))
                        else collectNestedLambdas(k + 1, close, lambdas)
                        k = close + 1
                        // `MACRO(x) { ... }`-like constructs at depth 0 without semicolon end here
                        continue
                    }
                    "}" -> return k to lambdas
                }
            } else if (depth == 0 && k > from && tok.text in STATEMENT_KEYWORDS && isP(k - 1, ")")) {
                return k to lambdas
            }
            k++
        }
        return to to lambdas
    }

    private fun collectNestedLambdas(from: Int, to: Int, out: MutableList<LambdaDef>) {
        var k = from
        while (k < to) {
            if (isP(k, "{")) {
                val close = match[k]
                if (close < 0 || close > to) return
                if (isLambdaBody(k)) out += LambdaDef(t[k].start, parseBlock(k, close)) else collectNestedLambdas(k + 1, close, out)
                k = close + 1
                continue
            }
            k++
        }
    }

    /**
     * Collects function calls and function references in [from, to), skipping lambda bodies (they are analyzed
     * separately). Arguments are scanned too, so nested calls are found.
     *
     * Not recorded: keywords, casts, macro-like ALL_CAPS names and assertion macros (their arguments still are), and
     * `Type Var(args)` declarations (an identifier directly preceded by a type-like token).
     */
    private fun collectCalls(from: Int, to: Int): CallsInRange {
        if (from >= to) return CallsInRange.EMPTY
        val calls = ArrayList<CallSiteSyntax>()
        val refs = ArrayList<FunctionRefSyntax>()
        var k = from
        while (k < to) {
            val tok = t[k]
            if (tok.isPunct("{") && isLambdaBody(k)) {
                k = (match[k].takeIf { it > k } ?: k) + 1
                continue
            }
            // &AClass::Function  (delegate binding, timer, function pointer)
            if (tok.isPunct("&") && isIdent(k + 1) && isP(k + 2, "::") && isIdent(k + 3) && !isP(k + 4, "(")) {
                refs += FunctionRefSyntax(t[k + 1].text, t[k + 3].text, FunctionRefKind.ADDRESS_OF, t[k + 3].start)
                k += 4
                continue
            }
            if (tok.kind == TokenKind.IDENT) {
                var paren = k + 1
                if (isP(paren, "<")) paren = skipAngles(paren, to) ?: -1
                if (paren in (k + 1) until to && isP(paren, "(")) {
                    val close = match[paren].takeIf { it in paren until to } ?: (to - 1)
                    val name = tok.text
                    when {
                        name in FUNCTION_NAME_MACROS -> {
                            val args = splitArgsAt(paren + 1, close)
                            if (args.size >= 2) {
                                val cls = t[args[0].first].text
                                val fn = t[args[1].last].text
                                if (isIdent(args[1].last)) refs += FunctionRefSyntax(cls, fn, FunctionRefKind.NAME_MACRO, t[args[1].last].start)
                            }
                        }
                        name in UFUNCTION_BINDERS -> {
                            for (s in paren + 1 until close) {
                                val st = t[s]
                                if (st.kind == TokenKind.STRING) {
                                    val lit = st.text.substringAfter('"').substringBeforeLast('"')
                                    if (lit.isNotEmpty() && lit.all { it == '_' || it.isLetterOrDigit() }) {
                                        refs += FunctionRefSyntax(null, lit, FunctionRefKind.NAME_STRING, st.start)
                                    }
                                }
                            }
                            calls += callAt(k, paren, close)
                        }
                        name in CALL_KEYWORDS || name in ASSERTION_MACROS || isMacroLike(name) -> {}
                        isDeclarationLike(k) -> {}
                        else -> calls += callAt(k, paren, close)
                    }
                    k++
                    continue
                }
            }
            k++
        }
        return if (calls.isEmpty() && refs.isEmpty()) CallsInRange.EMPTY else CallsInRange(calls, refs)
    }

    /** `[this->]Target = A::B::Value;` (only simple qualified-name right-hand sides). */
    private fun readAssignment(from: Int, end: Int): SimpleAssignment? {
        var k = from
        if (isI(k, "this") && isP(k + 1, "->")) k += 2
        if (!isIdent(k) || !isP(k + 1, "=")) return null
        val target = t[k]
        val parts = ArrayList<String>()
        var v = k + 2
        val last = if (isP(end - 1, ";")) end - 1 else end
        while (v < last) {
            if (!isIdent(v)) return null
            parts += t[v].text
            v++
            if (v < last) { if (!isP(v, "::")) return null; v++ }
        }
        return if (parts.isEmpty()) null else SimpleAssignment(target.text, parts, target.start)
    }

    private fun callAt(nameIdx: Int, paren: Int, close: Int): CallSiteSyntax =
        callAtNoClass(nameIdx, paren, close).let { c ->
            val args = splitArgsAt(paren + 1, close)
            val simple = args.map { r -> if (r.first == r.last && isIdent(r.first)) t[r.first].text else null }
            CallSiteSyntax(
                c.name, c.qualifier, c.receiver, c.argCount, c.offset, staticClassArg(paren + 1, close),
                receiverChain(nameIdx), t[paren].end, t[close].start, simple,
            )
        }

    /** `A->B.C()` -> [A, B] for the call `C`; `GetX()->D.E()` -> [GetX(), D]; stops at anything else. */
    private fun receiverChain(nameIdx: Int): List<String> {
        val out = ArrayList<String>()
        var k = nameIdx - 1
        while ((isP(k, "->") || isP(k, ".")) && out.size < 6) {
            val j = k - 1
            when {
                isIdent(j) -> { out.add(0, t[j].text); k = j - 1 }
                isP(j, ")") && match[j] > 0 && isIdent(match[j] - 1) -> { out.add(0, t[match[j] - 1].text + "()"); k = match[j] - 2 }
                else -> { out.add(0, "?"); return out }
            }
        }
        return out
    }

    /** First `X::StaticClass()` inside the argument list. */
    private fun staticClassArg(from: Int, to: Int): String? {
        for (s in from until to - 2) {
            if (isIdent(s) && isP(s + 1, "::") && isI(s + 2, "StaticClass") && isP(s + 3, "(")) return t[s].text
        }
        return null
    }

    private fun callAtNoClass(nameIdx: Int, paren: Int, close: Int): CallSiteSyntax {
        val argCount = splitArgsAt(paren + 1, close).size
        val name = t[nameIdx].text
        val prev = nameIdx - 1
        return when {
            isP(prev, "->") || isP(prev, ".") ->
                if (isI(prev - 1, "this") && isP(prev, "->")) CallSiteSyntax(name, emptyList(), ReceiverKind.THIS, argCount, t[nameIdx].start)
                else CallSiteSyntax(name, emptyList(), ReceiverKind.OTHER, argCount, t[nameIdx].start)
            isP(prev, "::") -> {
                val qual = ArrayList<String>()
                var q = prev
                while (isP(q, "::")) {
                    var id = q - 1
                    if (isP(id, ">")) {
                        var depth = 0
                        while (id >= 0) {
                            if (isP(id, ">")) depth++
                            if (isP(id, "<")) { depth--; if (depth == 0) break }
                            id--
                        }
                        id--
                    }
                    if (!isIdent(id)) break
                    qual.add(0, t[id].text)
                    q = id - 1
                }
                if (qual == listOf("Super")) CallSiteSyntax(name, qual, ReceiverKind.SUPER, argCount, t[nameIdx].start)
                else CallSiteSyntax(name, qual, ReceiverKind.QUALIFIED, argCount, t[nameIdx].start)
            }
            else -> CallSiteSyntax(name, emptyList(), ReceiverKind.IMPLICIT, argCount, t[nameIdx].start)
        }
    }

    /** `FVector Dir(1, 0, 0)` / `TArray<int> A(5)` / `new FFoo(...)`: a declaration or construction, not a call. */
    private fun isDeclarationLike(nameIdx: Int): Boolean {
        val prev = t.getOrNull(nameIdx - 1) ?: return false
        if (prev.kind == TokenKind.IDENT) return prev.text !in CALL_PRECEDING_KEYWORDS
        return prev.isPunct("*") && t.getOrNull(nameIdx - 2)?.kind == TokenKind.IDENT && isPointerDeclStart(nameIdx - 2) ||
            prev.isPunct("&") && t.getOrNull(nameIdx - 2)?.kind == TokenKind.IDENT && isPointerDeclStart(nameIdx - 2)
    }

    /** Heuristic: `Type* Name(` at the start of a statement is a declaration. */
    private fun isPointerDeclStart(typeIdx: Int): Boolean {
        val before = t.getOrNull(typeIdx - 1) ?: return true
        return before.isPunct(";") || before.isPunct("{") || before.isPunct("}") || before.isPunct("(") || before.isPunct(",") || before.isIdent("const")
    }

    /** Top-level argument token ranges (inclusive index ranges) inside a parenthesized group. */
    private fun splitArgsAt(from: Int, to: Int): List<IntRange> {
        if (from >= to) return emptyList()
        val out = ArrayList<IntRange>()
        var depth = 0
        var start = from
        for (k in from until to) {
            val tok = t[k]
            if (tok.kind != TokenKind.PUNCT) continue
            when (tok.text) {
                "(", "[", "{" -> depth++
                ")", "]", "}" -> depth--
                "," -> if (depth == 0) { if (k > start) out += start until k; start = k + 1 }
            }
        }
        if (to > start) out += start until to
        return out
    }

    /** `[captures](params) mutable -> Ret {` or `[captures] {` */
    private fun isLambdaBody(brace: Int): Boolean {
        // Walk back over specifiers and a trailing return type until the parameter list or capture list.
        var k = brace - 1
        var steps = 0
        while (k >= 0 && steps < 16) {
            val tok = t[k]
            when {
                tok.isPunct("]") -> return match[k] >= 0
                tok.isPunct(")") -> {
                    val open = match[k]
                    return open > 0 && isP(open - 1, "]")
                }
                tok.kind == TokenKind.IDENT -> {}
                tok.isPunct("->") || tok.isPunct("::") || tok.isPunct("*") || tok.isPunct("&") ||
                    tok.isPunct("<") || tok.isPunct(">") || tok.isPunct(",") -> {}
                else -> return false
            }
            k--; steps++
        }
        return false
    }

    /** `const bool bX = Expr;`, `const ENetMode Mode = Expr;`, `const auto X = Expr;`, `bool const b{Expr};` */
    private fun readConstDecl(from: Int, end: Int): LocalConstDecl? {
        val last = if (isP(end - 1, ";")) end - 1 else end
        var eq = -1
        for (k in from until last) {
            if (isP(k, "(") || isP(k, "[")) return null
            if (isP(k, "=")) { eq = k; break }
        }
        if (eq < 0) return null
        val head = from until eq
        if (head.count() < 2) return null
        if (head.none { isI(it, "const") || isI(it, "constexpr") }) return null
        if (head.any { isP(it, "*") || isP(it, "&") || isP(it, "&&") }) return null
        if (!isIdent(eq - 1)) return null
        val init = ExprParser.parse(t, eq + 1, last) ?: return null
        return LocalConstDecl(t[eq - 1].text, init)
    }
}
