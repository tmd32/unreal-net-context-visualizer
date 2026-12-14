package com.uncv.engine.analysis

import com.uncv.engine.model.Region
import com.uncv.engine.parse.CppStructureParser
import com.uncv.engine.parse.ParsedFile

/**
 * Whole-project pipeline (used by tests and command-line tools; the IDE runs the same steps incrementally):
 * 1. parse every file and build the header index,
 * 2. analyze every file once to collect call sites (conditions only),
 * 3. propagate contexts through the call graph,
 * 4. analyze the requested file again with the inferred entry contexts.
 */
class ProjectAnalyzer(
    private val files: Map<String, CharSequence>,
    maxDepth: Int = 4,
    blueprints: BlueprintSnapshot? = null,
) {
    private val parsed: Map<String, ParsedFile> = files.mapValues { CppStructureParser.parse(it.value) }

    val index = HeaderIndex(files.map { (p, t) -> HeaderSummary.from(fileName(p), t, parsed.getValue(p), p) })

    val summaries: Map<String, FileCallSummary> = files.mapValues { (p, t) ->
        FileAnalyzer(t, index, p).also { it.analyze(parsed.getValue(p)) }.summary()
    }

    val graph = CallGraph(summaries.values, index, maxDepth, blueprints)

    val inferred: Map<FnKey, InferredEntry> = graph.propagate()

    val gas: GasContext = graph.gasContext()

    fun regions(path: String): List<Region> = FileAnalyzer(files.getValue(path), index, path, inferred, gas).analyze(parsed.getValue(path))

    companion object {
        fun fileName(path: String) = path.substringAfterLast('/').substringAfterLast('\\')
    }
}
