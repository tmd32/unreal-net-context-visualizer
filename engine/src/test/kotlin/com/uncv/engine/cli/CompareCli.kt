package com.uncv.engine.cli

import com.uncv.engine.analysis.BlueprintPolicyData
import com.uncv.engine.analysis.BlueprintSnapshot
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.ProjectAnalyzer
import com.uncv.engine.analysis.RegionLayout
import java.io.File
import java.net.URLClassLoader
import java.nio.charset.Charset
import java.util.zip.ZipFile
import kotlin.system.measureTimeMillis

/**
 * Regression / false-positive check on real projects:
 *   `CompareCli <previous release .zip> <blueprintPolicies.json | -> <sourceRoot>...`
 *
 * Runs the engine jar shipped in the previous release (isolated class loader) and the current engine over the same
 * files, then compares the innermost context of every line. A line that changes from one definite side to another
 * (Server <-> Client) is a potential false positive and is listed in full; Unknown -> definite changes come from new
 * analysis (callbacks, Blueprint data) and are listed for manual verification.
 */
fun main(args: Array<String>) {
    require(args.size >= 3) { "usage: <previous release zip> <bp json | -> <root>..." }
    val skip = setOf("Intermediate", "Binaries", "Saved", "DerivedDataCache", "ThirdParty", ".git")
    val files = LinkedHashMap<String, CharSequence>()
    args.drop(2).forEach { root ->
        File(root).walkTopDown().onEnter { it.name !in skip }.filter { it.isFile && it.extension.lowercase() in setOf("h", "hpp", "cpp", "inl") }
            .forEach { files[it.path.replace('\\', '/')] = read(it) }
    }
    val bp = args[1].takeIf { it != "-" }?.let { p ->
        BlueprintSnapshot.check(BlueprintPolicyData.parse(File(p).readText(), p), { f -> File(f).takeIf { it.isFile }?.let { it.length() to it.lastModified() } })
    }

    // Previous release (reflection over its own classes).
    val old = OldEngine(File(args[0]))
    lateinit var oldProject: Any
    val oldMs = measureTimeMillis { oldProject = old.project(files) }
    lateinit var cur: ProjectAnalyzer
    val curMs = measureTimeMillis { cur = ProjectAnalyzer(files, blueprints = bp) }
    println("files=${files.size} previousMs=$oldMs currentMs=$curMs blueprintData=${bp?.let { "${it.data.abilities.size} abilities fresh=${it.isFresh}" } ?: "none"}")
    println("bindings: ${cur.graph.bindingStats}")

    val changes = LinkedHashMap<String, MutableList<String>>()
    var lines = 0
    var definiteBefore = 0
    var definiteAfter = 0
    val sideNames = setOf("Server", "Client")
    for ((path, text) in files) {
        val li = LineIndex(text)
        val oldSegs = old.segments(oldProject, path, text)
        val newSegs = RegionLayout.flatten(cur.regions(path), li).map { Triple(it.startLine..it.endLine, "${it.region.context.label}/${it.region.confidence.label}", it.region.title) }
        val n = li.lineCount
        val oldAt = arrayOfNulls<Triple<IntRange, String, String>>(n)
        val newAt = arrayOfNulls<Triple<IntRange, String, String>>(n)
        oldSegs.forEach { s -> for (l in s.first) if (l in 0 until n) oldAt[l] = s }
        newSegs.forEach { s -> for (l in s.first) if (l in 0 until n) newAt[l] = s }
        var prevKey: String? = null
        for (l in 0 until n) {
            val o = oldAt[l]
            val c = newAt[l]
            if (o == null && c == null) continue
            lines++
            val os = o?.second ?: "None"
            val cs = c?.second ?: "None"
            if (os.substringBefore('/') in sideNames) definiteBefore++
            if (cs.substringBefore('/') in sideNames) definiteAfter++
            if (os == cs) { prevKey = null; continue }
            val oSide = os.substringBefore('/')
            val cSide = cs.substringBefore('/')
            val category = when {
                oSide in sideNames && cSide in sideNames && oSide != cSide -> "SIDE FLIP (potential false positive)"
                oSide in sideNames && cSide !in sideNames -> "definite -> $cSide (more conservative)"
                oSide !in sideNames && cSide in sideNames -> "$oSide -> definite (new claim, verify)"
                oSide == cSide -> "confidence change"
                else -> "other ($oSide -> $cSide)"
            }
            val key = "$category|$path|${o?.third}|${c?.third}"
            if (key == prevKey) continue // one entry per changed segment
            prevKey = key
            changes.getOrPut(category) { ArrayList() } += "${path.substringAfterLast('/')}:${l + 1}  $os -> $cs  [${o?.third} => ${c?.third}]"
        }
    }
    println("lines with a context: $lines; Server/Client lines before=$definiteBefore after=$definiteAfter")
    for ((cat, list) in changes.entries.sortedBy { it.key }) {
        println("== $cat: ${list.size} segment(s)")
        list.take(if (cat.startsWith("SIDE FLIP")) 1000 else 60).forEach { println("   $it") }
    }
    // Indirect edges actually used for inferred contexts.
    val viaKinds = cur.inferred.values.flatMap { it.callers }.mapNotNull { it.via }.groupingBy { it.kind }.eachCount()
    println("inferred callers through indirect links: $viaKinds")
    val knownCallbacks = cur.inferred.filter { (_, v) -> v.known && v.callers.any { it.via != null } }
    println("callbacks with a known context: ${knownCallbacks.size}")
    knownCallbacks.entries.take(40).forEach { (k, v) ->
        println("   ${k.display}: ${v.callers.joinToString { c -> "${c.kind.label}<-${c.caller.display}(${c.contextLabel}) via ${c.via?.delegateText} [${c.via?.linkQuality}]" }}")
    }
    val unknownCallbacks = cur.inferred.filter { (_, v) -> !v.known && v.unknownReasons.any { r -> r.startsWith("Bound to") || "AbilityTask" in r || r.startsWith("Lambda:") } }
    println("callbacks left unknown because of an untraced binding: ${unknownCallbacks.size}")
    unknownCallbacks.entries.take(25).forEach { (k, v) -> println("   ${k.display}: ${v.unknownReasons.first { r -> r.startsWith("Bound to") || "AbilityTask" in r || r.startsWith("Lambda:") }.take(220)}") }
}

