package com.uncv.engine.cli

import com.uncv.engine.analysis.BlueprintPolicyData
import com.uncv.engine.analysis.BlueprintSnapshot
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.ProjectAnalyzer
import com.uncv.engine.analysis.RegionLayout
import java.io.File
import java.nio.charset.Charset
import kotlin.system.measureTimeMillis

/**
 * Debug tool: `AnalyzeCli <file.cpp> [sourceRoot] [blueprintPolicies.json]` — runs the whole-project pipeline (headers,
 * call graph, GAS policies, optional Blueprint data) over every C++ file under sourceRoot and prints the file's regions.
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "usage: <file> [sourceRoot] [blueprintPolicies.json]" }
    val file = File(args[0]).absoluteFile
    val root = args.getOrNull(1)?.takeIf { it.isNotBlank() }?.let(::File) ?: file.parentFile
    val files = LinkedHashMap<String, CharSequence>()
    root.walkTopDown().filter { it.isFile && it.extension.lowercase() in setOf("h", "hpp", "cpp", "inl") }.forEach { files[it.absolutePath] = read(it) }
    files[file.absolutePath] = read(file)
    val bp = args.getOrNull(2)?.let { p -> BlueprintSnapshot.check(BlueprintPolicyData.parse(File(p).readText(), p), { f -> File(f).takeIf { it.isFile }?.let { it.length() to it.lastModified() } }) }
    lateinit var project: ProjectAnalyzer
    val ms = measureTimeMillis { project = ProjectAnalyzer(files, blueprints = bp) }
    println("Analyzed ${files.size} files in ${ms}ms (${project.index.rpcCount} RPCs, ${project.graph.functionCount} functions); bindings ${project.graph.bindingStats}")
    bp?.let { println("Blueprint data: ${it.data.abilities.size} abilities, fresh=${it.isFresh}, stale=${it.staleAssets.size}") }
    val text = files.getValue(file.absolutePath)
    val lines = LineIndex(text)
    val regions = project.regions(file.absolutePath)
    for (r in regions.sortedBy { it.startOffset }) {
        println("[${lines.lineOf(r.startOffset) + 1}-${lines.lineOf(r.endOffset - 1) + 1}] ${r.kind} ${r.context}/${r.confidence}: ${r.title}  ${r.worlds}" +
            (if (r.gasPolicy.isNotEmpty()) "  policy=${r.gasPolicy} [${r.policySource}]" else ""))
        r.evidence.forEach { println("      - ${it.kind}: ${it.text}${it.location?.let { l -> " ($l)" } ?: ""}") }
    }
    println("--- segments")
    RegionLayout.flatten(regions, lines).forEach { println("  lines ${it.startLine + 1}-${it.endLine + 1}: ${it.region.context}/${it.region.confidence} ${it.region.title}") }
}

private fun read(f: File): String {
    val bytes = f.readBytes()
    return try {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("﻿")
    } catch (_: java.nio.charset.CharacterCodingException) {
        String(bytes, Charset.forName("windows-1252"))
    }
}
