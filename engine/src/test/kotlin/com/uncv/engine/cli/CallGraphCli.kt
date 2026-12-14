package com.uncv.engine.cli

import com.uncv.engine.analysis.CallGraph
import com.uncv.engine.analysis.FileAnalyzer
import com.uncv.engine.analysis.HeaderIndex
import com.uncv.engine.analysis.HeaderSummary
import com.uncv.engine.parse.CppStructureParser
import java.io.File
import java.nio.charset.Charset
import kotlin.system.measureTimeMillis

/**
 * Call-graph sweep over real projects: `CallGraphCli <depth> <samples> <root>...`
 * Prints per-stage timing, graph statistics and a sample of inferred functions (with their call sites) for manual review.
 */
fun main(args: Array<String>) {
    val depth = args[0].toInt()
    val samples = args[1].toInt()
    val skip = setOf("Intermediate", "Binaries", "Saved", "DerivedDataCache", "ThirdParty", ".git")
    val files = args.drop(2).flatMap { root ->
        File(root).walkTopDown().onEnter { it.name !in skip }.filter { it.isFile && it.extension in setOf("h", "hpp", "cpp", "inl") }.toList()
    }
    val texts = HashMap<String, String>()
    val tRead = measureTimeMillis { files.forEach { texts[it.path.replace('\\', '/')] = read(it) } }
    lateinit var parsed: Map<String, com.uncv.engine.parse.ParsedFile>
    val tParse = measureTimeMillis { parsed = texts.mapValues { CppStructureParser.parse(it.value) } }
    lateinit var index: HeaderIndex
    val tIndex = measureTimeMillis { index = HeaderIndex(texts.map { (p, t) -> HeaderSummary.from(File(p).name, t, parsed.getValue(p), p) }) }
    lateinit var summaries: List<com.uncv.engine.analysis.FileCallSummary>
    val tSummaries = measureTimeMillis {
        summaries = texts.map { (p, t) -> FileAnalyzer(t, index, p).also { it.analyze(parsed.getValue(p)) }.summary() }
    }
    lateinit var graph: CallGraph
    val tGraph = measureTimeMillis { graph = CallGraph(summaries, index, depth) }
    lateinit var inferred: Map<com.uncv.engine.analysis.FnKey, com.uncv.engine.analysis.InferredEntry>
    val tProp = measureTimeMillis { inferred = graph.propagate() }

    val calls = summaries.sumOf { it.calls.size }
    println("files=${files.size} functions=${graph.functionCount} callSites=$calls edges=${graph.edgeCount} unresolvedCalls=${graph.unresolvedCalls} rpcBoundaryCalls=${graph.rpcBoundaryCalls}")
    println("time ms: read=$tRead parse=$tParse index=$tIndex callSummaries=$tSummaries graphBuild=$tGraph propagate=$tProp (depth=$depth)")

    val known = inferred.filterValues { it.known }
    val unknown = inferred.filterValues { !it.known }
    val bySide = known.values.groupingBy { CallGraph.sideLabel(it.possible, it.typical) }.eachCount()
    println("inferred known=${known.size} $bySide  unknown-with-reasons=${unknown.size}")
    val reasonCats = unknown.values.flatMap { it.unknownReasons }.groupingBy { r ->
        when {
            r.startsWith("Overrides") -> "virtual override"
            r.startsWith("Exposed to Blueprint") -> "Blueprint/console"
            r.contains("delegate") || r.contains("by name") -> "delegate/timer/name binding"
            r.startsWith("Constructor") -> "ctor/dtor"
            r.contains("lambda") -> "inside lambda"
            r.contains("maximum call depth") -> "depth limit"
            r.contains("call cycle") -> "unresolved cycle/depth"
            r.contains("whose own context is unknown") -> "unknown-context caller"
            else -> "other"
        }
    }.eachCount()
    println("unknown reasons: $reasonCats")
    known.entries.sortedBy { it.key.display }.filter { it.value.callers.size <= 4 }.take(samples).forEach { (k, v) ->
        println("  ${k.display}(${k.params}) => ${CallGraph.sideLabel(v.possible, v.typical)} depth=${v.depth}")
        v.callers.forEach { c -> println("      <- ${c.caller.display} [${c.contextLabel}] ${c.kind.label} ${c.fileName}:${c.line + 1}${c.conditionText?.let { " when $it" } ?: ""}") }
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
