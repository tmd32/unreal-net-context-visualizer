package com.uncv.engine.analysis

/**
 * Blueprint GAS policies extracted in the Unreal Editor by `uncv_extract_gas_policies.py` (class default objects of
 * Blueprint UGameplayAbility subclasses, read through the editor's Python API). These are editor CDO values at
 * extraction time — not runtime observations — and they say nothing about code that changes a policy at runtime.
 */
data class BlueprintAbility(
    /** `/Game/Abilities/GA_Fire.GA_Fire` */
    val asset: String,
    val generatedClass: String,
    /** Direct parent: a Blueprint generated class or a native `/Script/Module.Class`. */
    val parentClass: String?,
    /** First native ancestor, `/Script/Module.Class`. */
    val nativeParentClass: String?,
    /** Blueprint ancestors between this Blueprint and its native parent, nearest first. */
    val blueprintParents: List<String>,
    val file: String?,
    val fileSize: Long?,
    val fileMtime: Long?,
    val netExecutionPolicy: NetExecutionPolicy?,
    val instancingPolicy: String?,
    val netSecurityPolicy: String?,
    val parentNetExecutionPolicy: NetExecutionPolicy?,
    /** True when the CDO value differs from the parent class's CDO value; null when unknown. */
    val overridesNetExecutionPolicy: Boolean?,
    val inProject: Boolean,
    val loaded: Boolean,
) {
    val shortName get() = asset.substringAfterLast('.')

    /** C++ name of the native parent (`/Script/Mod.LyraGameplayAbility` -> `ULyraGameplayAbility`). */
    val nativeParentCpp: String? get() = nativeParentClass?.let { cppNameOf(it) }

    companion object {
        /** Every UGameplayAbility subclass is a UObject, so its C++ name is `U` + the reflected name. */
        fun cppNameOf(scriptPath: String) = "U" + scriptPath.substringAfterLast('.')
    }
}

/** CDO values of a native ability class as seen by the editor (the compiled C++ constructor result). */
data class NativeAbilityCdo(val scriptPath: String, val cppName: String, val netExecutionPolicy: NetExecutionPolicy?, val instancingPolicy: String?, val netSecurityPolicy: String?)

