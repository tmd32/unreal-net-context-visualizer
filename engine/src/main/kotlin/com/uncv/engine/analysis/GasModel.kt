package com.uncv.engine.analysis

import com.uncv.engine.model.ExecSet
import com.uncv.engine.model.ExecSet.Companion.ALL
import com.uncv.engine.model.ExecSet.Companion.AUTHORITY
import com.uncv.engine.model.ExecSet.Companion.NOT_CLIENT
import com.uncv.engine.model.ExecSet.Companion.PROXY

/**
 * EGameplayAbilityNetExecutionPolicy (GameplayAbilityTypes.h:59-76, UE 5.8). [ordinal] matches the enum value:
 * LocalPredicted = 0 is the effective default because UGameplayAbility's constructor never assigns NetExecutionPolicy
 * (GameplayAbility.cpp, ctor) and UObject memory is zero-initialized.
 */
enum class NetExecutionPolicy { LocalPredicted, LocalOnly, ServerInitiated, ServerOnly }

/**
 * FGameplayAbilityActivationInfo::ActivationMode as a set (bit per EGameplayAbilityActivationMode value).
 * Kept separate from the world set: GAS activation authority is not actor authority.
 */
@JvmInline
value class ModeSet(val bits: Int) {
    infix fun and(o: ModeSet) = ModeSet(bits and o.bits)
    infix fun or(o: ModeSet) = ModeSet(bits or o.bits)
    operator fun not() = ModeSet(ALL_MODES.bits and bits.inv())
    val isEmpty get() = bits == 0
    val isAll get() = bits == ALL_MODES.bits

    override fun toString(): String =
        if (isAll) "any" else NAMES.filter { (b, _) -> bits and b != 0 }.joinToString(", ", "{", "}") { it.second }

    companion object {
        val AUTHORITY_MODE = ModeSet(1)
        val NON_AUTHORITY = ModeSet(2)
        val PREDICTING = ModeSet(4)
        val CONFIRMED = ModeSet(8)
        val REJECTED = ModeSet(16)
        val ALL_MODES = ModeSet(31)
        val NONE = ModeSet(0)
        private val NAMES = listOf(1 to "Authority", 2 to "NonAuthority", 4 to "Predicting", 8 to "Confirmed", 16 to "Rejected")

        fun of(name: String): ModeSet? = when (name) {
            "Authority" -> AUTHORITY_MODE
            "NonAuthority" -> NON_AUTHORITY
            "Predicting" -> PREDICTING
            "Confirmed" -> CONFIRMED
            "Rejected" -> REJECTED
            else -> null
        }
    }
}

/**
 * What a policy implies for code running in `ActivateAbility` of an activated instance, per UE 5.8
 * UAbilitySystemComponent::TryActivateAbility / InternalTryActivateAbility / ClientActivateAbilitySucceed_Internal.
 *
 * [possible] stays sound (it includes unusual setups such as an ASC whose avatar is authoritative on a client);
 * [typical] is the standard setup (replicated ASC owner, owning client with a PlayerController).
 */
class PolicySemantics(
    val policy: NetExecutionPolicy,
    val possible: ExecSet,
    val typical: ExecSet,
    val modes: ModeSet,
    /** Whether the policy alone constrains the side (LocalOnly does not: it follows local control). */
    val constrainsSide: Boolean,
    val summary: String,
    val instances: String,
) {
    companion object {
        fun of(p: NetExecutionPolicy): PolicySemantics = when (p) {
            NetExecutionPolicy.LocalPredicted -> PolicySemantics(
                p, ALL, NOT_CLIENT or PROXY,
                ModeSet.AUTHORITY_MODE or ModeSet.PREDICTING or ModeSet.CONFIRMED or ModeSet.REJECTED,
                true,
                "LocalPredicted Ability",
                "Two separate instances in the standard setup: the owning client runs a predicted instance " +
                    "(ActivationMode Predicting, later Confirmed or Rejected) and the server runs the authoritative instance " +
                    "(ActivationMode Authority). A listen-server host, standalone game or server-side AI runs it once with Authority.",
            )
            NetExecutionPolicy.ServerInitiated -> PolicySemantics(
                p, ALL, NOT_CLIENT or PROXY,
                ModeSet.AUTHORITY_MODE or ModeSet.CONFIRMED or ModeSet.REJECTED,
                true,
                "ServerInitiated Ability",
                "The server activates first (ActivationMode Authority); the engine then tells the owning client to run " +
                    "its own, non-predicted instance (ClientActivateAbilitySucceed → ActivationMode Confirmed). Client requests " +
                    "are forwarded to the server first.",
            )
            NetExecutionPolicy.ServerOnly -> PolicySemantics(
                p, NOT_CLIENT or ExecSet.CA, NOT_CLIENT, ModeSet.AUTHORITY_MODE,
                true,
                "ServerOnly Ability",
                "Runs only where the activating role is Authority (the server); client requests are forwarded to the " +
                    "server and no client instance runs. ActivationMode is Authority.",
            )
            NetExecutionPolicy.LocalOnly -> PolicySemantics(
                p, ALL, ALL, ModeSet.AUTHORITY_MODE or ModeSet.NON_AUTHORITY,
                false,
                "LocalOnly Ability",
                "Runs only on the machine that locally controls the owner: the owning client for players " +
                    "(ActivationMode NonAuthority with a replicated owner), or the server for a listen-server host or AI " +
                    "(Authority). The side cannot be decided from the policy alone.",
            )
        }

        fun parse(name: String): NetExecutionPolicy? = NetExecutionPolicy.entries.firstOrNull { it.name == name }
    }
}

