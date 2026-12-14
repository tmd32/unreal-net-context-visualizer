package com.uncv.engine.cli

import com.uncv.engine.analysis.FileAnalyzer
import com.uncv.engine.analysis.HeaderIndex
import com.uncv.engine.analysis.HeaderSummary
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.RegionKind
import com.uncv.engine.parse.CppStructureParser
import java.io.File
import java.nio.charset.Charset

/** Robustness / performance sweep: `BulkCli <sourceRoot>...` parses every header and analyzes every .cpp. */
fun main(args: Array<String>) {
    val skip = setOf("Intermediate", "Binaries", "Saved", "DerivedDataCache", "ThirdParty", ".git")
    val files = args.flatMap { root ->
        File(root).walkTopDown().onEnter { it.name !in skip }.filter { it.isFile && it.extension in setOf("h", "hpp", "cpp", "inl") }.toList()
    }
    val headers = files.filter { it.extension != "cpp" }
    val sources = files.filter { it.extension == "cpp" }
    var failures = 0

    val t0 = System.nanoTime()
    val summaries = headers.mapNotNull { h ->
        try {
            val text = read(h)
            HeaderSummary.from(h.name, text, CppStructureParser.parse(text))
        } catch (e: Throwable) {
            failures++; System.err.println("HEADER FAIL ${h.path}: $e"); null
        }
    }
    val index = HeaderIndex(summaries)
    val tIndex = (System.nanoTime() - t0) / 1_000_000
    println("headers=${headers.size} rpcs=${index.rpcCount} classes=${index.classCount} indexTime=${tIndex}ms")

    val byContext = HashMap<String, Int>()
    var functions = 0
    var slowest = 0L to ""
    var bytes = 0L
    val t1 = System.nanoTime()
    for (f in sources) {
        try {
            val text = read(f)
            bytes += text.length
            val s = System.nanoTime()
            val regions = FileAnalyzer.analyze(text, index)
            val ms = (System.nanoTime() - s) / 1_000_000
            if (ms > slowest.first) slowest = ms to "${f.path} (${text.length / 1024} KB)"
            for (r in regions) {
                if (r.kind == RegionKind.FUNCTION) functions++
                if (r.context != NetContext.UNKNOWN || r.kind != RegionKind.FUNCTION) {
                    val key = "${r.kind}/${r.context}/${r.confidence}"
                    byContext[key] = (byContext[key] ?: 0) + 1
                }
            }
        } catch (e: Throwable) {
            failures++; System.err.println("SOURCE FAIL ${f.path}: $e"); e.printStackTrace()
        }
    }
    val tAnalyze = (System.nanoTime() - t1) / 1_000_000
    println("sources=${sources.size} (${bytes / 1024 / 1024} MB chars) functions=$functions analyzeTime=${tAnalyze}ms slowest=${slowest.first}ms ${slowest.second}")
    byContext.entries.sortedBy { it.key }.forEach { println("  ${it.key} = ${it.value}") }
    println("failures=$failures")
}

private fun read(f: File): String {
    val bytes = f.readBytes()
    return try {
        Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("﻿")
    } catch (_: java.nio.charset.CharacterCodingException) {
        String(bytes, Charset.forName("windows-1252"))
    }
}
