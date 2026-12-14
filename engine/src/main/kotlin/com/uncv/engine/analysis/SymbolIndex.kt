package com.uncv.engine.analysis

import com.uncv.engine.parse.ParsedFile

enum class RpcKind(val specifier: String) { SERVER("Server"), CLIENT("Client"), MULTICAST("NetMulticast"), REMOTE("Remote") }

class RpcInfo(
    val kind: RpcKind,
    val className: String,
    val functionName: String,
    /** Human-readable specifier list as written, e.g. ["Server", "Reliable", "WithValidation"]. */
    val specifiers: List<String>,
    /** C++ implementation name: `Server="Custom"` value, else `<Name>_Implementation` (UHT CppImplName). */
    val implName: String,
    val validateName: String,
    /** "MyActor.h:42" */
    val location: String,
    /** Absolute path of the declaring header, when known (for navigation). */
    val path: String? = null,
    /** 0-based declaration line. */
    val line: Int = 0,
)

class RepNotifyInfo(
    val className: String,
    val propertyName: String,
    val functionName: String,
    val location: String,
    val path: String? = null,
    val line: Int = 0,
)

/** A member function declaration as seen in a class body. */
class MethodInfo(
    val className: String,
    val name: String,
    val isVirtual: Boolean,
    val isOverride: Boolean,
    val isStatic: Boolean,
    val minParams: Int,
    val maxParams: Int,
    val ufunctionSpecifiers: List<String>?,
    val location: String,
    val path: String?,
    val line: Int,
)

/** A member variable declared in a class body (used to resolve `Member->Delegate.AddDynamic(...)` receivers). */
data class MemberInfo(
    val className: String,
    val name: String,
    val type: String,
    /** UPROPERTY(...) specifiers, or null when the member is not a UPROPERTY. */
    val upropertySpecifiers: List<String>?,
    val location: String,
    val path: String?,
    val line: Int,
)

class RpcLookup(val rpc: RpcInfo, val exactClassMatch: Boolean)
class RepNotifyLookup(val info: RepNotifyInfo, val exactClassMatch: Boolean)

/** Read-only symbol facts gathered from Unreal headers. */
interface UnrealSymbolIndex {
    /** RPC whose C++ implementation function is named [definitionName] (e.g. `ServerFire_Implementation`). */
    fun findRpcImplementation(ownerClass: String?, definitionName: String): RpcLookup?
    /** RPC whose validation function is named [definitionName] (e.g. `ServerFire_Validate`). */
    fun findRpcValidation(ownerClass: String?, definitionName: String): RpcLookup?
    fun findRepNotify(ownerClass: String?, functionName: String): RepNotifyLookup?
    /** Returns the first class in [className]'s known inheritance chain (including itself) that is in [targets]. */
    fun findBaseIn(className: String, targets: Set<String>): String?

    object Empty : UnrealSymbolIndex {
        override fun findRpcImplementation(ownerClass: String?, definitionName: String): RpcLookup? = null
        override fun findRpcValidation(ownerClass: String?, definitionName: String): RpcLookup? = null
        override fun findRepNotify(ownerClass: String?, functionName: String): RepNotifyLookup? = null
        override fun findBaseIn(className: String, targets: Set<String>): String? = if (className in targets) className else null
    }
}

