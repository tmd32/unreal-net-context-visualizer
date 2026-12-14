package com.uncv.engine.analysis

import com.uncv.engine.model.Confidence
import com.uncv.engine.model.Evidence
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.ExecSet
import com.uncv.engine.model.ExecSet.Companion.ALL
import com.uncv.engine.model.ExecSet.Companion.CLIENT_PROCESS
import com.uncv.engine.model.ExecSet.Companion.DS
import com.uncv.engine.model.ExecSet.Companion.LS
import com.uncv.engine.model.ExecSet.Companion.NOT_CLIENT
import com.uncv.engine.model.ExecSet.Companion.PROXY
import com.uncv.engine.model.ExecSet.Companion.SA
import com.uncv.engine.model.weaker

/** Entry knowledge for a function. [possible] is sound; [typical] is the intended / common case. */
class EntryRule(
    val possible: ExecSet,
    val typical: ExecSet,
    val cap: Confidence,
    val headline: String,
    val evidence: List<Evidence>,
    /** Shown when the displayed context relies on [typical] rather than [possible]. */
    val typicalNote: String?,
    /** False when the rule documents facts but does not constrain the side (LocalOnly, undetermined policy). */
    val constrains: Boolean = true,
    /** GAS: policy name and possible ActivationModes of the activated instance. */
    val gasPolicy: String = "",
    val gasModes: ModeSet = ModeSet.ALL_MODES,
    /** GAS: where the policy facts come from ("C++ static", "C++ static + Blueprint CDO", ...). */
    val policySource: String = "",
)

/** Optional GAS knowledge for entry rules. */
class GasContext(val policies: GasPolicyIndex, val requests: List<ActivationRequest>, val unlinkedRequests: Int)

/** Rules that fix a function's entry context from its declaration (RPC, RepNotify, game-mode class, GAS policy). */
class EntryRules(private val index: UnrealSymbolIndex, private val gas: GasContext? = null) {
    companion object {
        val GAME_MODE_BASES = setOf("AGameModeBase", "AGameMode", "AGameSession")
        private const val MAX_REQUESTS = 8
        private const val MAX_BLUEPRINTS = 12
    }

    fun ruleFor(owner: String?, name: String, defLine: Int, path: String?): EntryRule? {
        if (gas != null && owner != null && name == "ActivateAbility") gasRule(owner, defLine)?.let { return it }
        index.findRpcImplementation(owner, name)?.let { return rpcRule(it, defLine) }
        index.findRpcValidation(owner, name)?.let { lookup ->
            if (lookup.rpc.kind == RpcKind.SERVER) {
                val rpc = lookup.rpc
                val ev = mutableListOf(rpcEvidence(rpc, "Validation of UFUNCTION(${rpc.specifiers.joinToString(", ")}) ${rpc.className}::${rpc.functionName} — runs on the server before ${rpc.implName}", defLine))
                if (!lookup.exactClassMatch) ev += nameOnlyCaveat(owner)
                return EntryRule(NOT_CLIENT, NOT_CLIENT, if (lookup.exactClassMatch) Confidence.HIGH else Confidence.MEDIUM, "Server RPC validation (_Validate)", ev, null)
            }
        }
        index.findRepNotify(owner, name)?.let { lookup ->
            val i = lookup.info
            val ev = mutableListOf(
                Evidence(EvidenceKind.REP_NOTIFY, "RepNotify for UPROPERTY(ReplicatedUsing = ${i.functionName}) ${i.className}::${i.propertyName}", defLine, i.location, i.path, i.line),
            )
            if (!lookup.exactClassMatch) ev += nameOnlyCaveat(owner)
            return EntryRule(
                possible = ALL, typical = PROXY, cap = Confidence.MEDIUM,
                headline = "RepNotify (OnRep) — called when a replicated value arrives",
                evidence = ev,
                typicalNote = "In C++ the engine calls RepNotify automatically only on clients that receive the replicated value. The server runs it only if code calls it explicitly (a common pattern for listen servers).",
            )
        }
        if (owner != null) {
            index.findBaseIn(owner, GAME_MODE_BASES)?.let { base ->
                val ev = listOf(
                    Evidence(EvidenceKind.CLASS_RULE, "Member of $owner, which derives from $base", defLine, targetPath = path, targetLine = defLine),
                    Evidence(EvidenceKind.CAVEAT, "$base instances exist only on the server (or in standalone). Static functions or class-default-object access can still run elsewhere."),
                )
                return EntryRule(NOT_CLIENT, NOT_CLIENT, Confidence.MEDIUM, "Game mode member ($base exists only on the server)", ev, null)
            }
        }
        return null
    }