class BlueprintPolicyData(
    val engineVersion: String,
    val project: String,
    /** Epoch milliseconds. */
    val extractedAt: Long,
    val abilities: List<BlueprintAbility>,
    val natives: List<NativeAbilityCdo>,
    val errors: List<String>,
    /** Where the data was read from (outside the game project). */
    val sourceFile: String? = null,
) {
    private val nativeByCpp = natives.associateBy { it.cppName }

    fun native(cppName: String): NativeAbilityCdo? = nativeByCpp[cppName]

    /** Blueprint abilities whose native ancestor chain contains [cls] (the native parent itself or one of its bases). */
    fun blueprintsDerivedFrom(cls: String, index: HeaderIndex): List<BlueprintAbility> = abilities.filter { a ->
        val n = a.nativeParentCpp ?: return@filter false
        n == cls || (index.isKnownClass(n) && cls in index.classChain(n))
    }

    companion object {
        const val SCHEMA = 1

        /** Parses the extractor output. Throws [IllegalArgumentException] on malformed input or an unknown schema. */
        fun parse(json: String, sourceFile: String? = null): BlueprintPolicyData {
            val root = MiniJson.parse(json) as? Map<*, *> ?: throw IllegalArgumentException("not a JSON object")
            val schema = (root["schema"] as? Number)?.toInt()
            require(schema == SCHEMA) { "unsupported schema $schema (expected $SCHEMA)" }
            require(root["source"] == "editor-cdo-extraction") { "unexpected source ${root["source"]}" }
            fun Map<*, *>.str(k: String) = this[k] as? String
            fun Map<*, *>.long(k: String) = (this[k] as? Number)?.toLong()
            fun policy(v: Any?) = (v as? String)?.let { PolicySemantics.parse(it) }
            val abilities = (root["abilities"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { a ->
                BlueprintAbility(
                    asset = a.str("asset") ?: "",
                    generatedClass = a.str("generatedClass") ?: "",
                    parentClass = a.str("parentClass"),
                    nativeParentClass = a.str("nativeParentClass"),
                    blueprintParents = (a["blueprintParents"] as? List<*>).orEmpty().filterIsInstance<String>(),
                    file = a.str("file"),
                    fileSize = a.long("fileSize"),
                    fileMtime = a.long("fileMtime"),
                    netExecutionPolicy = policy(a["netExecutionPolicy"]),
                    instancingPolicy = a.str("instancingPolicy"),
                    netSecurityPolicy = a.str("netSecurityPolicy"),
                    parentNetExecutionPolicy = policy(a["parentNetExecutionPolicy"]),
                    overridesNetExecutionPolicy = a["overridesNetExecutionPolicy"] as? Boolean,
                    inProject = a["inProject"] as? Boolean ?: true,
                    loaded = a["loaded"] as? Boolean ?: false,
                )
            }
            val natives = (root["nativeClasses"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().mapNotNull { n ->
                val cls = n.str("cls") ?: return@mapNotNull null
                NativeAbilityCdo(cls, n.str("cppName") ?: BlueprintAbility.cppNameOf(cls), policy(n["netExecutionPolicy"]), n.str("instancingPolicy"), n.str("netSecurityPolicy"))
            }
            return BlueprintPolicyData(
                root.str("engineVersion") ?: "?", root.str("project") ?: "?", root.long("extractedAt") ?: 0L,
                abilities, natives, (root["errors"] as? List<*>).orEmpty().map { it.toString() }, sourceFile,
            )
        }
    }
}

/**
 * Extracted data plus what changed since: [staleAssets] were modified or deleted after extraction (their values may be
 * outdated) and [unlistedChanges] counts other content files changed after extraction (possible new Blueprints).
 */
class BlueprintSnapshot(
    val data: BlueprintPolicyData,
    val staleAssets: Set<String> = emptySet(),
    val unlistedChanges: Int = 0,
    /** Other reasons the data may not match the project (wrong project, engine version...). */
    val problems: List<String> = emptyList(),
) {
    val isFresh get() = staleAssets.isEmpty() && unlistedChanges == 0 && problems.isEmpty()

    fun describeAge(nowMillis: Long = System.currentTimeMillis()): String {
        val minutes = ((nowMillis - data.extractedAt) / 60_000).coerceAtLeast(0)
        val age = when {
            minutes < 1 -> "just now"
            minutes < 120 -> "$minutes min ago"
            minutes < 48 * 60 -> "${minutes / 60} h ago"
            else -> "${minutes / (24 * 60)} days ago"
        }
        return "extracted $age with UE ${data.engineVersion}"
    }

    companion object {
        /**
         * Compares the recorded file stamps with the current files. [stat] returns (size, mtime millis) or null when the
         * file is missing.
         */
        fun check(data: BlueprintPolicyData, stat: (String) -> Pair<Long, Long>?, unlistedChanges: Int = 0, problems: List<String> = emptyList()): BlueprintSnapshot {
            val stale = HashSet<String>()
            for (a in data.abilities) {
                val f = a.file ?: continue
                val s = stat(f)
                if (s == null || s.first != a.fileSize || s.second != a.fileMtime) stale += a.asset
            }
            // A changed Blueprint parent changes the defaults its children inherit.
            val byAsset = data.abilities.associateBy { it.asset }
            for (a in data.abilities) if (a.blueprintParents.any { it in stale && byAsset.containsKey(it) }) stale += a.asset
            return BlueprintSnapshot(data, stale, unlistedChanges, problems)
        }
    }
}

/** Minimal JSON reader (objects, arrays, strings, numbers, booleans, null) for the extractor output. */
object MiniJson {
    fun parse(s: String): Any? {
        val p = P(s)
        p.ws()
        val v = p.value()
        p.ws()
        require(p.i == s.length) { "trailing data at ${p.i}" }
        return v
    }

    private class P(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun value(): Any? {
            require(i < s.length) { "unexpected end" }
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> num()
            }
        }
        fun lit(w: String, v: Any?): Any? { require(s.startsWith(w, i)) { "bad literal at $i" }; i += w.length; return v }
        fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++; ws()
            if (s[i] == '}') { i++; return m }
            while (true) {
                ws(); val k = str(); ws()
                require(s[i] == ':') { "expected ':' at $i" }; i++; ws()
                m[k] = value(); ws()
                if (s[i] == ',') { i++; continue }
                require(s[i] == '}') { "expected '}' at $i" }; i++
                return m
            }
        }
        fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++; ws()
            if (s[i] == ']') { i++; return l }
            while (true) {
                ws(); l += value(); ws()
                if (s[i] == ',') { i++; continue }
                require(s[i] == ']') { "expected ']' at $i" }; i++
                return l
            }
        }
        fun str(): String {
            require(s[i] == '"') { "expected string at $i" }
            i++
            val sb = StringBuilder()
            while (true) {
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                            'u' -> { sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        fun num(): Number {
            val st = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            val t = s.substring(st, i)
            require(t.isNotEmpty()) { "unexpected character at $st" }
            return if (t.any { it in ".eE" }) t.toDouble() else t.toLong()
        }
    }
}