/** Per-header facts extracted once and cached by the IDE layer. */
class HeaderSummary(
    val fileName: String,
    val classBases: Map<String, List<String>>,
    val rpcs: List<RpcInfo>,
    val repNotifies: List<RepNotifyInfo>,
    val methods: List<MethodInfo> = emptyList(),
    /** UCLASS(...) specifiers per class, e.g. Abstract. */
    val classSpecifiers: Map<String, List<String>> = emptyMap(),
    val members: List<MemberInfo> = emptyList(),
    /** Delegate types declared with DECLARE_*DELEGATE* / DECLARE_*EVENT*. */
    val delegateTypes: List<String> = emptyList(),
) {
    companion object {
        fun from(fileName: String, text: CharSequence, parsed: ParsedFile, path: String? = null): HeaderSummary {
            val lines = LineIndex(text)
            val bases = parsed.classes.associate { it.name to it.bases }
            val rpcs = parsed.ufunctions.mapNotNull { u ->
                val cls = u.className ?: return@mapNotNull null
                val kind = RpcKind.entries.firstOrNull { k -> k.specifier in u.specifiers || k.specifier in u.args } ?: return@mapNotNull null
                val implName = u.args[kind.specifier]?.takeIf { it.isNotBlank() } ?: "${u.functionName}_Implementation"
                val shown = u.specifiers.toMutableList()
                u.args[kind.specifier]?.let { shown.add(0, "${kind.specifier} = \"$it\"") }
                val line = lines.lineOf(u.offset)
                RpcInfo(kind, cls, u.functionName, shown, implName, "${u.functionName}_Validate", "$fileName:${line + 1}", path, line)
            }
            val reps = parsed.repNotifies.mapNotNull { r ->
                val cls = r.className ?: return@mapNotNull null
                val line = lines.lineOf(r.offset)
                RepNotifyInfo(cls, r.propertyName, r.functionName, "$fileName:${line + 1}", path, line)
            }
            val methods = parsed.methods.map { m ->
                val line = lines.lineOf(m.offset)
                MethodInfo(m.className, m.name, m.isVirtual, m.isOverride, m.isStatic, m.minParams, m.maxParams, m.ufunctionSpecifiers, "$fileName:${line + 1}", path, line)
            }
            val specs = parsed.classes.filter { it.reflectionSpecifiers.isNotEmpty() }.associate { it.name to it.reflectionSpecifiers }
            val members = parsed.members.map { m ->
                val line = lines.lineOf(m.offset)
                MemberInfo(m.className, m.name, m.type, m.upropertySpecifiers, "$fileName:${line + 1}", path, line)
            }
            return HeaderSummary(fileName, bases, rpcs, reps, methods, specs, members, parsed.delegateTypes)
        }
    }
}

/** Immutable index over a set of header summaries. Later summaries win for duplicate class names. */
class HeaderIndex(summaries: Collection<HeaderSummary>) : UnrealSymbolIndex {
    private val bases = HashMap<String, List<String>>()
    private val implByClass = HashMap<String, HashMap<String, RpcInfo>>()
    private val implByName = HashMap<String, MutableList<RpcInfo>>()
    private val validateByClass = HashMap<String, HashMap<String, RpcInfo>>()
    private val validateByName = HashMap<String, MutableList<RpcInfo>>()
    private val repByClass = HashMap<String, HashMap<String, RepNotifyInfo>>()
    private val repByName = HashMap<String, MutableList<RepNotifyInfo>>()
    private val methodsByClass = HashMap<String, HashMap<String, MutableList<MethodInfo>>>()
    private val rpcByClassAndName = HashMap<String, HashMap<String, RpcInfo>>()

    private val classSpecs = HashMap<String, List<String>>()
    private val membersByClass = HashMap<String, HashMap<String, MemberInfo>>()
    private val subclasses = HashMap<String, MutableList<String>>()

    /** Delegate types declared in indexed files. */
    val delegateTypes = HashSet<String>()

    /** UCLASS specifiers of [className] (e.g. Abstract), if indexed. */
    fun classSpecifiers(className: String): List<String> = classSpecs[className] ?: emptyList()

    /** Member variable [name] of [className] or its nearest indexed base that declares it. */
    fun findMember(className: String, name: String): MemberInfo? = chain(className).firstNotNullOfOrNull { membersByClass[it]?.get(name) }

    /** Every indexed class deriving (directly or indirectly) from [className], excluding itself. */
    fun allSubclasses(className: String): List<String> {
        val out = LinkedHashSet<String>()
        val queue = ArrayDeque(subclasses[className].orEmpty())
        while (queue.isNotEmpty() && out.size < 4096) {
            val c = queue.removeFirst()
            if (c != className && out.add(c)) queue.addAll(subclasses[c].orEmpty())
        }
        return out.toList()
    }

    /** True when every class in [className]'s chain up to a class without indexed bases is indexed (no engine base is missing). */
    fun chainLeavesIndex(className: String): Boolean = chain(className).any { it !in bases }