    /**
     * `ActivateAbility` of a UGameplayAbility subclass: the entry follows the class's NetExecutionPolicy (UE 5.8
     * semantics in [PolicySemantics]). Confidence is capped because a Blueprint subclass can override the policy
     * (UPROPERTY EditDefaultsOnly) and ownership / replication of the ASC owner is not analyzed.
     */
    /**
     * The policies `ActivateAbility` of [owner] can run under: [owner]'s own policy (unless it is Abstract and the
     * Blueprint extraction lists its concrete subclasses), the policies of its C++ subclasses (they inherit or reach it
     * through `Super::ActivateAbility`) and, when extracted, the CDO policies of its Blueprint subclasses.
     * Several policies => the union of their semantics (sound, possibly Both).
     */
    private fun gasRule(owner: String, defLine: Int): EntryRule? {
        val g = gas ?: return null
        val res = g.policies.resolve(owner)
        if (res == PolicyResolution.NotAbility) return null
        val hi = g.policies.index
        val bp = g.policies.blueprints
        val ev = ArrayList<Evidence>()
        val undetermined = ArrayList<String>()
        val members = LinkedHashMap<NetExecutionPolicy, MutableList<String>>()
        fun member(p: NetExecutionPolicy, who: String) { members.getOrPut(p) { ArrayList() } += who }
        val abstract = "Abstract" in hi.classSpecifiers(owner)
        var cap = Confidence.MEDIUM
        var ownStatic: NetExecutionPolicy? = null

        when (res) {
            PolicyResolution.NotAbility -> return null
            is PolicyResolution.Unresolved -> undetermined += res.reasons
            is PolicyResolution.Explicit -> {
                ownStatic = res.policy
                val f = res.fact
                ev += if (f != null) {
                    Evidence(EvidenceKind.GAS_POLICY, "[C++] NetExecutionPolicy = ${res.policy.name} (assigned in the ${res.sourceClass} constructor)", location = "${f.fileName}:${f.line + 1}", targetPath = f.path, targetLine = f.line)
                } else {
                    Evidence(EvidenceKind.GAS_POLICY, "[C++] NetExecutionPolicy = ${res.policy.name} (set by the engine class ${res.sourceClass})")
                }
            }
            is PolicyResolution.Default -> {
                ownStatic = res.policy
                cap = Confidence.LOW
                ev += Evidence(EvidenceKind.GAS_POLICY, "[C++] NetExecutionPolicy is not assigned in the C++ class chain of $owner → engine default ${res.policy.name} (UGameplayAbility's constructor leaves it at enum value 0)")
            }
        }
        val bpAbilities = bp?.data?.blueprintsDerivedFrom(owner, hi).orEmpty()
        if (ownStatic != null && !(abstract && bp != null && bpAbilities.isNotEmpty())) member(ownStatic, owner)

        // C++ subclasses run this ActivateAbility too (inherited, or through Super::ActivateAbility).
        val subs = hi.allSubclasses(owner).filter { g.policies.isAbility(it) }
        for (sub in subs) {
            when (val r = g.policies.resolve(sub)) {
                is PolicyResolution.Explicit -> member(r.policy, sub)
                is PolicyResolution.Default -> member(r.policy, sub)
                is PolicyResolution.Unresolved -> undetermined += r.reasons
                PolicyResolution.NotAbility -> {}
            }
        }
        if (subs.isNotEmpty()) {
            ev += Evidence(EvidenceKind.GAS_POLICY, "[C++] ${subs.size} C++ subclass(es) can run this ActivateAbility: " + subs.take(8).joinToString { s -> "$s (${(g.policies.resolve(s) as? PolicyResolution.Explicit)?.policy?.name ?: (g.policies.resolve(s) as? PolicyResolution.Default)?.policy?.name ?: "?"})" } + if (subs.size > 8) ", …" else "")
        }

        val source: String
        if (bp == null) {
            source = "C++ static (Blueprints not extracted)"
            ev += Evidence(EvidenceKind.UNDETERMINED, "A Blueprint subclass can override NetExecutionPolicy (UPROPERTY EditDefaultsOnly); C++ code alone cannot rule that out. Run Tools > Unreal Net Context > Extract Blueprint GAS Policies to check the Blueprints.")
            if (abstract) {
                cap = Confidence.LOW
                ev += Evidence(EvidenceKind.UNDETERMINED, "$owner is UCLASS(Abstract): the abilities that actually run are subclasses (often Blueprints) that may use another policy.")
            }
        } else {
            source = if (bp.isFresh) "C++ static + Blueprint CDO" else "C++ static + Blueprint CDO (outdated)"
            ev += Evidence(EvidenceKind.BLUEPRINT, "Blueprint data: ${bp.describeAge()} — editor class-default values, not a runtime observation.", location = bp.data.sourceFile?.substringAfterLast('/'))
            // Cross-check the compiled C++ defaults (native CDO) with the source analysis.
            for (cls in listOf(owner) + subs) {
                val native = bp.data.native(cls)?.netExecutionPolicy ?: continue
                val static = (g.policies.resolve(cls) as? PolicyResolution.Explicit)?.policy ?: (g.policies.resolve(cls) as? PolicyResolution.Default)?.policy
                if (static != null && native != static) {
                    cap = Confidence.LOW
                    member(native, "$cls (compiled CDO)")
                    ev += Evidence(EvidenceKind.UNDETERMINED, "The compiled class default of $cls has ${native.name}, but the C++ source analysis found ${static.name}: the editor binaries may be older than the source, or the policy is set in a way this analysis does not see.")
                } else if (cls == owner && static != null) {
                    ev += Evidence(EvidenceKind.BLUEPRINT, "The compiled class default object of $owner confirms ${native.name}.")
                    if (res is PolicyResolution.Default && bp.isFresh) cap = Confidence.MEDIUM
                }
            }
            for (a in bpAbilities) {
                val p = a.netExecutionPolicy
                if (p == null) {
                    undetermined += "${a.shortName}: its NetExecutionPolicy could not be read in the editor (${a.asset})."
                    continue
                }
                member(p, "${a.shortName} (Blueprint)")
            }
            for (a in bpAbilities.take(MAX_BLUEPRINTS)) {
                val how = when (a.overridesNetExecutionPolicy) {
                    true -> "overrides the parent's ${a.parentNetExecutionPolicy?.name ?: "?"}"
                    false -> "inherits"
                    null -> "parent value unknown"
                }
                val stale = if (a.asset in bp.staleAssets) " — CHANGED since extraction, value may be outdated" else ""
                ev += Evidence(EvidenceKind.BLUEPRINT, "[Blueprint] ${a.shortName}: NetExecutionPolicy = ${a.netExecutionPolicy?.name ?: "?"} ($how)${a.blueprintParents.takeIf { it.isNotEmpty() }?.let { " via ${it.joinToString(" → ") { p -> p.substringAfterLast('.') }}" } ?: ""}$stale", location = a.asset)
            }
            if (bpAbilities.size > MAX_BLUEPRINTS) ev += Evidence(EvidenceKind.BLUEPRINT, "… and ${bpAbilities.size - MAX_BLUEPRINTS} more Blueprint subclasses")
            if (bpAbilities.isEmpty()) ev += Evidence(EvidenceKind.BLUEPRINT, "No Blueprint subclass of $owner was found in the extracted data.")
            if (abstract && bpAbilities.isNotEmpty()) ev += Evidence(EvidenceKind.BLUEPRINT, "$owner is UCLASS(Abstract), so only its subclasses' policies are used.")
            if (!bp.isFresh) {
                cap = Confidence.LOW
                val parts = ArrayList<String>()
                if (bp.staleAssets.isNotEmpty()) parts += "${bp.staleAssets.size} extracted Blueprint(s) changed or were deleted"
                if (bp.unlistedChanges > 0) parts += "${bp.unlistedChanges} other content file(s) changed (possible new Blueprints)"
                parts += bp.problems
                ev += Evidence(EvidenceKind.UNDETERMINED, "Blueprint data is outdated: ${parts.joinToString("; ")}. Re-run the extraction.")
            }
        }

        if (undetermined.isNotEmpty() || members.isEmpty()) {
            undetermined.forEach { ev += Evidence(EvidenceKind.UNDETERMINED, it) }
            ev += Evidence(EvidenceKind.UNDETERMINED, "The NetExecutionPolicy of $owner could not be determined, so the side of ActivateAbility is left open.")
            return EntryRule(ExecSet.ALL, ExecSet.ALL, Confidence.LOW, "NetExecutionPolicy could not be determined", ev, null, constrains = false, gasPolicy = "undetermined", policySource = source)
        }
        val sems = members.keys.map { PolicySemantics.of(it) }
        if (sems.size > 1) {
            ev += Evidence(EvidenceKind.GAS_POLICY, "Subclasses use different policies: " + members.entries.joinToString("; ") { (p, who) -> "${p.name}: ${who.take(6).joinToString()}${if (who.size > 6) ", …" else ""}" } + ". The result covers all of them.")
        }
        sems.forEach { ev += Evidence(EvidenceKind.GAS_POLICY, it.instances) }
        ev += Evidence(EvidenceKind.UNDETERMINED, "Not analyzed: replication and ownership of the ASC owner/avatar and whether a PlayerController exists. The standard setup (replicated owner, owning client with a PlayerController) is assumed for the typical case.")
        ev += Evidence(EvidenceKind.CAVEAT, "ActivationMode (Authority / Predicting / Confirmed …) describes this activated instance; a PredictionKey identifies a prediction window and is held by both the predicting client and the server, so it is not used to decide the side.")
        ev += activationEvidence(owner, sems.singleOrNull()?.policy)
        val possible = sems.fold(ExecSet.NONE) { a, s -> a or s.possible }
        val typical = sems.fold(ExecSet.NONE) { a, s -> a or s.typical }
        val modes = sems.fold(ModeSet.NONE) { a, s -> a or s.modes }
        val label = members.keys.joinToString(" | ") { it.name }
        val headline = sems.singleOrNull()?.summary ?: "Ability with several NetExecutionPolicies ($label)"
        if (sems.any { !it.constrainsSide }) {
            return EntryRule(ExecSet.ALL, ExecSet.ALL, cap, headline, ev, null, constrains = false, gasPolicy = label, gasModes = modes, policySource = source)
        }
        return EntryRule(possible, typical, cap, headline, ev, null, gasPolicy = label, gasModes = modes, policySource = source)
    }

