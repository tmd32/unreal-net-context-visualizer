package com.uncv.engine.analysis

import com.uncv.engine.model.Confidence
import com.uncv.engine.model.Evidence
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.ExecSet
import com.uncv.engine.model.ExecSet.Companion.ALL
import com.uncv.engine.model.ExecSet.Companion.CA
import com.uncv.engine.model.ExecSet.Companion.PROXY
import com.uncv.engine.model.ExecSet.Companion.SA
import com.uncv.engine.model.ExecSet.Companion.SERVER_PROCESS
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import com.uncv.engine.model.RegionKind
import com.uncv.engine.model.weaker
import com.uncv.engine.parse.BlockStmt
import com.uncv.engine.parse.CallSiteSyntax
import com.uncv.engine.parse.CallsInRange
import com.uncv.engine.parse.LocalVarSyntax
import com.uncv.engine.parse.CompoundStmt
import com.uncv.engine.parse.CppStructureParser
import com.uncv.engine.parse.Expr
import com.uncv.engine.parse.FunctionDef
import com.uncv.engine.parse.IfStmt
import com.uncv.engine.parse.JumpStmt
import com.uncv.engine.parse.LabelStmt
import com.uncv.engine.parse.LambdaDef
import com.uncv.engine.parse.ParsedFile
import com.uncv.engine.parse.SimpleAssignment
import com.uncv.engine.parse.SimpleStmt
import com.uncv.engine.parse.Stmt

/**
 * Computes network-context regions for one file.
 *
 * Every function starts from an *entry rule* (RPC kind, RepNotify, GameMode class...), from contexts inferred from its
 * call sites ([inferred], Low confidence), or from "no information". Recognized conditions narrow the set of possible
 * execution worlds for their branches, and guards that always exit (`if (!HasAuthority()) return;`) narrow the rest of
 * the enclosing statement sequence. Lambdas reset to "unknown" because they run whenever their invoker decides.
 *
 * Besides regions, the analysis records call sites with the conditions that hold there ([summary]) for the call graph.
 *
 * @param path absolute path of the analyzed file (for navigation targets in evidence), if known
 */
