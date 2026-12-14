package com.uncv.ide.index

import com.intellij.openapi.Disposable
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.messages.Topic
import com.uncv.engine.analysis.BlueprintSnapshot
import com.uncv.engine.analysis.CallGraph
import com.uncv.engine.analysis.FileAnalyzer
import com.uncv.engine.analysis.FileCallSummary
import com.uncv.engine.analysis.FnKey
import com.uncv.engine.analysis.GasContext
import com.uncv.engine.analysis.GasPolicyIndex
import com.uncv.engine.analysis.HeaderIndex
import com.uncv.engine.analysis.HeaderSummary
import com.uncv.engine.analysis.InferredEntry
import com.uncv.engine.parse.CppStructureParser
import com.uncv.ide.settings.NcvSettings
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * Project-wide cache of Unreal C++ facts:
 *  - header facts (RPC declarations, RepNotify properties, class bases, method declarations),
 *  - per-file call-graph summaries (function definitions, call sites with their conditions, delegate bindings).
 *
 * Scope: for a file inside an Unreal project, the `Source/` and `Plugins/` directories next to the `.uproject`.
 * Outside a project (e.g. engine sources) only the enclosing module (directory with `*.Build.cs`) is scanned, to avoid
 * indexing the whole engine. Files are read with java.nio and cached by (mtime, size); unsaved editor documents are
 * overlaid. All scanning runs on a single background thread; call-graph propagation results are cached.
 */
@Service(Service.Level.PROJECT)
class UnrealHeaderIndexService(private val project: Project) : Disposable {

    private class Cached(val mtime: Long, val size: Long, val summary: HeaderSummary, val calls: FileCallSummary)

    private val log = logger<UnrealHeaderIndexService>()
    private val executor = AppExecutorUtil.createBoundedApplicationPoolExecutor("Unreal Net Context index", 1)
    private val cache = ConcurrentHashMap<Path, Cached>()
    private val overlays = ConcurrentHashMap<Path, HeaderSummary>()
    private val callOverlays = ConcurrentHashMap<Path, FileCallSummary>()
    private val roots = ConcurrentHashMap.newKeySet<Path>()
    /** Directory of an edited file -> its scan scope; avoids re-walking parent directories on every analysis. */
    private val scopeCache = ConcurrentHashMap<Path, Optional<Path>>()
    private val rebuildPending = AtomicBoolean(false)
    private val generation = AtomicLong()

    @Volatile
    private var snapshot: HeaderIndex = HeaderIndex(emptyList())

    @Volatile
    var statusText: String = "Not indexed yet"
        private set

    private class GraphCacheKey(val generation: Long, val path: Path?, val own: FileCallSummary, val depth: Int, val callGraph: Boolean, val blueprints: BlueprintSnapshot?) {
        override fun equals(other: Any?) = other is GraphCacheKey && other.generation == generation && other.path == path &&
            other.depth == depth && other.callGraph == callGraph && other.blueprints === blueprints && other.own == own
        override fun hashCode() = java.util.Objects.hash(generation, path, depth, callGraph, System.identityHashCode(blueprints), own)
    }

    /** Project-wide analysis inputs for one file: call-graph inferences and GAS policy / activation knowledge. */
    class AnalysisContext(val inferred: Map<FnKey, InferredEntry>, val gas: GasContext)

    private val graphLock = Any()
    private var graphKey: GraphCacheKey? = null
    private var graphResult: AnalysisContext? = null

