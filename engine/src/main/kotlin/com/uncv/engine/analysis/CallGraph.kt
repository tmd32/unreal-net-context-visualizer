package com.uncv.engine.analysis

import com.uncv.engine.model.ExecSet
import com.uncv.engine.model.ExecSet.Companion.ALL
import com.uncv.engine.model.ExecSet.Companion.CA
import com.uncv.engine.model.ExecSet.Companion.PROXY
import com.uncv.engine.model.ExecSet.Companion.SERVER_PROCESS
import com.uncv.engine.parse.FunctionRefKind
import com.uncv.engine.parse.ReceiverKind

/** Identity of a function definition. Overloads with the same parameter count share a key (merged = over-approximated). */
data class FnKey(val owner: String?, val name: String, val params: Int) {
    val isLambda get() = LAMBDA_MARK in name
    val display: String
        get() {
            val i = name.indexOf(LAMBDA_MARK)
            val prefix = if (owner != null) "$owner::" else ""
            return if (i < 0) prefix + name else "lambda #${name.substring(i + LAMBDA_MARK.length)} in $prefix${name.substring(0, i)}"
        }

    companion object {
        const val LAMBDA_MARK = "\$lambda"
        fun lambda(owner: String?, enclosing: String, ordinal: Int) = FnKey(owner, "$enclosing$LAMBDA_MARK$ordinal", 0)
    }
}

/** A function definition seen in some file. */
data class FunctionFact(
    val key: FnKey,
    val path: String?,
    val fileName: String,
    val line: Int,
    val isConstructorOrDestructor: Boolean,
    val isVirtual: Boolean,
    val isOverride: Boolean,
    /** A lambda body, modeled as its own node: it runs when its invoker (delegate, timer...) calls it. */
    val isLambda: Boolean = false,
)

/**
 * A call site. [condPossible]/[condTypical] are the world sets implied by the conditions on the path *inside the
 * caller* (independent of the caller's own entry context); [inLambda] marks calls inside lambda bodies.
 */
data class CallSiteFact(
    val caller: FnKey,
    val name: String,
    val qualifier: List<String>,
    val receiver: ReceiverKind,
    val argCount: Int,
    val staticClassArg: String?,
    val condPossible: ExecSet,
    val condTypical: ExecSet,
    val inLambda: Boolean,
    val path: String?,
    val fileName: String,
    val line: Int,
    /** Short description of the conditions on the path, e.g. "`HasAuthority()` is true". */
    val conditionText: String?,
    /** Member-access chain of the receiver (`Task->ReadyForActivation()` -> [Task]). */
    val receiverChain: List<String> = emptyList(),
) {
    val condNarrowed get() = !condPossible.isAll || !condTypical.isAll
}

/** `&AClass::Fn`, `GET_FUNCTION_NAME_CHECKED(AClass, Fn)`, `BindUFunction(this, "Fn")`. */
data class FunctionRefFact(
    val qualifier: String?,
    val name: String,
    val kind: FunctionRefKind,
    val enclosingOwner: String?,
    val path: String?,
    val fileName: String,
    val line: Int,
)

/** Everything the call graph needs from one file. Equality is used to detect changes. */
data class FileCallSummary(
    val path: String?,
    val functions: List<FunctionFact>,
    val calls: List<CallSiteFact>,
    val refs: List<FunctionRefFact>,
    /** GAS: NetExecutionPolicy assignments. */
    val policies: List<PolicyFact> = emptyList(),
    /** Delegate / timer / AbilityTask callback bindings. */
    val bindings: List<BindingFact> = emptyList(),
    /** Delegate broadcasts / executions. */
    val broadcasts: List<BroadcastFact> = emptyList(),
) {
    companion object {
        val EMPTY = FileCallSummary(null, emptyList(), emptyList(), emptyList())
    }
}

enum class ActivationKind { DIRECT, VIA_RPC, EVENT }

/** A GAS activation request (TryActivateAbility…, SendGameplayEventToActor…) found in project code. */
data class ActivationRequest(
    val api: String,
    val kind: ActivationKind,
    /** Ability class from `X::StaticClass()`, or null when the request is by handle / tag / event. */
    val targetClass: String?,
    val caller: FnKey,
    val callerContext: String,
    val conditionText: String?,
    val path: String?,
    val fileName: String,
    val line: Int,
)