class FileAnalyzer(
    private val text: CharSequence,
    private val index: UnrealSymbolIndex,
    private val path: String? = null,
    private val inferred: Map<FnKey, InferredEntry> = emptyMap(),
    /** GAS policy and activation knowledge (null: no GAS rules). */
    private val gas: GasContext? = null,
) {
    companion object {
        val GAME_MODE_BASES = EntryRules.GAME_MODE_BASES
        val GAMEPLAY_ABILITY_BASES = GasPolicyIndex.ENGINE_ABILITY_POLICIES.keys
        val ABILITY_TASK_BASES = setOf("UAbilityTask")
        private const val MAX_LISTED_CALLERS = 12

        fun analyze(text: CharSequence, index: UnrealSymbolIndex): List<Region> =
            FileAnalyzer(text, index).analyze(CppStructureParser.parse(text))

        const val POLICY_AUTHORITY_CAVEAT =
            "ServerOnly abilities activate only where the activating role (PlayerController, else avatar) is Authority. " +
                "On a client that only happens for an avatar that is authoritative there without a PlayerController."

        const val CLIENT_AUTHORITY_WORLD_NOTE =
            "\"Client(Authority)\" = a client process where the checked actor (for GAS: the ability system's OwnerActor) is locally authoritative."
    }

    private val lines = LineIndex(text)
    private val fileName = path?.substringAfterLast('/')?.substringAfterLast('\\') ?: ""
    private val rules = EntryRules(index, gas)
    private val policyFacts = ArrayList<PolicyFact>()
    private val regions = ArrayList<Region>()

    private val functionFacts = ArrayList<FunctionFact>()
    private val callFacts = ArrayList<CallSiteFact>()
    private val refFacts = ArrayList<FunctionRefFact>()
    private val bindingFacts = ArrayList<BindingFact>()
    private val broadcastFacts = ArrayList<BroadcastFact>()
    private val headerIndex = index as? HeaderIndex

    private data class State(
        val possible: ExecSet,
        val typical: ExecSet,
        /** World set implied by conditions alone (ignores the entry rule). */
        val condOnly: ExecSet,
        val constrained: Boolean,
        val entry: EntryRule?,
        val trail: List<Evidence>,
        val headline: String?,
        /** Authority kinds of the conditions that narrowed this state. */
        val authority: Set<AuthorityKind> = emptySet(),
        /** Typical set implied by conditions alone. */
        val condTypical: ExecSet = ALL,
        /** GAS ActivationModes of the current ability activation (ALL when unknown / not GAS). */
        val gasModes: ModeSet = ModeSet.ALL_MODES,
        val gasPolicy: String = "",
        val policySource: String = "",
    ) {
        /** Narrowing by [ALL] carries no information and leaves the state untouched. */
        fun narrow(set: ExecSet, typicalSet: ExecSet, auth: Set<AuthorityKind>, evidence: List<Evidence>, headline: String, modes: ModeSet = ModeSet.ALL_MODES) =
            if (set.isAll && typicalSet.isAll && modes.isAll) this
            else State(possible and set, typical and typicalSet, condOnly and set, constrained || !set.isAll || !typicalSet.isAll, entry, trail + evidence, headline, authority + auth, condTypical and typicalSet, gasModes and modes, gasPolicy, policySource)
    }

    fun analyze(parsed: ParsedFile): List<Region> {
        for (f in parsed.functions) analyzeFunction(f)
        return regions
    }

    /** Call-graph facts of the analyzed file (valid after [analyze]). */
    fun summary(): FileCallSummary = FileCallSummary(
        path, functionFacts.toList(), callFacts.toList(), refFacts.toList(), policyFacts.toList(), bindingFacts.toList(), broadcastFacts.toList(),
    )

    // ---------------------------------------------------------------------------------------------------------

    private var gameplayAbilityContext = false
    private var currentFn: FnKey? = null
    private var currentOwner: String? = null
    private var currentFnName = ""
    private var lambdaDepth = 0
    private var inConstructor = false
    /** Depth of if / loop / switch nesting inside the current function. */
    private var nesting = 0

    // Per-function knowledge for delegate / task receivers (no full type analysis: declarations and parameters only).
    private var lambdaCounter = 0
    private val lambdaKeys = HashMap<Int, FnKey>()
    private val varTypes = HashMap<String, String>()
    private val localVars = HashSet<String>()
    private val taskVars = HashMap<String, String>()

    private fun analyzeFunction(f: FunctionDef) {
        gameplayAbilityContext = f.ownerClass?.let { index.findBaseIn(it, GAMEPLAY_ABILITY_BASES) } != null
        inConstructor = f.isConstructorOrDestructor && !f.name.startsWith("~")
        nesting = 0
        lambdaCounter = 0
        lambdaKeys.clear()
        varTypes.clear()
        localVars.clear()
        taskVars.clear()
        varTypes.putAll(f.paramTypes)
        localVars.addAll(f.paramTypes.keys)
        val key = FnKey(f.ownerClass, f.name, f.paramCount)
        currentFn = key
        currentOwner = f.ownerClass
        currentFnName = f.name
        val defLine = line(f.nameStart)
        functionFacts += FunctionFact(key, path, fileName, defLine, f.isConstructorOrDestructor, f.isVirtual, f.isOverride)

        val entry = rules.ruleFor(f.ownerClass, f.name, defLine, path) ?: inferredRule(key)
        val state = when {
            entry != null && !entry.constrains -> State(ALL, ALL, ALL, false, null, entry.evidence, entry.headline, gasModes = entry.gasModes, gasPolicy = entry.gasPolicy, policySource = entry.policySource)
            entry != null -> State(entry.possible, entry.typical, ALL, true, entry, entry.evidence, entry.headline, gasModes = entry.gasModes, gasPolicy = entry.gasPolicy, policySource = entry.policySource)
            else -> inferredUnknownState(key) ?: State(ALL, ALL, ALL, false, null, emptyList(), null)
        }
        emit(f.nameStart, f.body.end, RegionKind.FUNCTION, state)
        analyzeSeq(f.body.stmts, state, HashMap())
        currentFn = null
    }

    private fun callerEvidence(c: CallerInfo): List<Evidence> {
        val cond = c.conditionText?.let { " — $it" } ?: ""
        val via = c.via
        if (via == null) {
            val kind = if (c.kind == CallKind.DIRECT) "" else " [${c.kind.label}]"
            return listOf(
                Evidence(
                    EvidenceKind.CALL_SITE, "Called from `${c.caller.display}` in a ${c.contextLabel} context$cond$kind",
                    location = "${c.fileName}:${c.line + 1}", targetPath = c.path, targetLine = c.line,
                ),
            )
        }
        val invocation = when (via.kind) {
            CallKind.ABILITY_TASK -> "task activated (ReadyForActivation) in `${c.caller.display}`"
            CallKind.TIMER -> "timer set (${via.api}) in `${c.caller.display}`"
            else -> "invoked in `${c.caller.display}`"
        }
        val out = ArrayList<Evidence>()
        out += Evidence(
            EvidenceKind.INDIRECT, "${via.kind.label.replaceFirstChar { it.uppercase() }} via `${via.delegateText}`: $invocation, a ${c.contextLabel} context$cond [link: ${via.linkQuality}]",
            location = "${c.fileName}:${c.line + 1}", targetPath = c.path, targetLine = c.line,
        )
        out += Evidence(
            EvidenceKind.INDIRECT, "Bound with ${via.api} (registration only; it does not run the callback). ${via.basis}",
            location = "${via.bindingFile}:${via.bindingLine + 1}", targetPath = via.bindingPath, targetLine = via.bindingLine,
        )
        via.note?.let { out += Evidence(EvidenceKind.UNDETERMINED, it) }
        return out
    }

    /** Entry rule built from the contexts of all known call sites (always Low: callers outside the analysis may exist). */
    private fun inferredRule(key: FnKey): EntryRule? {
        val inf = inferred[key] ?: return null
        if (!inf.known) return null
        val ev = ArrayList<Evidence>()
        inf.callers.take(MAX_LISTED_CALLERS).forEach { ev += callerEvidence(it) }
        if (inf.callers.size > MAX_LISTED_CALLERS) ev += Evidence(EvidenceKind.CALL_SITE, "… and ${inf.callers.size - MAX_LISTED_CALLERS} more call sites")
        ev += Evidence(
            EvidenceKind.CAVEAT,
            "Inferred from ${inf.callers.size} known call site(s) in the analyzed files. Callers in other modules, the engine, " +
                "Blueprint, reflection or code paths that were not resolved are not covered, so this function is not proven to run only in this context.",
        )
        ev += indirectCaveats(inf.callers)
        inf.notes.forEach { ev += Evidence(EvidenceKind.CAVEAT, it) }
        val indirect = inf.callers.count { it.via != null }
        val headline = when {
            indirect == 0 -> "Inferred from ${inf.callers.size} known call site(s)"
            indirect == inf.callers.size -> "Callback: inferred from ${indirect} traced invocation(s)"
            else -> "Inferred from ${inf.callers.size} known call site(s), $indirect of them callbacks"
        }
        return EntryRule(inf.possible, inf.typical, Confidence.LOW, headline, ev, null)
    }

    /** What an indirect callback path does not prove (lifetime, whether the event happens, ActivationMode at callback time). */
    private fun indirectCaveats(callers: List<CallerInfo>): List<Evidence> {
        val kinds = callers.mapNotNull { it.via?.kind }.toSet()
        val out = ArrayList<Evidence>()
        if (kinds.isNotEmpty()) {
            out += Evidence(EvidenceKind.CAVEAT, "A binding only registers the callback. The context comes from where it is invoked; whether that invocation happens at all is not analyzed.")
            out += Evidence(EvidenceKind.CAVEAT, "Lifetime: UObject bindings (AddDynamic, AddUObject, BindUObject, timers on a UObject) are skipped once the bound object is destroyed; raw / lambda bindings are not checked. This can only prevent the callback, not move it to another machine.")
        }
        if (CallKind.ABILITY_TASK in kinds) {
            out += Evidence(EvidenceKind.CAVEAT, "AbilityTask callbacks run in the ability instance that activated the task. Its ActivationMode can change before the callback (Predicting → Confirmed / Rejected); it is not tracked through callbacks.")
        }
        return out
    }

    /** Unknown function with call-graph explanations (unanalyzable callers and where it is called from). */
    private fun inferredUnknownState(key: FnKey): State? {
        val inf = inferred[key] ?: return null
        if (inf.known) return null
        val ev = ArrayList<Evidence>()
        inf.unknownReasons.distinct().take(MAX_LISTED_CALLERS).forEach { ev += Evidence(EvidenceKind.CAVEAT, "Unanalyzed call path: $it") }
        inf.callers.take(MAX_LISTED_CALLERS).forEach { ev += callerEvidence(it) }
        ev += indirectCaveats(inf.callers)
        inf.notes.forEach { ev += Evidence(EvidenceKind.CAVEAT, it) }
        val headline = if (inf.callers.isEmpty()) "Execution context depends on caller (unanalyzed call paths)"
        else "Called from ${inf.callers.size} known site(s), but some call paths cannot be analyzed"
        return State(ALL, ALL, ALL, false, null, ev, headline)
    }

    /** Gives each lambda of a statement its call-graph node (numbered in source order within the enclosing function). */
    private fun lambdaKeysFor(lambdas: List<LambdaDef>) {
        for (l in lambdas) lambdaKeys.getOrPut(l.start) { FnKey.lambda(currentOwner, currentFnName, ++lambdaCounter) }
    }

    /**
     * A lambda body is its own execution region: it runs when its invoker calls it, not where it is written. When the
     * call graph traced the invoker (timer, delegate broadcast), the body gets that context (Low); otherwise Unknown.
     */
    private fun analyzeLambda(l: LambdaDef) {
        val key = lambdaKeys[l.start] ?: FnKey.lambda(currentOwner, currentFnName, ++lambdaCounter).also { lambdaKeys[l.start] = it }
        val lambdaLine = line(l.start)
        functionFacts += FunctionFact(key, path, fileName, lambdaLine, false, false, false, isLambda = true)
        val ev = Evidence(EvidenceKind.LAMBDA, "Lambda body: runs whenever it is invoked (delegate, timer, async task...); the context depends on the invoker, not on the enclosing code.", lambdaLine)
        val entry = inferredRule(key)
        val state = when {
            entry != null -> State(entry.possible, entry.typical, ALL, true, entry, listOf(ev) + entry.evidence, "Lambda body — ${entry.headline.replaceFirstChar { it.lowercase() }}")
            else -> inferredUnknownState(key)?.let { s -> s.copy(trail = listOf(ev) + s.trail, headline = "Lambda body — context depends on the invoker") }
                ?: State(ALL, ALL, ALL, false, null, listOf(ev), "Lambda body — context depends on the invoker")
        }
        emit(l.body.start, l.body.end, RegionKind.LAMBDA, state)
        val outerFn = currentFn
        val outerTypes = HashMap(varTypes)
        currentFn = key
        lambdaDepth++
        // A lambda in a constructor is not part of construction itself.
        try {
            analyzeSeq(l.body.stmts, state, HashMap())
        } finally {
            lambdaDepth--
            currentFn = outerFn
            varTypes.clear(); varTypes.putAll(outerTypes)
        }
    }

    private fun analyzeStmt(s: Stmt, state: State, aliases: Map<String, Expr>) {
        if (s is BlockStmt) analyzeSeq(s.stmts, state, HashMap(aliases)) else analyzeSeq(listOf(s), state, HashMap(aliases))
    }

    private fun analyzeSeq(stmts: List<Stmt>, entryState: State, aliases: HashMap<String, Expr>) {
        var cur = entryState
        for ((idx, s) in stmts.withIndex()) {
            when (s) {
                is LabelStmt -> cur = entryState // reachable by jumping over earlier guards
                is BlockStmt -> analyzeSeq(s.stmts, cur, HashMap(aliases))
                is CompoundStmt -> {
                    record(s.headerCalls, cur)
                    nesting++
                    try { s.bodies.forEach { analyzeStmt(it, cur, aliases) } } finally { nesting-- }
                }
                is SimpleStmt -> {
                    lambdaKeysFor(s.lambdas)
                    s.localVar?.let { noteLocalVar(it) }
                    record(s.calls, cur, s.lambdas, s.localVar)
                    s.assignment?.let { recordPolicy(it) }
                    s.lambdas.forEach { analyzeLambda(it) }
                    s.constDecl?.let { aliases[it.name] = it.init }
                }
                is JumpStmt -> {
                    lambdaKeysFor(s.lambdas)
                    record(s.calls, cur, s.lambdas, null)
                    s.lambdas.forEach { analyzeLambda(it) }
                }
                is IfStmt -> {
                    record(s.condCalls, cur)
                    cur = analyzeIf(s, cur, aliases, stmts, idx)
                }
            }
        }
    }

    /** `NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::X;` in a member function of a class. */
    private fun recordPolicy(a: SimpleAssignment) {
        if (a.target != "NetExecutionPolicy") return
        val owner = currentOwner ?: return
        val kind = when {
            !inConstructor -> PolicyAssignmentKind.RUNTIME
            nesting > 0 || lambdaDepth > 0 -> PolicyAssignmentKind.CONSTRUCTOR_CONDITIONAL
            else -> PolicyAssignmentKind.CONSTRUCTOR
        }
        val value = if (a.valueParts.size <= 2) PolicySemantics.parse(a.valueParts.last()) else null
        policyFacts += PolicyFact(owner, value, kind, path, fileName, line(a.offset))
    }

    /** Remembers what a local variable / parameter is, for delegate and AbilityTask receivers later in the function. */
    private fun noteLocalVar(v: LocalVarSyntax) {
        if (v.isDeclaration) localVars += v.name
        val task = AbilityTaskCatalog.taskForFactory(v.initQualifier, v.initCall)
            ?: v.declaredType?.takeIf { AbilityTaskCatalog.task(it) != null }
        if (task != null) taskVars[v.name] = task else if (v.isDeclaration || v.initCall != null) taskVars.remove(v.name)
        val type = v.declaredType ?: v.initTemplateType
            ?: v.initQualifier?.takeIf { q -> AbilityTaskCatalog.task(q) != null || headerIndex?.findBaseIn(q, ABILITY_TASK_BASES) != null }
        if (type != null) varTypes[v.name] = type else if (v.isDeclaration) varTypes.remove(v.name)
    }

    /** Type of a simple receiver identifier: local variable / parameter, else a member of the current class chain. */
    private fun receiverType(name: String): String? =
        varTypes[name] ?: currentOwner?.let { o -> headerIndex?.findMember(o, name)?.type }

    /**
     * Records call sites with the world sets implied by the conditions on the path inside the current function, and
     * the indirect-call facts of the statement: timer / delegate / AbilityTask bindings and delegate invocations.
     * Function references consumed by a recognized binding are not reported as plain references.
     */
    private fun record(calls: CallsInRange, st: State, lambdas: List<LambdaDef> = emptyList(), localVar: LocalVarSyntax? = null) {
        val caller = currentFn ?: return
        if (calls === CallsInRange.EMPTY) return
        val condText = if (st.condOnly.isAll && st.condTypical.isAll) null else st.headline
        for (c in calls.calls) {
            callFacts += CallSiteFact(
                caller, c.name, c.qualifier, c.receiver, c.argCount, c.staticClassArg, st.condOnly, st.condTypical, lambdaDepth > 0,
                path, fileName, line(c.offset), condText, c.receiverChain,
            )
        }
        val consumedRefs = HashSet<Int>()
        val consumedCalls = HashSet<Int>()
        fun within(offset: Int, c: CallSiteSyntax) = c.argsStart >= 0 && offset in c.argsStart until c.argsEnd
        fun bind(kind: BindingKind, c: CallSiteSyntax, delegateText: String, member: String?, ownerType: String?, localDelegate: String?, taskVar: String? = null, taskClass: String? = null) {
            val ref = calls.refs.firstOrNull { within(it.offset, c) && it.offset !in consumedRefs }
            val lambda = lambdas.firstOrNull { within(it.start, c) }?.let { lambdaKeys[it.start] }
            if (ref == null && lambda == null && localDelegate == null) return
            ref?.let { consumedRefs += it.offset }
            calls.calls.forEach { inner -> if (inner !== c && within(inner.offset, c)) consumedCalls += inner.offset }
            val targetQ = ref?.qualifier?.takeIf { it != "ThisClass" }
            bindingFacts += BindingFact(
                kind, c.name, if (lambda != null) null else targetQ ?: currentOwner, if (lambda != null) null else ref?.name, lambda,
                currentOwner, delegateText, member, ownerType, localDelegate, taskVar, taskClass,
                caller, st.condOnly, st.condTypical, condText, path, fileName, line(c.offset),
            )
        }
        // Timers first: they consume a nested FTimerDelegate::CreateXxx(...) argument.
        for (c in calls.calls) {
            if (c.name !in DelegateApis.TIMER || c.offset in consumedCalls) continue
            val delegateArg = c.simpleArgs.drop(1).firstOrNull { it != null && it != "this" && it in localVars && taskVars[it] == null }
            bind(BindingKind.TIMER, c, delegateArg ?: "timer", null, null, delegateArg)
        }
        for (c in calls.calls) {
            if (c.offset in consumedCalls) continue
            val isAddValue = c.name in DelegateApis.ADD_VALUE && calls.calls.any { it.name in DelegateApis.CREATE && within(it.offset, c) }
            if ((c.name in DelegateApis.BIND || isAddValue) && c.receiverChain.isNotEmpty()) {
                val chain = c.receiverChain
                val member = chain.last()
                val base = chain.dropLast(1).filter { it != "this" }
                val text = chain.joinToString("->")
                when {
                    member == "?" || member.endsWith("()") -> bind(BindingKind.DELEGATE, c, text, null, null, null)
                    base.isEmpty() && member in localVars -> bind(BindingKind.DELEGATE, c, text, member, null, member)
                    base.isEmpty() -> bind(BindingKind.DELEGATE, c, text, member, currentOwner, null)
                    base.size == 1 && taskVars[base[0]] != null ->
                        bind(BindingKind.ABILITY_TASK, c, text, member, taskVars[base[0]], null, base[0], taskVars[base[0]])
                    base.size == 1 && !base[0].endsWith("()") && base[0] != "?" -> bind(BindingKind.DELEGATE, c, text, member, receiverType(base[0]), null)
                    else -> bind(BindingKind.DELEGATE, c, text, member, null, null)
                }
            }
        }
        for (c in calls.calls) {
            if (c.name !in DelegateApis.CREATE || c.offset in consumedCalls) continue
            // `FTimerDelegate D = FTimerDelegate::CreateUObject(this, &AFoo::Tick);` -> local delegate D.
            val v = localVar?.takeIf { it.initCall == c.name } ?: continue
            bind(BindingKind.DELEGATE, c, v.name, v.name, null, v.name)
        }
        for (c in calls.calls) {
            if (c.name !in DelegateApis.INVOKE || c.receiverChain.isEmpty()) continue
            val chain = c.receiverChain
            val member = chain.last()
            if (member == "?" || member.endsWith("()")) continue
            val base = chain.dropLast(1).filter { it != "this" }
            val local = base.isEmpty() && member in localVars
            val ownerType = when {
                local -> null
                base.isEmpty() -> currentOwner
                base.size == 1 && !base[0].endsWith("()") && base[0] != "?" -> receiverType(base[0])
                else -> null
            }
            broadcastFacts += BroadcastFact(c.name, member, ownerType, if (local) member else null, caller, st.condOnly, st.condTypical, condText, path, fileName, line(c.offset))
        }
        for (r in calls.refs) {
            if (r.offset in consumedRefs) continue
            refFacts += FunctionRefFact(r.qualifier, r.name, r.kind, currentOwner, path, fileName, line(r.offset))
        }
    }

    /** Analyzes an if statement and returns the state for the statements following it. */
    private fun analyzeIf(s: IfStmt, cur: State, aliases: HashMap<String, Expr>, seq: List<Stmt>, idx: Int): State {
        val r = ConditionInterpreter(aliases, text, gameplayAbilityContext).interpret(s.cond)
        if (!r.recognized) {
            nesting++
            try {
                analyzeStmt(s.thenStmt, cur, aliases)
                s.elseStmt?.let { analyzeStmt(it, cur, aliases) }
            } finally {
                nesting--
            }
            return cur
        }
        val condText = condText(s)
        val ifLine = line(s.start)
        val notes = r.notes.map { Evidence(EvidenceKind.CAVEAT, it) }
        fun cond(text: String) = Evidence(EvidenceKind.CONDITION, text, ifLine, targetPath = path, targetLine = ifLine)

        val thenState = cur.narrow(r.whenTrue, r.typicalTrue, r.authority, listOf(cond("Inside `if ($condText)` — condition is true")) + notes, gasHeadline(cur, r.modesTrue, "`$condText` is true"), r.modesTrue)
        val elseState = cur.narrow(r.whenFalse, r.typicalFalse, r.authority, listOf(cond("In the else branch of `if ($condText)` — condition is false")) + notes, gasHeadline(cur, r.modesFalse, "`$condText` is false"), r.modesFalse)

        if (thenState !== cur) branchRange(s.thenStmt).let { (a, b) -> emit(a, b, RegionKind.BRANCH, thenState) }
        if (elseState !== cur) s.elseStmt?.let { e -> branchRange(e).let { (a, b) -> emit(a, b, RegionKind.BRANCH, elseState) } }
        nesting++
        try {
            analyzeStmt(s.thenStmt, thenState, aliases)
            s.elseStmt?.let { analyzeStmt(it, elseState, aliases) }
        } finally {
            nesting--
        }

        val thenExits = exits(s.thenStmt)
        val elseExits = s.elseStmt?.let { exits(it) } ?: false
        val after = when {
            thenExits && !elseExits -> cur.narrow(
                r.whenFalse, r.typicalFalse, r.authority,
                listOf(Evidence(EvidenceKind.EARLY_EXIT, "After the guard `if ($condText)` that always exits — code below runs only when it is false", ifLine, targetPath = path, targetLine = ifLine)) + notes,
                "after early exit: `$condText` is false", r.modesFalse,
            )
            elseExits && !thenExits -> cur.narrow(
                r.whenTrue, r.typicalTrue, r.authority,
                listOf(Evidence(EvidenceKind.EARLY_EXIT, "After `if ($condText) … else` whose else branch always exits — code below runs only when it is true", ifLine, targetPath = path, targetLine = ifLine)) + notes,
                "after early exit: `$condText` is true", r.modesTrue,
            )
            else -> return cur
        }
        if (after === cur) return cur
        // The narrowed region spans the following statements up to the next label (labels are reachable by jumps).
        val rest = seq.subList(idx + 1, seq.size).takeWhile { it !is LabelStmt }
        if (rest.isNotEmpty()) emit(rest.first().start, rest.last().end, RegionKind.AFTER_GUARD, after)
        return after
    }

    /**
     * Headline for a branch narrowed by a condition on *this* activation's ActivationMode inside an ability with a
     * known policy, e.g. "GAS activation authority branch" / "Predicted activation path".
     */
    private fun gasHeadline(cur: State, modes: ModeSet, plain: String): String {
        if (modes.isAll || cur.gasPolicy.isEmpty() || cur.gasPolicy == "undetermined") return plain
        val remaining = cur.gasModes and modes
        return when {
            remaining == ModeSet.AUTHORITY_MODE -> "GAS activation authority branch ($plain)"
            cur.gasPolicy == NetExecutionPolicy.LocalPredicted.name && (remaining and ModeSet.AUTHORITY_MODE).isEmpty && !(remaining and ModeSet.PREDICTING).isEmpty ->
                "Predicted activation path ($plain)"
            cur.gasPolicy == NetExecutionPolicy.ServerInitiated.name && (remaining and ModeSet.AUTHORITY_MODE).isEmpty ->
                "Client confirmed activation ($plain)"
            (remaining and ModeSet.AUTHORITY_MODE).isEmpty && !remaining.isEmpty -> "Non-authority activation ($plain)"
            else -> plain
        }
    }

    /** True when control never falls through the end of [s]. */
    private fun exits(s: Stmt): Boolean = when (s) {
        is JumpStmt -> true
        is BlockStmt -> {
            var exited = false
            for (x in s.stmts) {
                if (x is LabelStmt) exited = false
                else if (exits(x)) exited = true
            }
            exited
        }
        is IfStmt -> s.elseStmt != null && exits(s.thenStmt) && exits(s.elseStmt)
        else -> false
    }

    private fun branchRange(s: Stmt): Pair<Int, Int> =
        if (s is BlockStmt && s.stmts.isNotEmpty()) s.innerStart to s.innerEnd else s.start to s.end

    private fun condText(s: IfStmt): String {
        val raw = text.subSequence(s.condStart.coerceAtMost(text.length), s.condEnd.coerceAtMost(text.length)).toString()
        val collapsed = raw.replace(Regex("\\s+"), " ").trim()
        return if (collapsed.length > 80) collapsed.take(77) + "..." else collapsed
    }

    private fun line(offset: Int) = lines.lineOf(offset)

    // ---------------------------------------------------------------------------------------------------------
    // Classification
    // ---------------------------------------------------------------------------------------------------------

    private enum class Side { SERVER, CLIENT, BOTH, STANDALONE_ONLY, NONE }

    private class Cls(val side: Side, val authorityCaveat: Boolean)

    private fun classify(set: ExecSet): Cls {
        val server = set.intersects(SERVER_PROCESS)
        val proxy = set.intersects(PROXY)
        val clientAuthority = set.intersects(CA)
        return when {
            set.isEmpty -> Cls(Side.NONE, false)
            server && !proxy && !clientAuthority -> Cls(Side.SERVER, false)
            server && !proxy && clientAuthority -> Cls(Side.SERVER, true)
            server && proxy -> Cls(Side.BOTH, false)
            proxy || clientAuthority -> Cls(Side.CLIENT, false)
            else -> Cls(Side.STANDALONE_ONLY, false)
        }
    }

    private fun Side.toContext() = when (this) {
        Side.SERVER -> NetContext.SERVER
        Side.CLIENT -> NetContext.CLIENT
        Side.BOTH -> NetContext.BOTH
        else -> NetContext.UNKNOWN
    }

    private class Resolved(
        val context: NetContext,
        val confidence: Confidence,
        val headline: String,
        val caveats: List<Evidence>,
        val confidenceReason: String,
    )

    private fun authorityCaveats(st: State): List<Evidence> {
        val out = ArrayList<Evidence>()
        if (AuthorityKind.GAS_ACTIVATION in st.authority) out += Evidence(EvidenceKind.CAVEAT, ConditionInterpreter.GAS_AUTHORITY_CAVEAT)
        if (AuthorityKind.ACTOR in st.authority) out += Evidence(EvidenceKind.CAVEAT, ConditionInterpreter.AUTHORITY_CAVEAT)
        if (st.authority.isEmpty()) {
            out += if (st.gasPolicy.isNotEmpty()) Evidence(EvidenceKind.CAVEAT, POLICY_AUTHORITY_CAVEAT)
            else Evidence(EvidenceKind.CAVEAT, ConditionInterpreter.AUTHORITY_CAVEAT)
        }
        return out
    }

    private fun authorityReasonKind(st: State): String = when {
        AuthorityKind.GAS_ACTIVATION in st.authority && AuthorityKind.ACTOR !in st.authority -> "GAS activation authority"
        st.authority.isEmpty() && st.gasPolicy.isNotEmpty() -> "the ${st.gasPolicy} policy"
        else -> "actor authority"
    }

    private fun resolve(st: State): Resolved {
        if (st.gasModes.isEmpty) {
            return Resolved(
                NetContext.UNKNOWN, Confidence.LOW, "Not expected to execute here",
                listOf(Evidence(EvidenceKind.CAVEAT, "The GAS conditions contradict the ActivationModes allowed by NetExecutionPolicy ${st.gasPolicy} (e.g. `!HasAuthority(&ActivationInfo)` in a ServerOnly ability), unless a Blueprint subclass changes the policy.")),
                "The conditions contradict the ability's NetExecutionPolicy.",
            )
        }
        if (!st.constrained) {
            return Resolved(
                NetContext.UNKNOWN, Confidence.LOW, st.headline ?: "Execution context depends on caller", emptyList(),
                "No entry rule or recognized condition applies here, so the caller decides where this runs.",
            )
        }
        if (st.possible.isEmpty) {
            return Resolved(
                NetContext.UNKNOWN, Confidence.LOW, "Not expected to execute here",
                listOf(Evidence(EvidenceKind.CAVEAT, "The conditions contradict the enclosing context (e.g. `!HasAuthority()` inside a Server RPC), so this code should never run in it.")),
                "The conditions contradict the enclosing context.",
            )
        }
        val headline = st.headline ?: "Context narrowed by conditions"
        val cp = classify(st.possible)
        val ct = if (st.typical.isEmpty) null else classify(st.typical)
        val caveats = ArrayList<Evidence>()
        if (cp.authorityCaveat) caveats += authorityCaveats(st)
        if (SA in st.possible && cp.side != Side.STANDALONE_ONLY) caveats += Evidence(EvidenceKind.CAVEAT, "Also runs in standalone (non-networked) games.")
        if (CA in st.possible) caveats += Evidence(EvidenceKind.CAVEAT, CLIENT_AUTHORITY_WORLD_NOTE)

        return when (cp.side) {
            Side.SERVER, Side.CLIENT -> {
                if (ct != null && ct.side != cp.side && (ct.side == Side.SERVER || ct.side == Side.CLIENT)) {
                    Resolved(
                        NetContext.UNKNOWN, Confidence.LOW, "Conflicting evidence",
                        listOf(Evidence(EvidenceKind.CAVEAT, "The function's entry rule usually means ${ct.side.toContext().label}, but the conditions here point to ${cp.side.toContext().label}. The real side depends on ownership and call site.")),
                        "The entry rule and the conditions point to different sides.",
                    )
                } else {
                    val side = cp.side.toContext().label
                    var conf = if (cp.authorityCaveat) Confidence.MEDIUM else Confidence.HIGH
                    var reason = if (cp.authorityCaveat) {
                        "$side in the usual case, but ${authorityReasonKind(st)} also allows a client-side authority case (see Limits)."
                    } else {
                        "Every possible execution world is on the $side side."
                    }
                    val entry = st.entry
                    if (entry != null && classify(st.condOnly).side != cp.side && entry.cap != Confidence.HIGH && conf != entry.cap) {
                        conf = weaker(conf, entry.cap)
                        reason = "Relies on the entry rule \"${entry.headline}\", whose confidence is ${entry.cap.label}."
                    }
                    Resolved(cp.side.toContext(), conf, headline, caveats, reason)
                }
            }
            Side.BOTH -> {
                val entry = st.entry
                if (ct != null && (ct.side == Side.SERVER || ct.side == Side.CLIENT)) {
                    entry?.typicalNote?.let { caveats += Evidence(EvidenceKind.CAVEAT, it) }
                    if (cp.authorityCaveat || ct.authorityCaveat) caveats += authorityCaveats(st)
                    val conf = weaker(Confidence.MEDIUM, entry?.cap ?: Confidence.MEDIUM)
                    Resolved(
                        ct.side.toContext(), conf, headline, caveats,
                        "Possible on both sides; ${ct.side.toContext().label} is the typical case" +
                            (entry?.let { " for \"${it.headline}\"" } ?: "") + ".",
                    )
                } else {
                    val conf = entry?.cap ?: Confidence.HIGH
                    Resolved(
                        NetContext.BOTH, conf, headline, caveats,
                        if (entry != null) "Runs on both sides according to \"${entry.headline}\" (${conf.label})." else "The conditions allow both server and client worlds.",
                    )
                }
            }
            Side.STANDALONE_ONLY -> Resolved(NetContext.UNKNOWN, Confidence.LOW, "Standalone (non-networked) only", caveats, "Only a standalone (non-networked) world remains.")
            Side.NONE -> Resolved(NetContext.UNKNOWN, Confidence.LOW, headline, caveats, "No world remains.")
        }
    }

    private fun emit(start: Int, end: Int, kind: RegionKind, st: State) {
        if (end <= start) return
        val r = resolve(st)
        val title = "${r.context.label} — ${r.headline}"
        regions += Region(
            start, end, kind, r.context, r.confidence, title, st.trail + r.caveats, st.possible.toString(),
            keyCondition = r.headline,
            confidenceReason = r.confidenceReason,
            authorityConditional = st.authority.isNotEmpty(),
            typicalWorlds = st.typical.toString(),
            gasPolicy = st.gasPolicy,
            activationModes = if (st.gasPolicy.isNotEmpty() && !st.gasModes.isAll) st.gasModes.toString() else "",
            policySource = st.policySource,
        )
    }
}
