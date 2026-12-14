package com.uncv.engine.cli

import com.uncv.engine.analysis.CallGraph
import com.uncv.engine.analysis.FileAnalyzer
import com.uncv.engine.analysis.HeaderIndex
import com.uncv.engine.analysis.HeaderSummary
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.PolicyResolution
import com.uncv.engine.analysis.RegionLayout
import com.uncv.engine.model.RegionKind
import com.uncv.engine.parse.CppStructureParser
import java.io.File
import java.nio.charset.Charset
import kotlin.system.measureTimeMillis

/** GAS report for real projects: `GasCli <root>...` — ability policies, ActivateAbility results, activation requests. */
fun main(args: Array<String>) {
    val skip = setOf("Intermediate", "Binaries", "Saved", "DerivedDataCache", "ThirdParty", ".git")
    val files = args.flatMap { root ->
        File(root).walkTopDown().onEnter { it.name !in skip }.filter { it.isFile && it.extension in setOf("h", "hpp", "cpp", "inl") }.toList()
    }
    val texts = files.associate { it.path.replace('\\', '/') to read(it) }
    val parsed = texts.mapValues { CppStructureParser.parse(it.value) }
    val index = HeaderIndex(texts.map { (p, t) -> HeaderSummary.from(File(p).name, t, parsed.getValue(p), p) })
    lateinit var graph: CallGraph
    val ms = measureTimeMillis {
        val summaries = texts.map { (p, t) -> FileAnalyzer(t, index, p).also { it.analyze(parsed.getValue(p)) }.summary() }
        graph = CallGraph(summaries, index, 4)
        graph.propagate()
    }
    val gas = graph.gasContext()
    val abilities = parsed.values.flatMap { it.classes }.map { it.name }.distinct().filter { gas.policies.isAbility(it) }.sorted()
    println("files=${files.size} abilityClasses=${abilities.size} policyFacts=${parsed.size} analysisMs=$ms")
    for (c in abilities) {
        val r = gas.policies.resolve(c)
        val text = when (r) {
            is PolicyResolution.Explicit -> "${r.policy} (from ${r.sourceClass}${r.fact?.let { " ${it.fileName}:${it.line + 1}" } ?: " [engine]"})"
            is PolicyResolution.Default -> "${r.policy} (engine default; not assigned in C++)"
            is PolicyResolution.Unresolved -> "UNRESOLVED: ${r.reasons}"
            PolicyResolution.NotAbility -> "not an ability"
        }
        println("  $c => $text")
    }
    println("activation requests: ${gas.requests.size} (unlinked ${gas.unlinkedRequests})")
    gas.requests.take(15).forEach { println("  ${it.api} [${it.kind}] target=${it.targetClass} from ${it.caller.display} (${it.callerContext}) ${it.fileName}:${it.line + 1}") }

    println("ActivateAbility results:")
    for ((p, pf) in parsed) {
        val defs = pf.functions.filter { it.name == "ActivateAbility" && it.ownerClass != null && gas.policies.isAbility(it.ownerClass!!) }
        if (defs.isEmpty()) continue
        val regions = FileAnalyzer(texts.getValue(p), index, p, emptyMap(), gas).analyze(pf)
        val lines = LineIndex(texts.getValue(p))
        for (d in defs) {
            val inFn = regions.filter { it.startOffset >= d.nameStart && it.endOffset <= d.body.end }
            val fn = inFn.first { it.kind == RegionKind.FUNCTION }
            println("  ${d.qualifiedName} [${File(p).name}:${lines.lineOf(d.nameStart) + 1}] => ${fn.context}/${fn.confidence} ${fn.title}  modes=${fn.activationModes}")
            inFn.filter { it.kind != RegionKind.FUNCTION && it.kind != RegionKind.LAMBDA }.forEach { b ->
                println("      line ${lines.lineOf(b.startOffset) + 1}: ${b.context}/${b.confidence} ${b.title}  modes=${b.activationModes}")
            }
        }
    }
}

private fun read(f: File): String {
    val bytes = f.readBytes()
    return try {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("﻿")
    } catch (_: java.nio.charset.CharacterCodingException) {
        String(bytes, Charset.forName("windows-1252"))
    }
}