/** The engine of a previous release, loaded from its plugin zip in an isolated class loader. */
private class OldEngine(zip: File) {
    private val loader: ClassLoader

    init {
        val tmp = File.createTempFile("uncv-prev-engine", ".jar").apply { deleteOnExit() }
        ZipFile(zip).use { z ->
            val e = z.entries().asSequence().first { it.name.endsWith("/lib/engine.jar") }
            z.getInputStream(e).use { input -> tmp.outputStream().use { input.copyTo(it) } }
        }
        val stdlib = File(Unit::class.java.protectionDomain.codeSource.location.toURI())
        loader = URLClassLoader(arrayOf(tmp.toURI().toURL(), stdlib.toURI().toURL()), ClassLoader.getPlatformClassLoader())
    }

    private fun cls(n: String) = loader.loadClass("com.uncv.engine.analysis.$n")

    fun project(files: Map<String, CharSequence>): Any =
        cls("ProjectAnalyzer").getConstructor(Map::class.java, Int::class.javaPrimitiveType).newInstance(files, 4)

    fun segments(project: Any, path: String, text: CharSequence): List<Triple<IntRange, String, String>> {
        val regions = project.javaClass.getMethod("regions", String::class.java).invoke(project, path) as List<*>
        val lineIndex = cls("LineIndex").getConstructor(CharSequence::class.java).newInstance(text)
        val layout = cls("RegionLayout")
        val instance = layout.getField("INSTANCE").get(null)
        val segs = layout.getMethod("flatten", List::class.java, lineIndex.javaClass).invoke(instance, regions, lineIndex) as List<*>
        return segs.map { s ->
            val c = s!!.javaClass
            val start = c.getMethod("getStartLine").invoke(s) as Int
            val end = c.getMethod("getEndLine").invoke(s) as Int
            val r = c.getMethod("getRegion").invoke(s)!!
            val rc = r.javaClass
            val ctx = rc.getMethod("getContext").invoke(r).let { it!!.javaClass.getMethod("getLabel").invoke(it) as String }
            val conf = rc.getMethod("getConfidence").invoke(r).let { it!!.javaClass.getMethod("getLabel").invoke(it) as String }
            Triple(start..end, "$ctx/$conf", rc.getMethod("getTitle").invoke(r) as String)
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
