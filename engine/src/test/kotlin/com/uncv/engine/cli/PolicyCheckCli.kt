package com.uncv.engine.cli

import com.uncv.engine.analysis.BlueprintPolicyData
import com.uncv.engine.analysis.CallGraph
import com.uncv.engine.analysis.FileAnalyzer
import com.uncv.engine.analysis.GasPolicyIndex
import com.uncv.engine.analysis.HeaderIndex
import com.uncv.engine.analysis.HeaderSummary
import com.uncv.engine.analysis.PolicyResolution
import com.uncv.engine.parse.CppStructureParser
import java.io.File

/**
 * `PolicyCheckCli <blueprintPolicies.json> <sourceRoot>...` — compares the C++ static NetExecutionPolicy analysis with
 * the native class default objects extracted in the Unreal Editor (independent ground truth for compiled classes).
 */
fun main(args: Array<String>) {
    val data = BlueprintPolicyData.parse(File(args[0]).readText())
    val skip = setOf("Intermediate", "Binaries", "Saved", "DerivedDataCache", "ThirdParty", ".git")
    val texts = args.drop(1).flatMap { r -> File(r).walkTopDown().onEnter { it.name !in skip }.filter { it.isFile && it.extension in setOf("h", "hpp", "cpp", "inl") }.toList() }
        .associate { it.path.replace('\\', '/') to it.readText() }
    val parsed = texts.mapValues { CppStructureParser.parse(it.value) }
    val index = HeaderIndex(texts.map { (p, t) -> HeaderSummary.from(File(p).name, t, parsed.getValue(p), p) })
    val summaries = texts.map { (p, t) -> FileAnalyzer(t, index, p).also { it.analyze(parsed.getValue(p)) }.summary() }
    val policies: GasPolicyIndex = CallGraph(summaries, index, 4).gasPolicies
    var match = 0
    var differ = 0
    var notIndexed = 0
    for (n in data.natives.sortedBy { it.cppName }) {
        val static = when (val r = policies.resolve(n.cppName)) {
            is PolicyResolution.Explicit -> r.policy
            is PolicyResolution.Default -> r.policy
            else -> null
        }
        val verdict = when {
            static == null -> { notIndexed++; "not resolved statically" }
            static == n.netExecutionPolicy -> { match++; "match" }
            else -> { differ++; "DIFFERENT" }
        }
        println("  ${n.cppName}: CDO=${n.netExecutionPolicy} static=$static -> $verdict")
    }
    println("match=$match different=$differ notResolved=$notIndexed (of ${data.natives.size} native classes in the extraction)")
}