enum class CallKind(val label: String) {
    DIRECT("direct call"),
    NAME_MATCH("call on another object, matched by name"),
    LAMBDA("call inside a lambda"),
    ABILITY_TASK("AbilityTask callback"),
    DELEGATE("delegate callback"),
    TIMER("timer callback"),
}

/**
 * How an indirect caller reaches the callback: the binding (registration only) and the invocation site whose context
 * is used. [basis] states why the link holds; [note] lists conditions that were not verified.
 */
data class IndirectVia(
    val kind: CallKind,
    val api: String,
    val delegateText: String,
    val bindingPath: String?,
    val bindingFile: String,
    val bindingLine: Int,
    val basis: String,
    val note: String?,
    /** How reliable the link itself is: "verified" (engine semantics checked), "resolved" (declaration found), "name-matched". */
    val linkQuality: String,
)

/** One known call site contributing to a function's inferred context. */
data class CallerInfo(
    val caller: FnKey,
    val kind: CallKind,
    val path: String?,
    val fileName: String,
    val line: Int,
    /** Context label of the call site ("Server", "Client", "Both", "Unknown"). */
    val contextLabel: String,
    val conditionText: String?,
    val via: IndirectVia? = null,
)

/**
 * Result of call-graph inference for one function.
 * - [known] = true: the union of all known call-site contexts is [possible]/[typical].
 * - [known] = false: at least one caller path cannot be analyzed; [unknownReasons] say why.
 */
data class InferredEntry(
    val known: Boolean,
    val possible: ExecSet,
    val typical: ExecSet,
    val callers: List<CallerInfo>,
    val unknownReasons: List<String>,
    /** Notes that do not make the result unknown but limit it (e.g. name-matched calls, project virtual). */
    val notes: List<String>,
    /** Shortest call-chain length from a function with a known context. */
    val depth: Int,
)

/**
 * Project-wide call graph with depth-limited context propagation.
 *
 * Soundness rules:
 *  - A function's inferred context is the *union* of the contexts of all its known call sites.
 *  - Any caller path we cannot analyze (unknown-context caller without narrowing conditions, call inside a lambda,
 *    Blueprint/console exposure, virtual override, delegate/timer/function-pointer binding, depth limit, cycle without
 *    an entry) makes the result unknown instead of being ignored.
 *  - Calls to RPC wrappers are network boundaries and do not propagate the caller's context.
 *  - Calls on other objects (`Obj->Fn()`) cannot be resolved without type information; they are attributed to every
 *    project function with that name and a compatible argument count (over-approximation).
 * Even "known" results only cover call sites inside the analyzed files, so they are reported with Low confidence.
 */