enum class PolicyAssignmentKind {
    /** Top-level statement of a constructor. */
    CONSTRUCTOR,
    /** Inside an if / loop / lambda of a constructor. */
    CONSTRUCTOR_CONDITIONAL,
    /** In a non-constructor member function: the policy can change at runtime. */
    RUNTIME,
}

/** `NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::X;` seen in [owner]. [value] is null when not a known enumerator. */
data class PolicyFact(
    val owner: String,
    val value: NetExecutionPolicy?,
    val kind: PolicyAssignmentKind,
    val path: String?,
    val fileName: String,
    val line: Int,
)

sealed class PolicyResolution {
    /** Not (known to be) a UGameplayAbility. */
    object NotAbility : PolicyResolution()
    /** Policy assigned in a C++ constructor of [sourceClass] (possibly an ancestor), or fixed by an engine class. */
    data class Explicit(val policy: NetExecutionPolicy, val sourceClass: String, val fact: PolicyFact?) : PolicyResolution()
    /** No assignment in the known class chain: the engine default (LocalPredicted) applies to C++. */
    data class Default(val policy: NetExecutionPolicy) : PolicyResolution()
    /** The policy cannot be determined statically. */
    data class Unresolved(val reasons: List<String>) : PolicyResolution()
}

/**
 * Resolves the NetExecutionPolicy of ability classes from constructor assignments across header and source files.
 * Engine ability classes with known constructors (UE 5.8) are built in.
 */
class GasPolicyIndex(
    facts: Collection<PolicyFact>,
    val index: HeaderIndex,
    /** Blueprint CDO policies extracted in the Unreal Editor, if available. */
    val blueprints: BlueprintSnapshot? = null,
) {
    companion object {
        /** UE 5.8: UGameplayAbility (no assignment → LocalPredicted), GameplayAbility_Montage.cpp:19, GameplayAbility_CharacterJump.cpp:17. */
        val ENGINE_ABILITY_POLICIES: Map<String, NetExecutionPolicy?> = mapOf(
            "UGameplayAbility" to null,
            "UGameplayAbility_Montage" to NetExecutionPolicy.ServerInitiated,
            "UGameplayAbility_CharacterJump" to NetExecutionPolicy.LocalPredicted,
        )
    }

    private val byClass: Map<String, List<PolicyFact>> = facts.groupBy { it.owner }
    private val cache = HashMap<String, PolicyResolution>()

    val isEmpty get() = byClass.isEmpty()

    fun isAbility(cls: String): Boolean = index.classChain(cls).any { it in ENGINE_ABILITY_POLICIES }

    fun resolve(cls: String): PolicyResolution = synchronized(cache) { cache.getOrPut(cls) { compute(cls) } }

    private fun compute(cls: String): PolicyResolution {
        val chain = index.classChain(cls)
        if (chain.none { it in ENGINE_ABILITY_POLICIES }) return PolicyResolution.NotAbility
        // A runtime assignment anywhere in the chain makes the policy of instances unpredictable.
        val runtime = chain.flatMap { byClass[it].orEmpty() }.filter { it.kind == PolicyAssignmentKind.RUNTIME }
        if (runtime.isNotEmpty()) {
            return PolicyResolution.Unresolved(runtime.map { "NetExecutionPolicy is assigned outside a constructor in ${it.owner} (${it.fileName}:${it.line + 1}): it can change at runtime." })
        }
        for (c in chain) {
            val here = byClass[c].orEmpty()
            if (here.isNotEmpty()) {
                val conditional = here.filter { it.kind == PolicyAssignmentKind.CONSTRUCTOR_CONDITIONAL }
                if (conditional.isNotEmpty()) {
                    return PolicyResolution.Unresolved(conditional.map { "NetExecutionPolicy is assigned conditionally in the $c constructor (${it.fileName}:${it.line + 1})." })
                }
                val values = here.map { it.value }.distinct()
                if (values.size != 1 || values[0] == null) {
                    return PolicyResolution.Unresolved(listOf("$c assigns different or unrecognized NetExecutionPolicy values (${here.joinToString { "${it.fileName}:${it.line + 1}" }})."))
                }
                return PolicyResolution.Explicit(values[0]!!, c, here.first())
            }
            if (c in ENGINE_ABILITY_POLICIES) {
                val engine = ENGINE_ABILITY_POLICIES.getValue(c)
                return if (engine != null) PolicyResolution.Explicit(engine, c, null) else PolicyResolution.Default(NetExecutionPolicy.LocalPredicted)
            }
        }
        return PolicyResolution.NotAbility
    }
}