    init {
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                val changed = events.mapNotNull { e -> e.path.takeIf { isCppFile(it) }?.let { Path.of(it) } }
                    .filter { p -> roots.any { p.startsWith(it) } }
                if (changed.isNotEmpty()) executor.execute { refreshFiles(changed) }
            }
        })
    }

    /** Current index (possibly still being built). Triggers a background scan of [filePath]'s scope on first use. */
    fun indexFor(filePath: Path): HeaderIndex {
        if (NcvSettings.get().state.indexProjectHeaders) {
            val dir = filePath.parent ?: return snapshot
            val root = scopeCache.computeIfAbsent(dir) { Optional.ofNullable(scopeRootFor(filePath)) }.orElse(null)
            if (root != null && roots.add(root)) executor.execute { scanRoot(root) }
        }
        return snapshot
    }

    private val uprojectCache = ConcurrentHashMap<Path, Optional<Path>>()

    /** The Unreal project directory (with the .uproject) of [filePath], cached per directory. */
    fun projectRootFor(filePath: Path): Path? {
        val dir = filePath.parent ?: return null
        return uprojectCache.computeIfAbsent(dir) { Optional.ofNullable(projectRootOf(filePath)) }.orElse(null)
    }

    /** Index over all known headers with [path]'s cached copy replaced by [extra] (the file being edited). */
    fun indexWith(path: Path, extra: HeaderSummary): HeaderIndex = HeaderIndex(currentSummaries(exclude = path) + extra)

    /** Registers the in-editor (possibly unsaved) content of a header so other files see its declarations. */
    fun updateOverlay(path: Path, summary: HeaderSummary) {
        val old = overlays.put(path, summary)
        if (old == null || !sameFacts(old, summary)) scheduleRebuild()
    }

    /**
     * Registers the in-editor call-graph summary of a file. Other editors are only notified when the call structure
     * changed (line shifts alone do not trigger a project-wide re-analysis).
     */
    fun updateCallOverlay(path: Path, summary: FileCallSummary) {
        val old = callOverlays.put(path, summary) ?: cache[path]?.calls
        if (old == null || structure(old) != structure(summary)) scheduleRebuild()
    }

    fun removeOverlay(path: Path) {
        val a = overlays.remove(path) != null
        val b = callOverlays.remove(path) != null
        if (a || b) scheduleRebuild()
    }

    /**
     * Contexts inferred through the call graph for the project, with [path]'s summary replaced by [own] (the file being
     * analyzed). Cached by index generation and [own].
     */
    fun contextFor(path: Path?, own: FileCallSummary, maxDepth: Int, index: HeaderIndex, callGraph: Boolean, blueprints: BlueprintSnapshot? = null): AnalysisContext {
        val key = GraphCacheKey(generation.get(), path, own, maxDepth, callGraph, blueprints)
        synchronized(graphLock) { graphResult?.let { if (graphKey == key) return it } }
        val all = HashMap<Path?, FileCallSummary>()
        cache.forEach { (p, c) -> all[p] = c.calls }
        all.putAll(callOverlays)
        all[path] = own
        val result = if (callGraph) {
            val graph = CallGraph(all.values, index, maxDepth, blueprints)
            val inferred = graph.propagate()
            AnalysisContext(inferred, graph.gasContext())
        } else {
            // Policies only (cheap); activation requests need caller contexts from the call graph.
            AnalysisContext(emptyMap(), GasContext(GasPolicyIndex(all.values.flatMap { it.policies }, index, blueprints), emptyList(), 0))
        }
        synchronized(graphLock) {
            graphKey = key
            graphResult = result
        }
        return result
    }

    /** Drops every cached file and rescans all known roots. */
    fun rescanAll() {
        val known = roots.toList()
        scopeCache.clear()
        executor.execute {
            cache.clear()
            known.forEach { scanRoot(it) }
        }
    }

    override fun dispose() {}

    // -----------------------------------------------------------------------------------------------------------

    private fun currentSummaries(exclude: Path?): List<HeaderSummary> {
        val merged = HashMap<Path, HeaderSummary>()
        cache.forEach { (p, c) -> merged[p] = c.summary }
        merged.putAll(overlays)
        if (exclude != null) merged.remove(exclude)
        return merged.values.toList()
    }

    private fun sameFacts(a: HeaderSummary, b: HeaderSummary): Boolean =
        a.classBases == b.classBases &&
            a.rpcs.map { "${it.kind}${it.className}${it.functionName}${it.implName}${it.location}" } == b.rpcs.map { "${it.kind}${it.className}${it.functionName}${it.implName}${it.location}" } &&
            a.repNotifies.map { "${it.className}${it.functionName}${it.location}" } == b.repNotifies.map { "${it.className}${it.functionName}${it.location}" } &&
            a.methods.map { "${it.className}${it.name}${it.isVirtual}${it.isOverride}${it.minParams}${it.maxParams}${it.ufunctionSpecifiers}" } ==
            b.methods.map { "${it.className}${it.name}${it.isVirtual}${it.isOverride}${it.minParams}${it.maxParams}${it.ufunctionSpecifiers}" } &&
            a.members.map { it.copy(location = "", line = 0) } == b.members.map { it.copy(location = "", line = 0) } && a.delegateTypes == b.delegateTypes

    /** Call structure without line numbers. */
    private fun structure(s: FileCallSummary): Any = listOf(
        s.functions.map { it.copy(line = 0) },
        s.calls.map { it.copy(line = 0) },
        s.refs.map { it.copy(line = 0) },
        s.policies.map { it.copy(line = 0) },
        s.bindings.map { it.copy(line = 0) },
        s.broadcasts.map { it.copy(line = 0) },
    )

    private fun scheduleRebuild() {
        if (rebuildPending.compareAndSet(false, true)) {
            executor.execute {
                rebuildPending.set(false)
                rebuildSnapshot()
            }
        }
    }

    private fun rebuildSnapshot() {
        snapshot = HeaderIndex(currentSummaries(exclude = null))
        generation.incrementAndGet()
        val functions = cache.values.sumOf { it.calls.functions.size }
        statusText = "${cache.size} C++ files indexed in ${roots.size} scope(s): ${snapshot.rpcCount} RPC declarations, $functions function definitions"
        if (!project.isDisposed) project.messageBus.syncPublisher(NcvIndexListener.TOPIC).indexUpdated()
    }

    private fun scanRoot(root: Path) {
        val start = System.currentTimeMillis()
        val texts = LinkedHashMap<Path, Triple<Long, Long, String>>()
        try {
            for (dir in scanDirsFor(root)) {
                if (!dir.isDirectory()) continue
                Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult =
                        if (d.name in SKIPPED_DIRS || project.isDisposed) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                    override fun visitFile(f: Path, attrs: BasicFileAttributes): FileVisitResult {
                        if (texts.size >= MAX_FILES_PER_ROOT) return FileVisitResult.TERMINATE
                        if (isCppFile(f.toString())) {
                            val mtime = attrs.lastModifiedTime().toMillis()
                            val c = cache[f]
                            if (c == null || c.mtime != mtime || c.size != attrs.size()) {
                                try { texts[f] = Triple(mtime, attrs.size(), decode(Files.readAllBytes(f))) } catch (_: Exception) {}
                            }
                        }
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFileFailed(f: Path, exc: java.io.IOException): FileVisitResult = FileVisitResult.CONTINUE
                })
            }
            // Pass 1: header facts of every file, so pass 2 sees the complete class hierarchy.
            val headerFacts = texts.mapValues { (f, v) -> headerSummary(f, v.third) }
            val index = HeaderIndex(currentSummaries(exclude = null) + headerFacts.values)
            // Pass 2: call-graph summaries.
            for ((f, v) in texts) {
                if (project.isDisposed) return
                cache[f] = Cached(v.first, v.second, headerFacts.getValue(f), callSummary(f, v.third, index))
            }
        } catch (e: ProcessCanceledException) {
            throw e
        } catch (e: Exception) {
            log.warn("Scan failed for $root", e)
        }
        log.info("Indexed ${texts.size} changed C++ files under $root in ${System.currentTimeMillis() - start} ms")
        rebuildSnapshot()
    }

    private fun refreshFiles(paths: List<Path>) {
        for (p in paths) {
            if (Files.isRegularFile(p)) {
                try {
                    val attrs = Files.readAttributes(p, BasicFileAttributes::class.java)
                    val c = cache[p]
                    if (c != null && c.mtime == attrs.lastModifiedTime().toMillis() && c.size == attrs.size()) continue
                    val text = decode(Files.readAllBytes(p))
                    cache[p] = Cached(attrs.lastModifiedTime().toMillis(), attrs.size(), headerSummary(p, text), callSummary(p, text, snapshot))
                } catch (e: Exception) {
                    log.debug("Cannot index $p", e)
                }
            } else {
                cache.remove(p)
            }
        }
        rebuildSnapshot()
    }

    private fun headerSummary(f: Path, text: String): HeaderSummary =
        if (REFLECTION_MARKERS.any { text.contains(it) } || isHeader(f.toString())) {
            HeaderSummary.from(f.name, text, CppStructureParser.parse(text), normalize(f))
        } else HeaderSummary(f.name, emptyMap(), emptyList(), emptyList())

    private fun callSummary(f: Path, text: String, index: HeaderIndex): FileCallSummary = try {
        val analyzer = FileAnalyzer(text, index, normalize(f))
        analyzer.analyze(CppStructureParser.parse(text))
        analyzer.summary()
    } catch (e: Exception) {
        log.debug("Cannot summarize $f", e)
        FileCallSummary.EMPTY
    }

    companion object {
        private val HEADER_EXTENSIONS = setOf("h", "hpp", "hh", "hxx", "inl")
        private val SOURCE_EXTENSIONS = setOf("cpp", "cc", "cxx", "c++")
        private val REFLECTION_MARKERS = listOf("UCLASS", "UFUNCTION", "UPROPERTY", "UINTERFACE", "USTRUCT")
        private val SKIPPED_DIRS = setOf("Intermediate", "Binaries", "Saved", "DerivedDataCache", "Content", "ThirdParty", ".git", ".vs", ".idea")
        private const val MAX_FILES_PER_ROOT = 30_000
        private const val MAX_PARENT_WALK = 32

        fun getInstance(project: Project): UnrealHeaderIndexService = project.service()

        fun isHeader(path: String): Boolean = path.substringAfterLast('.', "").lowercase() in HEADER_EXTENSIONS
        fun isCppFile(path: String): Boolean = path.substringAfterLast('.', "").lowercase().let { it in HEADER_EXTENSIONS || it in SOURCE_EXTENSIONS }

        /** Same path spelling as VirtualFile.path, so evidence targets compare equal across sources. */
        fun normalize(p: Path): String = p.toString().replace('\\', '/')

        /** The directory containing the `.uproject` above [file], or null. */
        fun projectRootOf(file: Path): Path? {
            var dir: Path? = file.parent
            var steps = 0
            while (dir != null && steps++ < MAX_PARENT_WALK) {
                val found = try { Files.newDirectoryStream(dir, "*.uproject").use { it.iterator().hasNext() } } catch (_: Exception) { false }
                if (found) return dir
                dir = dir.parent
            }
            return null
        }

        /** The directory containing the `.uproject`, else the nearest module (`*.Build.cs`), else the file's directory. */
        fun scopeRootFor(file: Path): Path? {
            var dir: Path? = file.parent
            var moduleDir: Path? = null
            var steps = 0
            while (dir != null && steps++ < MAX_PARENT_WALK) {
                val entries = try { Files.newDirectoryStream(dir).use { s -> s.map { it.name } } } catch (_: Exception) { emptyList() }
                if (entries.any { it.endsWith(".uproject", ignoreCase = true) }) return dir
                if (moduleDir == null && entries.any { it.endsWith(".Build.cs", ignoreCase = true) }) moduleDir = dir
                dir = dir.parent
            }
            return moduleDir ?: file.parent
        }

        private fun scanDirsFor(root: Path): List<Path> {
            val isProject = try { Files.newDirectoryStream(root, "*.uproject").use { it.iterator().hasNext() } } catch (_: Exception) { false }
            return if (isProject) listOf(root.resolve("Source"), root.resolve("Plugins")) else listOf(root)
        }

        fun decode(bytes: ByteArray): String {
            if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
            if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
            return try {
                Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("﻿")
            } catch (_: CharacterCodingException) {
                String(bytes, Charset.forName("windows-1252"))
            }
        }
    }
}

fun interface NcvIndexListener {
    fun indexUpdated()

    companion object {
        val TOPIC: Topic<NcvIndexListener> = Topic.create("Unreal Net Context header index", NcvIndexListener::class.java)
    }
}