class CallGraph(
    private val files: Collection<FileCallSummary>,
    private val index: HeaderIndex,
    private val maxDepth: Int,
    /** Blueprint CDO policies extracted in the Unreal Editor (null: not available). */
    blueprints: BlueprintSnapshot? = null,
) {
    private val defs = HashMap<FnKey, FunctionFact>()
    private val defsByName = HashMap<String, MutableList<FunctionFact>>()
    private val defsByOwnerName = HashMap<Pair<String?, String>, MutableList<FunctionFact>>()

    private class Edge(val callee: FnKey, val site: CallSiteFact, val kind: CallKind, val via: IndirectVia? = null)

    private val incoming = HashMap<FnKey, MutableList<Edge>>()
    private val unanalyzable = HashMap<FnKey, MutableList<String>>()
    private val notes = HashMap<FnKey, MutableSet<String>>()
    private val ruleSets = HashMap<FnKey, Pair<ExecSet, ExecSet>>()
    private val ruleHeadlines = HashMap<FnKey, String>()
    private val activationSites = ArrayList<CallSiteFact>()

    private val broadcastsByMember = HashMap<String, MutableList<BroadcastFact>>()
    private val activationsByTaskVar = HashMap<Pair<FnKey, String>, MutableList<CallSiteFact>>()
    private val localBindings = HashMap<Pair<FnKey, String>, MutableList<BindingFact>>()
    private val localTimerUses = HashSet<Pair<FnKey, String>>()

    /** Number of bindings by outcome, for statistics. */
    val bindingStats = LinkedHashMap<String, Int>()

    /** NetExecutionPolicy resolution for the analyzed files. */
    val gasPolicies = GasPolicyIndex(files.flatMap { it.policies }, index, blueprints)

    /** GAS activation requests with their requester context (valid after [propagate]). */
    var activationRequests: List<ActivationRequest> = emptyList()
        private set

    /** Requests that could not be linked to an ability class (by handle, tag or GameplayEvent). */
    val unlinkedActivationRequests get() = activationRequests.count { it.targetClass == null }

    /** GAS knowledge for [EntryRules] / [FileAnalyzer] (valid after [propagate]). */
    fun gasContext() = GasContext(gasPolicies, activationRequests, unlinkedActivationRequests)

    /** Number of call sites that could not be attributed to any project function (engine APIs, macros, unknown). */
    var unresolvedCalls = 0
        private set
    var rpcBoundaryCalls = 0
        private set
    val functionCount get() = defs.size
    val edgeCount get() = incoming.values.sumOf { it.size }

    init {
        for (f in files) for (fn in f.functions) {
            if (defs.putIfAbsent(fn.key, fn) == null) {
                defsByName.getOrPut(fn.key.name) { ArrayList() } += fn
                defsByOwnerName.getOrPut(fn.key.owner to fn.key.name) { ArrayList() } += fn
            }
        }
        // Requests are not needed to decide which functions have rules, only for their evidence.
        val rules = EntryRules(index, GasContext(gasPolicies, emptyList(), 0))
        for ((key, fn) in defs) {
            rules.ruleFor(key.owner, key.name, fn.line, fn.path)?.let { r ->
                if (r.constrains) {
                    ruleSets[key] = r.possible to r.typical
                    ruleHeadlines[key] = r.headline
                } else {
                    // LocalOnly / undetermined policy: documented, but the side is open.
                    unanalyzable.getOrPut(key) { ArrayList() } += "${r.headline}: the side depends on local control or on a policy that could not be determined."
                }
            }
            classifyUnanalyzable(fn)
        }
        for (f in files) {
            for (r in f.refs) markReferenced(r)
            for (c in f.calls) addEdges(c)
        }
        for (f in files) {
            for (b in f.broadcasts) broadcastsByMember.getOrPut(b.member) { ArrayList() } += b
            for (c in f.calls) if (c.name == "ReadyForActivation" && c.receiverChain.size == 1) {
                activationsByTaskVar.getOrPut(c.caller to c.receiverChain[0]) { ArrayList() } += c
            }
            for (b in f.bindings) b.localDelegateVar?.let { v ->
                if (b.kind == BindingKind.DELEGATE) localBindings.getOrPut(b.caller to v) { ArrayList() } += b
                if (b.kind == BindingKind.TIMER) localTimerUses += b.caller to v
            }
        }
        for (f in files) for (b in f.bindings) addBinding(b)
    }

    // -----------------------------------------------------------------------------------------------------------
    // Indirect calls: AbilityTask / delegate / timer callbacks
    // -----------------------------------------------------------------------------------------------------------

    private fun count(what: String) { bindingStats[what] = (bindingStats[what] ?: 0) + 1 }

    /** Project functions / lambda nodes a binding calls back. */
    private fun bindingTargets(b: BindingFact): List<FnKey> {
        b.targetLambda?.let { return if (it in defs) listOf(it) else emptyList() }
        val name = b.targetName ?: return emptyList()
        val owner = b.targetQualifier
        if (owner != null) {
            val chain = if (index.isKnownClass(owner)) index.classChain(owner) else listOf(owner)
            for (c in chain) defsByOwnerName[c to name]?.let { return it.map { f -> f.key } }
            return emptyList()
        }
        return defsByName[name].orEmpty().map { it.key }
    }

    private fun siteOf(caller: FnKey, api: String, possible: ExecSet, typical: ExecSet, cond: String?, path: String?, file: String, line: Int) =
        CallSiteFact(caller, api, emptyList(), ReceiverKind.OTHER, 0, null, possible, typical, caller.isLambda, path, file, line, cond)

    private fun addIndirect(targets: List<FnKey>, site: CallSiteFact, via: IndirectVia) {
        for (t in targets) if (t != site.caller) incoming.getOrPut(t) { ArrayList() } += Edge(t, site, via.kind, via)
    }

    private fun unknownIndirect(targets: List<FnKey>, reason: String) {
        for (t in targets) unanalyzable.getOrPut(t) { ArrayList() } += reason
    }

    private fun at(b: BindingFact) = "${b.fileName}:${b.line + 1}"

    private fun addBinding(b: BindingFact) {
        val targets = bindingTargets(b)
        val timerWithLocalDelegate = b.kind == BindingKind.TIMER && b.localDelegateVar != null && b.targetName == null && b.targetLambda == null
        if (targets.isEmpty() && !timerWithLocalDelegate) { count("callback outside the analyzed code"); return }
        when (b.kind) {
            BindingKind.TIMER -> {
                val basis = "FTimerManager belongs to the calling world, so the timer fires in the process that called ${b.api}."
                val local = b.localDelegateVar
                if (local != null && b.targetName == null && b.targetLambda == null) {
                    val bound = localBindings[b.caller to local].orEmpty()
                    if (bound.isEmpty()) { count("timer with untraced delegate"); return }
                    for (lb in bound) {
                        val site = siteOf(b.caller, b.api, b.condPossible, b.condTypical, b.conditionText, b.path, b.fileName, b.line)
                        addIndirect(bindingTargets(lb), site, IndirectVia(CallKind.TIMER, "${lb.api} + ${b.api}", local, lb.path, lb.fileName, lb.line, basis, null, "resolved"))
                    }
                } else {
                    val site = siteOf(b.caller, b.api, b.condPossible, b.condTypical, b.conditionText, b.path, b.fileName, b.line)
                    addIndirect(targets, site, IndirectVia(CallKind.TIMER, b.api, b.delegateText, b.path, b.fileName, b.line, basis, null, "resolved"))
                }
                count("timer")
            }
            BindingKind.ABILITY_TASK -> {
                val spec = AbilityTaskCatalog.task(b.taskClass)
                val del = spec?.delegates?.firstOrNull { it.member == b.member }
                if (spec == null || del == null) {
                    unknownIndirect(targets, "Bound to `${b.delegateText}` (${b.api}) at ${at(b)}: `${b.member}` is not a verified delegate of ${b.taskClass}.")
                    count("AbilityTask delegate not in catalog"); return
                }
                val activations = activationsByTaskVar[b.caller to b.taskVar.orEmpty()].orEmpty()
                if (activations.isEmpty()) {
                    unknownIndirect(targets, "AbilityTask `${b.taskVar}` (${b.taskClass}) is bound at ${at(b)}, but its ReadyForActivation() call was not found in ${b.caller.display}: the task may be activated elsewhere or never, so where its callback runs is not known.")
                    count("AbilityTask without ReadyForActivation"); return
                }
                for (s in activations) {
                    addIndirect(
                        targets, s,
                        IndirectVia(
                            CallKind.ABILITY_TASK, b.api, "${b.delegateText} (${b.taskClass})", b.path, b.fileName, b.line,
                            "The task is activated by ReadyForActivation() at ${s.fileName}:${s.line + 1}; ${b.taskClass}::${b.member} is broadcast " +
                                "only by that task object in that process (UE 5.8 ${del.broadcastAt}).",
                            "${del.condition} ${spec.notes}", "verified",
                        ),
                    )
                }
                count("AbilityTask")
            }
            BindingKind.DELEGATE -> addDelegateBinding(b, targets)
        }
    }

    private fun addDelegateBinding(b: BindingFact, targets: List<FnKey>) {
        val local = b.localDelegateVar
        if (local != null) {
            val execs = broadcastsByMember[local].orEmpty().filter { it.caller == b.caller && it.localDelegateVar == local }
            if (execs.isEmpty()) {
                if ((b.caller to local) !in localTimerUses) {
                    unknownIndirect(targets, "Bound to the local delegate `$local` (${b.api}) at ${at(b)}, which is stored or passed on; where it is executed is not traced.")
                    count("local delegate passed on")
                }
                return
            }
            for (e in execs) {
                val site = siteOf(e.caller, e.api, e.condPossible, e.condTypical, e.conditionText, e.path, e.fileName, e.line)
                addIndirect(targets, site, IndirectVia(CallKind.DELEGATE, b.api, local, b.path, b.fileName, b.line, "The local delegate is executed synchronously at ${e.fileName}:${e.line + 1}.", null, "resolved"))
            }
            count("local delegate")
            return
        }
        val member = b.member
        val owner = b.ownerType
        if (member == null || owner == null) {
            unknownIndirect(targets, "Bound to `${b.delegateText}` (${b.api}) at ${at(b)}: the object that owns the delegate could not be identified without type analysis, so its broadcasts cannot be found.")
            count("delegate receiver unknown"); return
        }
        val decl = index.findMember(owner, member)
        if (decl == null) {
            val what = if (owner.startsWith("UAbilityTask")) "$owner is not in the verified AbilityTask catalog (WaitGameplayEvent, PlayMontageAndWait, WaitTargetData, WaitDelay, WaitInputPress, WaitInputRelease)"
            else "`$member` is not declared in the analyzed project classes of `$owner` (engine or plugin delegate)"
            unknownIndirect(targets, "Bound to `${b.delegateText}` (${b.api}) at ${at(b)}: $what; where it is broadcast is not analyzed.")
            count("engine / unindexed delegate"); return
        }
        val declaring = decl.className
        val specs = decl.upropertySpecifiers.orEmpty()
        if ("BlueprintCallable" in specs) {
            unknownIndirect(targets, "`$declaring::$member` is UPROPERTY(BlueprintCallable): Blueprint graphs can broadcast it, which is not analyzed (${decl.location}).")
        }
        val broadcasts = broadcastsByMember[member].orEmpty().filter { bc ->
            bc.localDelegateVar == null && (bc.ownerType == null || index.findMember(bc.ownerType, member)?.className == declaring)
        }
        if (broadcasts.isEmpty()) {
            unknownIndirect(targets, "Bound to `$declaring::$member` (${b.api}) at ${at(b)}, but no Broadcast / Execute of it was found in the analyzed code (it may be invoked through a reference, by a plugin or by reflection).")
            count("delegate without broadcast"); return
        }
        for (bc in broadcasts) {
            val site = siteOf(bc.caller, bc.api, bc.condPossible, bc.condTypical, bc.conditionText, bc.path, bc.fileName, bc.line)
            val matched = bc.ownerType == null
            addIndirect(
                targets, site,
                IndirectVia(
                    CallKind.DELEGATE, b.api, "${b.delegateText} ($declaring::$member)", b.path, b.fileName, b.line,
                    "`$member`.${bc.api}() at ${bc.fileName}:${bc.line + 1} invokes the callbacks bound to `$declaring::$member` in that process.",
                    if (matched) "That ${bc.api}() is on a receiver of unknown type and was matched by the member name only." else null,
                    if (matched) "name-matched" else "resolved",
                ),
            )
        }
        count("delegate")
    }

    // -----------------------------------------------------------------------------------------------------------
    // Graph construction
    // -----------------------------------------------------------------------------------------------------------

    private fun classifyUnanalyzable(fn: FunctionFact) {
        val key = fn.key
        val reasons = ArrayList<String>()
        if (fn.isConstructorOrDestructor) reasons += "Constructor/destructor: called by object creation and destruction, not analyzed."
        val owner = key.owner
        val decls = if (owner != null) index.methods(owner, key.name) else emptyList()
        val bpNative = key.name.endsWith("_Implementation") && owner != null &&
            index.methods(owner, key.name.removeSuffix("_Implementation")).any { m -> m.ufunctionSpecifiers.orEmpty().any { it == "BlueprintNativeEvent" } }
        val bpExposed = decls.any { m -> m.ufunctionSpecifiers.orEmpty().any { it in BLUEPRINT_SPECIFIERS } }
        if (bpExposed || bpNative) reasons += "Exposed to Blueprint / console (UFUNCTION): callers outside C++ are not analyzed."
        if (fn.isOverride || decls.any { it.isOverride }) reasons += "Overrides a virtual function: it can be called through dynamic dispatch by the engine or base-class code."
        else if (fn.isVirtual || decls.any { it.isVirtual }) {
            notes.getOrPut(key) { LinkedHashSet() } += "Virtual function: calls through base-class pointers are only covered where they appear as name-matched calls."
        }
        if (reasons.isNotEmpty()) unanalyzable.getOrPut(key) { ArrayList() } += reasons
    }

    private fun markReferenced(r: FunctionRefFact) {
        val owner = when (r.qualifier) {
            null -> r.enclosingOwner
            "ThisClass" -> r.enclosingOwner
            else -> r.qualifier
        }
        val targets = (if (owner != null) defsByOwnerName[owner to r.name] else null) ?: defsByName[r.name].orEmpty()
        val how = when (r.kind) {
            FunctionRefKind.ADDRESS_OF -> "bound as delegate / timer / function pointer"
            FunctionRefKind.NAME_MACRO -> "referenced by name (GET_FUNCTION_NAME_CHECKED)"
            FunctionRefKind.NAME_STRING -> "bound by name string (UFunction delegate)"
        }
        for (t in targets) {
            unanalyzable.getOrPut(t.key) { ArrayList() } += "${how.replaceFirstChar { it.uppercase() }} at ${r.fileName}:${r.line + 1}: invoked later in an unknown context."
        }
    }

    private fun addEdges(c: CallSiteFact) {
        // GAS activation: the ability's ActivateAbility runs under its NetExecutionPolicy, not in the caller's
        // context. Never resolved to project functions (that would name-match every ActivateAbility override).
        if ((c.name in GAS_ACTIVATION_APIS || c.name in GAS_EVENT_APIS) && c.receiver != ReceiverKind.SUPER) {
            activationSites += c
            return
        }
        // RPC wrappers: the call crosses the network; the implementation has its own entry rule.
        val rpc = when (c.receiver) {
            ReceiverKind.IMPLICIT, ReceiverKind.THIS, ReceiverKind.SUPER -> index.findRpcByCallName(c.caller.owner, c.name)
            ReceiverKind.QUALIFIED -> index.findRpcByCallName(c.qualifier.lastOrNull(), c.name)
            ReceiverKind.OTHER -> index.anyRpcNamed(c.name)
        }
        if (rpc != null) { rpcBoundaryCalls++; return }

        val (candidates, kind) = resolve(c)
        if (candidates.isEmpty()) { unresolvedCalls++; return }
        for (callee in candidates) {
            if (callee.key == c.caller) continue // recursion adds no new context
            incoming.getOrPut(callee.key) { ArrayList() } += Edge(callee.key, c, if (c.inLambda) CallKind.LAMBDA else kind)
            if (kind == CallKind.NAME_MATCH) {
                notes.getOrPut(callee.key) { LinkedHashSet() } += "Some call sites are on other objects (`Obj->${c.name}()`); without type information they were matched by name and argument count."
            }
            if (candidates.size > 1 && kind == CallKind.DIRECT) {
                notes.getOrPut(callee.key) { LinkedHashSet() } += "Ambiguous overload at some call sites: the call was attributed to every candidate."
            }
        }
    }

    private fun arityOk(fn: FunctionFact, argCount: Int): Boolean {
        if (fn.key.params == argCount) return true
        val owner = fn.key.owner ?: return argCount < fn.key.params
        val decls = index.methods(owner, fn.key.name).filter { it.maxParams == fn.key.params }
        // Without a declaration we cannot see default arguments; allow fewer arguments than parameters.
        if (decls.isEmpty()) return argCount < fn.key.params
        return decls.any { argCount in it.minParams..it.maxParams }
    }

    private fun pick(cands: List<FunctionFact>, argCount: Int): List<FunctionFact> {
        val byArity = cands.filter { arityOk(it, argCount) }
        return byArity.ifEmpty { if (cands.size == 1) cands else emptyList() }
    }

    /** Candidates in [cls] and its bases: the first class in the chain that defines the name wins (C++ name hiding). */
    private fun lookupInChain(cls: String, name: String, argCount: Int): List<FunctionFact>? {
        val chain = if (index.isKnownClass(cls)) index.classChain(cls) else listOf(cls)
        for (c in chain) {
            val here = defsByOwnerName[c to name]
            if (here != null) return pick(here, argCount)
            // Declared but not defined in analyzed files (e.g. engine base class): resolved, but nothing to propagate to.
            if (index.methods(c, name).isNotEmpty()) return emptyList()
        }
        return null
    }

    private fun resolve(c: CallSiteFact): Pair<List<FunctionFact>, CallKind> {
        val owner = c.caller.owner
        return when (c.receiver) {
            ReceiverKind.IMPLICIT, ReceiverKind.THIS -> {
                val inClass = owner?.let { lookupInChain(it, c.name, c.argCount) }
                when {
                    inClass != null -> inClass to CallKind.DIRECT
                    c.receiver == ReceiverKind.IMPLICIT -> pick(defsByOwnerName[null to c.name].orEmpty(), c.argCount) to CallKind.DIRECT
                    else -> emptyList<FunctionFact>() to CallKind.DIRECT
                }
            }
            ReceiverKind.SUPER -> {
                val bases = owner?.let { index.basesOf(it) }.orEmpty()
                bases.firstNotNullOfOrNull { lookupInChain(it, c.name, c.argCount) }.orEmpty() to CallKind.DIRECT
            }
            ReceiverKind.QUALIFIED -> {
                val q = c.qualifier.lastOrNull()
                val cls = if (q == "ThisClass") owner else q
                if (cls == null) pick(defsByOwnerName[null to c.name].orEmpty(), c.argCount) to CallKind.DIRECT
                else (lookupInChain(cls, c.name, c.argCount) ?: emptyList()) to CallKind.DIRECT
            }
            ReceiverKind.OTHER -> defsByName[c.name].orEmpty().filter { it.key.owner != null && arityOk(it, c.argCount) } to CallKind.NAME_MATCH
        }
    }

    // -----------------------------------------------------------------------------------------------------------
    // Propagation
    // -----------------------------------------------------------------------------------------------------------

    private sealed class Val {
        object Pending : Val()
        class Unknown(val reasons: List<String>, val callers: List<CallerInfo>) : Val()
        class Known(val possible: ExecSet, val typical: ExecSet, val depth: Int, val callers: List<CallerInfo>) : Val()
    }

    private fun fixed(key: FnKey): Val? {
        ruleSets[key]?.let { (p, t) -> return Val.Known(p, t, 0, emptyList()) }
        unanalyzable[key]?.let { return Val.Unknown(it, emptyList()) }
        if (incoming[key].isNullOrEmpty()) return Val.Unknown(listOf(if (key.isLambda) LAMBDA_NO_INVOKER else NO_CALLERS), emptyList())
        return null
    }

    fun propagate(): Map<FnKey, InferredEntry> {
        val keys = defs.keys
        var vals = HashMap<FnKey, Val>()
        for (k in keys) vals[k] = fixed(k) ?: Val.Pending
        // Round r accounts for call chains of length <= r from a function with a known context.
        repeat(maxDepth) {
            val next = HashMap<FnKey, Val>(vals)
            for (k in keys) if (fixed(k) == null) next[k] = join(k, vals, final = false)
            vals = next
        }
        activationRequests = activationSites.map { s -> activationRequest(s, vals) }
        // Finalize: callers still pending are unresolved (beyond depth, or a cycle with no known entry).
        val result = HashMap<FnKey, InferredEntry>()
        for (k in keys) {
            val v = if (fixed(k) == null) join(k, vals, final = true) else vals.getValue(k)
            val n = notes[k]?.toList().orEmpty()
            when (v) {
                is Val.Known -> if (ruleSets[k] == null) result[k] = InferredEntry(true, v.possible, v.typical, v.callers, emptyList(), n, v.depth)
                is Val.Unknown -> if (v.reasons != listOf(NO_CALLERS) || v.callers.isNotEmpty()) {
                    result[k] = InferredEntry(false, ALL, ALL, v.callers, v.reasons.distinct(), n, 0)
                }
                Val.Pending -> {}
            }
        }
        return result
    }

    private fun join(key: FnKey, vals: Map<FnKey, Val>, final: Boolean): Val {
        var possible = ExecSet.NONE
        var typical = ExecSet.NONE
        var depth = Int.MAX_VALUE
        val callers = ArrayList<CallerInfo>()
        val reasons = ArrayList<String>()
        var anyKnown = false
        for (e in incoming[key].orEmpty()) {
            val s = e.site
            val callerVal = vals[s.caller] ?: if (s.inLambda) LAMBDA_CALLER else Val.Pending
            val contribution: Val = when (callerVal) {
                Val.Pending -> if (final) Val.Unknown(listOf("Called from ${s.caller.display}, whose context could not be determined within the depth limit of $maxDepth or only through a call cycle."), emptyList()) else continue
                is Val.Unknown ->
                    if (s.condNarrowed) Val.Known(s.condPossible, s.condTypical, 1, emptyList())
                    else Val.Unknown(listOf(unknownCallerReason(s, callerVal)), emptyList())
                is Val.Known ->
                    if (callerVal.depth + 1 > maxDepth) Val.Unknown(listOf("Call chain from ${s.caller.display} exceeds the maximum call depth ($maxDepth)."), emptyList())
                    else Val.Known(callerVal.possible and s.condPossible, callerVal.typical and s.condTypical, callerVal.depth + 1, emptyList())
            }
            val label = when (contribution) {
                is Val.Known -> sideLabel(contribution.possible, contribution.typical)
                else -> "Unknown"
            }
            callers += CallerInfo(s.caller, e.kind, s.path, s.fileName, s.line, label, s.conditionText, e.via)
            when (contribution) {
                is Val.Known -> {
                    anyKnown = true
                    possible = possible or contribution.possible
                    typical = typical or contribution.typical
                    depth = minOf(depth, contribution.depth)
                }
                is Val.Unknown -> reasons += contribution.reasons
                Val.Pending -> {}
            }
        }
        if (reasons.isNotEmpty()) return Val.Unknown(reasons, callers)
        if (!anyKnown) return Val.Pending
        return Val.Known(possible, typical, depth, callers)
    }

    /** Requester context of an activation request: caller entry (rule or inferred) narrowed by the conditions at the call. */
    private fun activationRequest(s: CallSiteFact, vals: Map<FnKey, Val>): ActivationRequest {
        val callerVal = vals[s.caller] ?: if (s.inLambda) LAMBDA_CALLER else Val.Pending
        val label = when (callerVal) {
            is Val.Known -> sideLabel(callerVal.possible and s.condPossible, callerVal.typical and s.condTypical)
            else -> if (s.condNarrowed) sideLabel(s.condPossible, s.condTypical) else "Unknown"
        }
        val kind = when {
            s.name in GAS_EVENT_APIS -> ActivationKind.EVENT
            ruleHeadlines[s.caller]?.contains("RPC implementation") == true -> ActivationKind.VIA_RPC
            else -> ActivationKind.DIRECT
        }
        val target = if (kind == ActivationKind.EVENT) null else s.staticClassArg
        return ActivationRequest(s.name, kind, target, s.caller, label, s.conditionText, s.path, s.fileName, s.line)
    }

    private fun unknownCallerReason(s: CallSiteFact, v: Val.Unknown): String =
        if (s.caller.isLambda) "Called inside ${s.caller.display} (${s.fileName}:${s.line + 1}): the lambda runs whenever its invoker decides, and that invoker could not be traced."
        else "Called from ${s.caller.display} (${s.fileName}:${s.line + 1}), whose own context is unknown."

    companion object {
        const val NO_CALLERS = "No callers found in the analyzed code."
        const val LAMBDA_NO_INVOKER = "Lambda: it is not passed to a timer or a delegate whose invocation could be traced (it may run synchronously, later, or on another thread)."

        /** UE 5.8 UAbilitySystemComponent / UGameplayAbility activation entry points (all end in InternalTryActivateAbility). */
        val GAS_ACTIVATION_APIS = setOf(
            "TryActivateAbility", "TryActivateAbilityByClass", "TryActivateAbilitiesByTag", "InternalTryActivateAbility",
            "GiveAbilityAndActivateOnce", "ActivateAbility", "CallActivateAbility",
        )
        /** GameplayEvent paths: HandleGameplayEvent → TriggerAbilityFromGameplayEvent → InternalTryActivateAbility. */
        val GAS_EVENT_APIS = setOf("SendGameplayEventToActor", "HandleGameplayEvent", "TriggerAbilityFromGameplayEvent")
        private val LAMBDA_CALLER = Val.Unknown(listOf("lambda"), emptyList())
        private val BLUEPRINT_SPECIFIERS = setOf(
            "BlueprintCallable", "BlueprintPure", "BlueprintImplementableEvent", "BlueprintNativeEvent", "Exec",
            "BlueprintAuthorityOnly", "BlueprintCosmetic", "CallInEditor", "BlueprintGetter", "BlueprintSetter",
        )

        /** Coarse side of a contribution, for display only. */
        fun sideLabel(possible: ExecSet, typical: ExecSet): String {
            fun side(s: ExecSet): String {
                val server = s.intersects(SERVER_PROCESS)
                val client = s.intersects(PROXY) || s.intersects(CA)
                return when {
                    s.isEmpty -> "None"
                    server && client && !s.intersects(PROXY) -> "Server"
                    server && client -> "Both"
                    server -> "Server"
                    client -> "Client"
                    else -> "Standalone"
                }
            }
            val p = side(possible)
            if (p != "Both" || typical.isEmpty) return p
            val t = side(typical)
            return if (t == "Server" || t == "Client") "$t (typical)" else p
        }
    }
}
