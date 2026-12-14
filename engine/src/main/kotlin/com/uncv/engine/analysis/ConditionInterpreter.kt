package com.uncv.engine.analysis

import com.uncv.engine.model.ExecSet
import com.uncv.engine.model.ExecSet.Companion.ALL
import com.uncv.engine.model.ExecSet.Companion.AUTHORITY
import com.uncv.engine.model.ExecSet.Companion.CLIENT_PROCESS
import com.uncv.engine.model.ExecSet.Companion.CAP
import com.uncv.engine.model.ExecSet.Companion.CSP
import com.uncv.engine.model.ExecSet.Companion.DS
import com.uncv.engine.model.ExecSet.Companion.LS
import com.uncv.engine.model.ExecSet.Companion.NONE
import com.uncv.engine.model.ExecSet.Companion.NOT_CLIENT
import com.uncv.engine.model.ExecSet.Companion.PROXY
import com.uncv.engine.model.ExecSet.Companion.SA
import com.uncv.engine.model.ExecSet.Companion.SERVER_PROCESS
import com.uncv.engine.parse.BinaryExpr
import com.uncv.engine.parse.CallExpr
import com.uncv.engine.parse.Expr
import com.uncv.engine.parse.LiteralExpr
import com.uncv.engine.parse.MemberExpr
import com.uncv.engine.parse.NameExpr
import com.uncv.engine.parse.NotExpr

/** Which kind of "authority" a condition depends on. They have different semantics and different caveats. */
enum class AuthorityKind {
    /** AActor::HasAuthority(), GetLocalRole()/GetRemoteRole() comparisons: the role of an actor. */
    ACTOR,
    /** GAS: FGameplayAbilityActivationInfo::ActivationMode (UGameplayAbility::HasAuthority(&ActivationInfo), ...). */
    GAS_ACTIVATION,
}

/**
 * Result of interpreting a boolean condition: sound over-approximations of the worlds in which the condition can be
 * true ([whenTrue]) and false ([whenFalse]); [typicalTrue]/[typicalFalse] narrow further to the common case (used only
 * for display with reduced confidence). For unrecognized conditions everything is [ALL].
 */
class CondResult(
    val whenTrue: ExecSet,
    val whenFalse: ExecSet,
    val notes: List<String>,
    val typicalTrue: ExecSet = whenTrue,
    val typicalFalse: ExecSet = whenFalse,
    val authority: Set<AuthorityKind> = emptySet(),
    /** ActivationMode of *this* ability's current activation when true / false (GAS only; ALL otherwise). */
    val modesTrue: ModeSet = ModeSet.ALL_MODES,
    val modesFalse: ModeSet = ModeSet.ALL_MODES,
) {
    val recognized get() = !whenTrue.isAll || !whenFalse.isAll || !modesTrue.isAll || !modesFalse.isAll
    fun negate() = CondResult(whenFalse, whenTrue, notes, typicalFalse, typicalTrue, authority, modesFalse, modesTrue)

    companion object {
        val UNKNOWN = CondResult(ALL, ALL, emptyList())
    }
}

/**
 * Maps Unreal network queries in conditions to world sets. Only well-known engine APIs are recognized; unknown
 * helpers (e.g. a project-specific `IsServer()`) are deliberately left unrecognized instead of guessed.
 *
 * Semantics were checked against UE 5.8 sources; see docs/ARCHITECTURE.md §3.1.
 *
 * @param text source text (used to inspect call arguments)
 * @param gameplayAbilityContext the enclosing class is known to derive from UGameplayAbility
 */