    init {
        for (s in summaries) {
            bases.putAll(s.classBases)
            classSpecs.putAll(s.classSpecifiers)
            delegateTypes.addAll(s.delegateTypes)
            for (m in s.members) membersByClass.getOrPut(m.className) { HashMap() }[m.name] = m
            for (m in s.methods) methodsByClass.getOrPut(m.className) { HashMap() }.getOrPut(m.name) { ArrayList() } += m
            for (r in s.rpcs) {
                rpcByClassAndName.getOrPut(r.className) { HashMap() }[r.functionName] = r
                implByClass.getOrPut(r.className) { HashMap() }[r.implName] = r
                implByName.getOrPut(r.implName) { ArrayList() } += r
                validateByClass.getOrPut(r.className) { HashMap() }[r.validateName] = r
                validateByName.getOrPut(r.validateName) { ArrayList() } += r
            }
            for (r in s.repNotifies) {
                repByClass.getOrPut(r.className) { HashMap() }[r.functionName] = r
                repByName.getOrPut(r.functionName) { ArrayList() } += r
            }
        }
        for ((c, bs) in bases) for (b in bs) subclasses.getOrPut(b) { ArrayList() } += c
    }

    val rpcCount get() = implByName.values.sumOf { it.size }
    val classCount get() = bases.size

    /** Declarations of [name] in [className] itself. */
    fun methods(className: String, name: String): List<MethodInfo> = methodsByClass[className]?.get(name) ?: emptyList()

    /** Direct base classes known from indexed headers. */
    fun basesOf(className: String): List<String> = bases[className] ?: emptyList()

    fun isKnownClass(className: String) = className in bases || className in methodsByClass

    /** [className] and its indexed base classes, nearest first. */
    fun classChain(className: String): List<String> = chain(className).toList()

    /** The RPC whose *wrapper* (the function callers invoke, e.g. `ServerFire`) is [name], searching [ownerClass]'s chain. */
    fun findRpcByCallName(ownerClass: String?, name: String): RpcInfo? {
        if (ownerClass != null) for (c in chain(ownerClass)) rpcByClassAndName[c]?.get(name)?.let { return it }
        return null
    }

    /** Any RPC wrapper with this name in any indexed class. */
    fun anyRpcNamed(name: String): RpcInfo? = rpcByClassAndName.values.firstNotNullOfOrNull { it[name] }

    private fun chain(cls: String): Sequence<String> = sequence {
        val seen = HashSet<String>()
        val queue = ArrayDeque<String>()
        queue += cls
        while (queue.isNotEmpty() && seen.size < 64) {
            val c = queue.removeFirst()
            if (!seen.add(c)) continue
            yield(c)
            bases[c]?.let { queue.addAll(it) }
        }
    }

    private fun lookup(owner: String?, name: String, byClass: Map<String, Map<String, RpcInfo>>, byName: Map<String, List<RpcInfo>>): RpcLookup? {
        if (owner != null) {
            for (c in chain(owner)) byClass[c]?.get(name)?.let { return RpcLookup(it, true) }
        }
        // Fallback: match by function name when every candidate agrees on the RPC kind.
        val candidates = byName[name] ?: return null
        val kind = candidates.first().kind
        if (candidates.any { it.kind != kind }) return null
        return RpcLookup(candidates.first(), false)
    }

    override fun findRpcImplementation(ownerClass: String?, definitionName: String) = lookup(ownerClass, definitionName, implByClass, implByName)

    override fun findRpcValidation(ownerClass: String?, definitionName: String) = lookup(ownerClass, definitionName, validateByClass, validateByName)

    override fun findRepNotify(ownerClass: String?, functionName: String): RepNotifyLookup? {
        if (ownerClass != null) {
            for (c in chain(ownerClass)) repByClass[c]?.get(functionName)?.let { return RepNotifyLookup(it, true) }
        }
        val candidates = repByName[functionName] ?: return null
        return RepNotifyLookup(candidates.first(), false)
    }

    override fun findBaseIn(className: String, targets: Set<String>): String? = chain(className).firstOrNull { it in targets }
}

class LineIndex(text: CharSequence) {
    private val starts: IntArray

    init {
        val list = ArrayList<Int>()
        list += 0
        for (i in text.indices) if (text[i] == '\n') list += i + 1
        starts = list.toIntArray()
    }

    val lineCount get() = starts.size

    fun lineOf(offset: Int): Int {
        var lo = 0
        var hi = starts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (starts[mid] <= offset) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun lineStart(line: Int) = starts[line.coerceIn(0, starts.size - 1)]
}