    /** Activation requests in the project that target [owner] (or a subclass inheriting its ActivateAbility). */
    private fun activationEvidence(owner: String, policy: NetExecutionPolicy?): List<Evidence> {
        val g = gas ?: return emptyList()
        val hi = index as? HeaderIndex
        val mine = g.requests.filter { r -> r.targetClass != null && (r.targetClass == owner || hi?.classChain(r.targetClass)?.contains(owner) == true) }
        val out = ArrayList<Evidence>()
        for (r in mine.take(MAX_REQUESTS)) {
            val how = when (r.kind) {
                ActivationKind.DIRECT -> r.api
                ActivationKind.VIA_RPC -> "${r.api} inside an RPC implementation"
                ActivationKind.EVENT -> r.api
            }
            out += Evidence(
                EvidenceKind.ACTIVATION,
                "Activation requested by `${r.caller.display}` via $how in a ${r.callerContext} context${r.conditionText?.let { " — $it" } ?: ""}. ${policy?.let { consequence(it, r.callerContext) } ?: "What the engine does depends on the policy of the activated subclass."}",
                location = "${r.fileName}:${r.line + 1}", targetPath = r.path, targetLine = r.line,
            )
        }
        if (mine.size > MAX_REQUESTS) out += Evidence(EvidenceKind.ACTIVATION, "… and ${mine.size - MAX_REQUESTS} more activation requests")
        if (g.unlinkedRequests > 0) {
            out += Evidence(EvidenceKind.UNDETERMINED, "${g.unlinkedRequests} activation request(s) in the project (by handle, tag or GameplayEvent) could not be linked to a specific ability class.")
        }
        return out
    }