class ConditionInterpreter(
    private val aliases: Map<String, Expr> = emptyMap(),
    private val text: CharSequence = "",
    private val gameplayAbilityContext: Boolean = false,
) {

    companion object {
        const val AUTHORITY_CAVEAT =
            "Actor authority ≠ Server: a client also has authority over actors it spawned locally or that are not replicated."
        const val GAS_AUTHORITY_CAVEAT =
            "GAS ActivationMode == Authority is always the case on the server. On a client it only happens if the " +
                "ability system's OwnerActor is locally authoritative (client-spawned or not replicated), or if the " +
                "ActivationInfo was default-constructed (ability not activated). Local-predicted client activations are " +
                "Predicting/Confirmed, i.e. the false branch."
        private const val DEDICATED_PIE_NOTE =
            "IsRunningDedicatedServer() is false for the PIE dedicated-server instance, so its false branch is not narrowed."
        private const val GAS_NOTE =
            "GAS activation authority: checks FGameplayAbilityActivationInfo::ActivationMode, set from the ASC OwnerActor's role when the ability is activated — not the role of the avatar actor."
        private const val ASC_NOTE =
            "IsOwnerActorAuthoritative() is !IsNetSimulating(); this assumes the AbilitySystemComponent is replicated (the standard setup)."
        private const val OTHER_ACTOR_NOTE =
            "The role check targets another object, so it only tells which process this is, not this actor's role."

        /** Accessors whose result is treated as the same actor as the calling code (component owner, ability avatar). */
        private val SELF_ACCESSORS = setOf("GetOwner", "GetOwningActor", "GetOwnerActor", "GetOwningActorFromActorInfo", "GetAvatarActorFromActorInfo")

        private val LOCAL_ROLE_CALLS = setOf("GetLocalRole", "GetOwnerRole")
        private val REMOTE_ROLE_CALLS = setOf("GetRemoteRole")

        // ENetRole: ROLE_None=0, ROLE_SimulatedProxy=1, ROLE_AutonomousProxy=2, ROLE_Authority=3
        private val ROLE_INDEX = mapOf("ROLE_None" to 0, "ROLE_SimulatedProxy" to 1, "ROLE_AutonomousProxy" to 2, "ROLE_Authority" to 3)
        private val LOCAL_ROLE_SETS = arrayOf(NONE, CSP, CAP, AUTHORITY)
        // Remote role None/Simulated/Autonomous => we are the authoritative copy; remote Authority => we are a proxy.
        private val REMOTE_ROLE_SETS = arrayOf(AUTHORITY, AUTHORITY, AUTHORITY, PROXY)

        // ENetMode: NM_Standalone=0, NM_DedicatedServer=1, NM_ListenServer=2, NM_Client=3
        private val NETMODE_INDEX = mapOf("NM_Standalone" to 0, "NM_DedicatedServer" to 1, "NM_ListenServer" to 2, "NM_Client" to 3)
        private val NETMODE_SETS = arrayOf(SA, DS, LS, CLIENT_PROCESS)

        private val ACTIVATION_MODES = setOf("Authority", "NonAuthority", "Predicting", "Confirmed", "Rejected")
    }

    private enum class Query { LOCAL_ROLE, REMOTE_ROLE, NET_MODE, ACTIVATION_MODE }

    fun interpret(e: Expr?): CondResult = interpret(e, 0)

    private fun interpret(e: Expr?, depth: Int): CondResult {
        if (e == null || depth > 6) return CondResult.UNKNOWN
        return when (e) {
            is NotExpr -> interpret(e.operand, depth + 1).negate()
            is BinaryExpr -> interpretBinary(e, depth)
            is CallExpr -> interpretCall(e)
            is NameExpr -> {
                val alias = aliasOf(e)
                if (alias != null) interpret(alias, depth + 1) else CondResult.UNKNOWN
            }
            else -> CondResult.UNKNOWN
        }
    }

    private fun aliasOf(e: Expr): Expr? = if (e is NameExpr && e.parts.size == 1) aliases[e.last] else null

    private fun interpretBinary(e: BinaryExpr, depth: Int): CondResult {
        when (e.op) {
            "&&" -> {
                val a = interpret(e.left, depth + 1); val b = interpret(e.right, depth + 1)
                return CondResult(
                    a.whenTrue and b.whenTrue, a.whenFalse or b.whenFalse, a.notes + b.notes,
                    a.typicalTrue and b.typicalTrue, a.typicalFalse or b.typicalFalse, a.authority + b.authority,
                    a.modesTrue and b.modesTrue, a.modesFalse or b.modesFalse,
                )
            }
            "||" -> {
                val a = interpret(e.left, depth + 1); val b = interpret(e.right, depth + 1)
                return CondResult(
                    a.whenTrue or b.whenTrue, a.whenFalse and b.whenFalse, a.notes + b.notes,
                    a.typicalTrue or b.typicalTrue, a.typicalFalse and b.typicalFalse, a.authority + b.authority,
                    a.modesTrue or b.modesTrue, a.modesFalse and b.modesFalse,
                )
            }
            "==", "!=", "<", "<=", ">", ">=" -> {
                // `X == true`, `false != X`
                boolLiteral(e.right)?.let { lit -> return eqBool(interpret(e.left, depth + 1), lit, e.op) ?: CondResult.UNKNOWN }
                boolLiteral(e.left)?.let { lit -> return eqBool(interpret(e.right, depth + 1), lit, e.op) ?: CondResult.UNKNOWN }
                return compareEnum(e.left, e.op, e.right) ?: compareEnum(e.right, flip(e.op), e.left) ?: CondResult.UNKNOWN
            }
        }
        return CondResult.UNKNOWN
    }

    private fun boolLiteral(e: Expr): Boolean? = (e as? LiteralExpr)?.text?.let { if (it == "true") true else if (it == "false") false else null }

    private fun eqBool(r: CondResult, lit: Boolean, op: String): CondResult? = when (op) {
        "==" -> if (lit) r else r.negate()
        "!=" -> if (lit) r.negate() else r
        else -> null
    }

    private fun flip(op: String) = when (op) { "<" -> ">"; ">" -> "<"; "<=" -> ">="; ">=" -> "<="; else -> op }

    /** `<query> op <constant>` for ENetRole / ENetMode / EGameplayAbilityActivationMode. */
    private fun compareEnum(queryExpr: Expr, op: String, constExpr: Expr): CondResult? {
        val q = aliasOf(queryExpr) ?: queryExpr
        val query = queryKind(q) ?: return null
        val constName = (constExpr as? NameExpr)?.last ?: return null
        if (query == Query.ACTIVATION_MODE) {
            if (constName !in ACTIVATION_MODES || (op != "==" && op != "!=")) return null
            val eq = activationModeIs(constName, isCurrentActivationInfo((q as MemberExpr).receiver))
            return if (op == "==") eq else eq.negate()
        }
        val (index, sets) = when (query) {
            Query.LOCAL_ROLE -> (ROLE_INDEX[constName] ?: return null) to LOCAL_ROLE_SETS
            Query.REMOTE_ROLE -> (ROLE_INDEX[constName] ?: return null) to REMOTE_ROLE_SETS
            else -> (NETMODE_INDEX[constName] ?: return null) to NETMODE_SETS
        }
        // ROLE_None for the local role is a transient state (not yet initialized / being torn down): don't model it.
        if (query == Query.LOCAL_ROLE && index == 0 && op in setOf("==", "!=")) return null
        var whenTrue = NONE
        var whenFalse = NONE
        for (v in sets.indices) {
            val holds = when (op) {
                "==" -> v == index; "!=" -> v != index
                "<" -> v < index; "<=" -> v <= index
                ">" -> v > index; ">=" -> v >= index
                else -> return null
            }
            if (holds) whenTrue = whenTrue or sets[v] else whenFalse = whenFalse or sets[v]
        }
        if (query == Query.LOCAL_ROLE) {
            // ROLE_None may occur transiently; keep both sides sound by not narrowing below what the other side allows.
            if (whenTrue.isEmpty || whenFalse.isEmpty) return null
        }
        if (query == Query.NET_MODE) return CondResult(whenTrue, whenFalse, emptyList())
        val call = q as? CallExpr
        return if (call != null) roleFact(call, whenTrue, whenFalse, emptyList())
        else CondResult(whenTrue, whenFalse, emptyList(), authority = setOf(AuthorityKind.ACTOR))
    }

    /**
     * `ActivationMode == <mode>`: the server always activates with Authority (OwnerActor is authoritative there);
     * every other mode is client-side (NonAuthority, Predicting, Confirmed, Rejected).
     */
    private fun activationModeIs(mode: String, current: Boolean): CondResult {
        if (mode == "Authority") return gasAuthority(current)
        val m = ModeSet.of(mode) ?: ModeSet.ALL_MODES
        return CondResult(
            CLIENT_PROCESS, ALL, listOf(GAS_NOTE), authority = setOf(AuthorityKind.GAS_ACTIVATION),
            modesTrue = if (current) m else ModeSet.ALL_MODES,
            modesFalse = if (current) !m else ModeSet.ALL_MODES,
        )
    }

    private fun gasAuthority(current: Boolean) = CondResult(
        whenTrue = AUTHORITY, whenFalse = CLIENT_PROCESS, notes = listOf(GAS_NOTE),
        typicalTrue = NOT_CLIENT, typicalFalse = CLIENT_PROCESS, authority = setOf(AuthorityKind.GAS_ACTIVATION),
        modesTrue = if (current) ModeSet.AUTHORITY_MODE else ModeSet.ALL_MODES,
        modesFalse = if (current) !ModeSet.AUTHORITY_MODE else ModeSet.ALL_MODES,
    )

    /**
     * Whether an expression denotes the current ability's activation info: `ActivationInfo`, `CurrentActivationInfo`,
     * `GetCurrentActivationInfo()`, `GetCurrentActivationInfoRef()`, `&ActivationInfo` (not `Spec->ActivationInfo`).
     */
    private fun isCurrentActivationInfo(e: Expr): Boolean = when (e) {
        is NameExpr -> e.parts.size == 1 && e.last.contains("ActivationInfo")
        is CallExpr -> e.callee is NameExpr && (e.name == "GetCurrentActivationInfo" || e.name == "GetCurrentActivationInfoRef")
        else -> false
    }

    /** `HasAuthority(&ActivationInfo)` called on this ability with an argument naming its own activation info. */
    private fun currentActivationArg(call: CallExpr): Boolean {
        if (!isSelfReceiver(call) || call.args.size != 1) return false
        val arg = argText(call.args[0]).replace(" ", "")
        return arg == "&ActivationInfo" || arg == "&CurrentActivationInfo" || arg == "&GetCurrentActivationInfoRef()" ||
            arg == "ActivationInfo" || arg == "&GetCurrentActivationInfo()"
    }

    private fun queryKind(e: Expr): Query? = when (e) {
        is CallExpr -> when (e.name) {
            in LOCAL_ROLE_CALLS -> if (e.args.isEmpty()) Query.LOCAL_ROLE else null
            in REMOTE_ROLE_CALLS -> if (e.args.isEmpty()) Query.REMOTE_ROLE else null
            "GetNetMode" -> Query.NET_MODE
            else -> null
        }
        // Deprecated direct member access (UE4): `Role == ROLE_Authority`, `RemoteRole == ...`
        is NameExpr -> when (e.parts.singleOrNull()) { "Role" -> Query.LOCAL_ROLE; "RemoteRole" -> Query.REMOTE_ROLE; else -> null }
        is MemberExpr -> when (e.name) {
            "Role" -> Query.LOCAL_ROLE
            "RemoteRole" -> Query.REMOTE_ROLE
            "ActivationMode" -> Query.ACTIVATION_MODE
            else -> null
        }
        else -> null
    }

    /**
     * Role facts are about a specific actor. Facts about *this* actor (or the actor that owns this component /
     * ability) map directly onto our world set. Facts about any other object only tell us about the process:
     * another actor having authority says nothing (clients have authority over local actors); another actor being
     * a proxy means we are in a client process.
     */
    private fun isSelfReceiver(call: CallExpr): Boolean {
        val callee = call.callee
        if (callee is NameExpr) return true
        if (callee !is MemberExpr) return false
        val receiver = callee.receiver
        if (receiver is NameExpr && receiver.parts.singleOrNull() == "this") return true
        if (receiver is CallExpr && receiver.name in SELF_ACCESSORS && receiver.args.isEmpty()) {
            val inner = receiver.callee
            return inner is NameExpr || (inner is MemberExpr && (inner.receiver as? NameExpr)?.parts?.singleOrNull() == "this")
        }
        return false
    }

    private fun projectToProcess(s: ExecSet): ExecSet =
        (s and NOT_CLIENT) or (if (s.intersects(CLIENT_PROCESS)) CLIENT_PROCESS else NONE)

    private fun roleFact(call: CallExpr, whenTrue: ExecSet, whenFalse: ExecSet, notes: List<String>): CondResult =
        roleFact(call, CondResult(whenTrue, whenFalse, notes, authority = setOf(AuthorityKind.ACTOR)))

    private fun roleFact(call: CallExpr, r: CondResult): CondResult =
        if (isSelfReceiver(call)) r
        else {
            // A fact about another object only constrains the process; its "typical" narrowing does not carry over.
            val t = projectToProcess(r.whenTrue)
            val f = projectToProcess(r.whenFalse)
            CondResult(t, f, r.notes + OTHER_ACTOR_NOTE, t, f, r.authority)
        }

    /** `HasAuthorityOrPredictionKey(ActorInfo, &ActivationInfo)` on this ability. */
    private fun currentActivationArg2(call: CallExpr): Boolean {
        if (!isSelfReceiver(call)) return false
        val arg = argText(call.args[1]).replace(" ", "")
        return arg == "&ActivationInfo" || arg == "&CurrentActivationInfo" || arg == "&GetCurrentActivationInfoRef()"
    }

    private fun argText(e: Expr): String =
        if (e.start in 0..e.end && e.end <= text.length) text.subSequence(e.start, e.end).toString() else ""

    private fun interpretCall(e: CallExpr): CondResult {
        val name = e.name ?: return CondResult.UNKNOWN
        val qualifier = e.qualifier
        return when (name) {
            "HasAuthority" -> when {
                // AActor::HasAuthority() == (GetLocalRole() == ROLE_Authority)
                e.args.isEmpty() -> roleFact(e, AUTHORITY, PROXY, emptyList())
                // UGameplayAbility::HasAuthority(const FGameplayAbilityActivationInfo*) == (ActivationMode == Authority).
                // Only when the argument is an activation info or we are inside a gameplay ability; any other
                // one-argument HasAuthority overload is not guessed.
                e.args.size == 1 && (argText(e.args[0]).contains("ActivationInfo") || gameplayAbilityContext) -> roleFact(e, gasAuthority(currentActivationArg(e)))
                else -> CondResult.UNKNOWN
            }
            // UGameplayAbility::K2_HasAuthority() == HasAuthority(&CurrentActivationInfo)
            "K2_HasAuthority" -> if (e.args.isEmpty()) roleFact(e, gasAuthority(isSelfReceiver(e))) else CondResult.UNKNOWN
            // UAbilitySystemComponent::HasAuthorityOrPredictionKey: Authority mode || CanPredict(). False => a client
            // without a prediction window (mode is not Authority). True says nothing.
            "HasAuthorityOrPredictionKey" -> CondResult(
                ALL, CLIENT_PROCESS, listOf(GAS_NOTE), authority = setOf(AuthorityKind.GAS_ACTIVATION),
                modesFalse = if (e.args.size == 2 && currentActivationArg2(e)) !ModeSet.AUTHORITY_MODE else ModeSet.ALL_MODES,
            )
            // UGameplayAbility/UAbilityTask::IsPredictingClient: !OwnerActor authority && locally controlled && (LocalPredicted || ServerInitiated).
            // Owner not authoritative => ActivationInfo(OwnerActor) was NonAuthority, i.e. the mode is not Authority.
            "IsPredictingClient" -> if (e.args.isEmpty()) roleFact(
                e, CondResult(PROXY, ALL, listOf(GAS_NOTE), authority = setOf(AuthorityKind.GAS_ACTIVATION),
                    modesTrue = if (isSelfReceiver(e)) !ModeSet.AUTHORITY_MODE else ModeSet.ALL_MODES),
            ) else CondResult.UNKNOWN
            // UGameplayAbility/UAbilityTask::IsForRemoteClient: OwnerActor authority && !locally controlled (typically the server side of a remote player)
            "IsForRemoteClient" -> if (e.args.isEmpty()) roleFact(
                e, CondResult(AUTHORITY, ALL, listOf(GAS_NOTE), typicalTrue = SERVER_PROCESS, authority = setOf(AuthorityKind.GAS_ACTIVATION),
                    modesTrue = if (isSelfReceiver(e)) ModeSet.AUTHORITY_MODE else ModeSet.ALL_MODES),
            ) else CondResult.UNKNOWN
            // UAbilitySystemComponent::IsOwnerActorAuthoritative() == !IsNetSimulating()
            "IsOwnerActorAuthoritative" -> roleFact(e, AUTHORITY, PROXY, listOf(ASC_NOTE))
            "IsNetMode" -> {
                val c = (e.args.singleOrNull() as? NameExpr)?.last
                val idx = c?.let { NETMODE_INDEX[it] } ?: return CondResult.UNKNOWN
                CondResult(NETMODE_SETS[idx], !NETMODE_SETS[idx], emptyList())
            }
            "IsRunningDedicatedServer" -> CondResult(DS, ALL, listOf(DEDICATED_PIE_NOTE))
            "IsRunningClientOnly" -> CondResult(CLIENT_PROCESS, ALL, emptyList())
            // UActorComponent::IsNetSimulating(): replicated && owner role != Authority
            "IsNetSimulating" -> roleFact(e, PROXY, ALL, emptyList())
            // These return false when the world context is invalid, so their false branch is not narrowed.
            "IsServer" -> if ("UKismetSystemLibrary" in qualifier) CondResult(NOT_CLIENT, ALL, emptyList()) else CondResult.UNKNOWN
            "IsDedicatedServer" -> if ("UKismetSystemLibrary" in qualifier) CondResult(DS, ALL, emptyList()) else CondResult.UNKNOWN
            "IsStandalone" -> if ("UKismetSystemLibrary" in qualifier) CondResult(SA, ALL, emptyList()) else CondResult.UNKNOWN
            else -> CondResult.UNKNOWN
        }
    }
}
