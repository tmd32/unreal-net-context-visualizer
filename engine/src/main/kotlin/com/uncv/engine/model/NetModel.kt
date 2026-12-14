package com.uncv.engine.model

/** What the visualizer displays. */
enum class NetContext(val label: String) {
    SERVER("Server"), CLIENT("Client"), BOTH("Both"), UNKNOWN("Unknown")
}

enum class Confidence(val label: String) { HIGH("High"), MEDIUM("Medium"), LOW("Low") }

/** The less certain of two confidences. */
fun weaker(a: Confidence, b: Confidence): Confidence = if (a.ordinal >= b.ordinal) a else b

/**
 * Abstract domain: the set of "execution worlds" a piece of code may run in. A world combines the process net mode
 * with the local role of the actor the code is about. Only combinations that occur in standard Unreal networking
 * are modeled:
 *
 *  - [SA]  standalone process (no networking, actor has authority)
 *  - [DS]  dedicated server process (authority)
 *  - [LS]  listen server process (authority)
 *  - [CA]  client process, actor has authority (client-spawned / non-replicated actor)
 *  - [CAP] client process, autonomous proxy (locally controlled replicated actor)
 *  - [CSP] client process, simulated proxy
 *
 * Conditions narrow this set; [ALL] means "no information".
 */
@JvmInline
value class ExecSet(val bits: Int) {
    infix fun and(o: ExecSet) = ExecSet(bits and o.bits)
    infix fun or(o: ExecSet) = ExecSet(bits or o.bits)
    operator fun not() = ExecSet(ALL.bits and bits.inv())
    operator fun contains(o: ExecSet) = (bits and o.bits) == o.bits
    fun intersects(o: ExecSet) = (bits and o.bits) != 0
    val isEmpty get() = bits == 0
    val isAll get() = bits == ALL.bits

    override fun toString(): String =
        if (isEmpty) "{}" else NAMES.filter { (s, _) -> intersects(s) }.joinToString(",", "{", "}") { it.second }

    companion object {
        val NONE = ExecSet(0)
        val SA = ExecSet(1)
        val DS = ExecSet(2)
        val LS = ExecSet(4)
        val CA = ExecSet(8)
        val CAP = ExecSet(16)
        val CSP = ExecSet(32)
        val ALL = ExecSet(63)

        val SERVER_PROCESS = DS or LS
        val CLIENT_PROCESS = CA or CAP or CSP
        val PROXY = CAP or CSP
        val AUTHORITY = SA or DS or LS or CA
        /** Net mode < NM_Client: standalone, dedicated or listen server. */
        val NOT_CLIENT = SA or DS or LS

        private val NAMES = listOf(SA to "Standalone", DS to "DedicatedServer", LS to "ListenServer", CA to "Client(Authority)", CAP to "Client(AutonomousProxy)", CSP to "Client(SimulatedProxy)")
    }
}

/**
 * GAS_POLICY = NetExecutionPolicy facts from C++, BLUEPRINT = facts extracted from Blueprint class default objects in the
 * Unreal Editor (not runtime observations), ACTIVATION = activation requests / paths, INDIRECT = AbilityTask / delegate /
 * timer callback paths, UNDETERMINED = factors static analysis could not decide.
 */
enum class EvidenceKind { RPC, REP_NOTIFY, CLASS_RULE, CONDITION, EARLY_EXIT, LAMBDA, CALL_SITE, GAS_POLICY, BLUEPRINT, ACTIVATION, INDIRECT, UNDETERMINED, CAVEAT }

/**
 * One reason contributing to a region's classification.
 * [line] is a 0-based line in the analyzed file; [location] is a display string for another file ("MyActor.h:42");
 * [targetPath]/[targetLine] (0-based) allow navigating to that other file.
 */
data class Evidence(
    val kind: EvidenceKind,
    val text: String,
    val line: Int? = null,
    val location: String? = null,
    val targetPath: String? = null,
    val targetLine: Int? = null,
)

enum class RegionKind { FUNCTION, BRANCH, AFTER_GUARD, LAMBDA }

/** Final, display-ready result for a source range. Offsets are document offsets; lines are 0-based, inclusive. */
data class Region(
    val startOffset: Int,
    val endOffset: Int,
    val kind: RegionKind,
    val context: NetContext,
    val confidence: Confidence,
    /** One-line headline, e.g. "Server — UFUNCTION(Server) RPC implementation". */
    val title: String,
    val evidence: List<Evidence>,
    /** Debug representation of the possible world set. */
    val worlds: String,
    /** The decisive reason in a few words (the part of [title] after the context). */
    val keyCondition: String = "",
    /** Why the confidence is what it is. */
    val confidenceReason: String = "",
    /**
     * True when the classification used at least one Authority / Role / GAS activation condition (as opposed to
     * entry rules or net-mode checks only). Used by the "Authority / Non-Authority" display filter.
     */
    val authorityConditional: Boolean = false,
    /** Representation of the typical world set (may equal [worlds]). */
    val typicalWorlds: String = "",
    /** GAS NetExecutionPolicy governing this code ("" when not inside an ability activation). */
    val gasPolicy: String = "",
    /** Possible GAS ActivationModes of the running instance ("" when unknown / not GAS). */
    val activationModes: String = "",
    /** Where the GAS policy facts come from, e.g. "C++ static + Blueprint CDO" ("" when not GAS). */
    val policySource: String = "",
)