    /** What the engine does with a request from a given side (UAbilitySystemComponent::TryActivateAbility, UE 5.8). */
    private fun consequence(policy: NetExecutionPolicy, side: String): String = when {
        side.startsWith("Client") -> when (policy) {
            NetExecutionPolicy.LocalPredicted -> "On a locally controlled client the ability runs predicted and asks the server, which runs its own authoritative instance."
            NetExecutionPolicy.LocalOnly -> "Runs only on that client (when it locally controls the owner)."
            NetExecutionPolicy.ServerInitiated -> "Forwarded to the server (CallServerTryActivateAbility); after it runs there the client runs a confirmed instance."
            NetExecutionPolicy.ServerOnly -> "Forwarded to the server (CallServerTryActivateAbility); no instance runs on the client."
        }
        side.startsWith("Server") -> when (policy) {
            NetExecutionPolicy.LocalPredicted, NetExecutionPolicy.LocalOnly ->
                "On the server, if the owner is not locally controlled there, the engine asks the owning client to activate (ClientTryActivateAbility); a listen-server host or AI runs it on the server."
            NetExecutionPolicy.ServerInitiated -> "Runs on the server, then the owning client runs a confirmed instance."
            NetExecutionPolicy.ServerOnly -> "Runs on the server."
        }
        else -> "The requesting side is not known, so the policy alone describes where it runs."
    }

    private fun rpcEvidence(rpc: RpcInfo, text: String, defLine: Int) =
        Evidence(EvidenceKind.RPC, text, defLine, rpc.location, rpc.path, rpc.line)

    private fun nameOnlyCaveat(owner: String?) = Evidence(
        EvidenceKind.CAVEAT,
        if (owner != null) "Matched by function name only: the declaration was not found in $owner or its indexed base classes."
        else "Matched by function name only (no owning class).",
    )

    private fun rpcRule(lookup: RpcLookup, defLine: Int): EntryRule {
        val rpc = lookup.rpc
        val decl = "UFUNCTION(${rpc.specifiers.joinToString(", ")}) ${rpc.className}::${rpc.functionName}"
        val ev = mutableListOf(rpcEvidence(rpc, "Implementation of $decl", defLine))
        if (!lookup.exactClassMatch) ev += nameOnlyCaveat(null)
        val nameCap = if (lookup.exactClassMatch) Confidence.HIGH else Confidence.MEDIUM
        return when (rpc.kind) {
            RpcKind.SERVER -> {
                ev += Evidence(EvidenceKind.CAVEAT, "A Server RPC runs on the server. Calls from a client that does not own the actor are dropped. Calling ${rpc.implName} directly bypasses the RPC and is not modeled.")
                EntryRule(NOT_CLIENT, NOT_CLIENT, weaker(Confidence.HIGH, nameCap), "UFUNCTION(Server) RPC implementation", ev, null)
            }
            RpcKind.CLIENT -> EntryRule(
                possible = ALL, typical = CLIENT_PROCESS, cap = weaker(Confidence.MEDIUM, nameCap),
                headline = "UFUNCTION(Client) RPC implementation", evidence = ev,
                typicalNote = "Runs on the owning client when called from the server. It runs on the server process instead when the actor is owned by the listen-server host or has no owning connection, and on the invoking client when called from a client.",
            )
            RpcKind.MULTICAST -> {
                ev += Evidence(EvidenceKind.CAVEAT, "Called on the server, it runs on the server and on clients where the actor is relevant, so not necessarily every client. Called on a client, it runs only locally on that client.")
                EntryRule(ALL, SA or DS or LS or PROXY, weaker(Confidence.MEDIUM, nameCap), "UFUNCTION(NetMulticast) RPC implementation", ev, null)
            }
            RpcKind.REMOTE -> {
                ev += Evidence(EvidenceKind.CAVEAT, "A Remote RPC runs on the opposite side of the caller (server→owning client, owning client→server), so the side depends on the call site.")
                EntryRule(ALL, ALL, Confidence.LOW, "UFUNCTION(Remote) RPC implementation", ev, null)
            }
        }
    }
}
