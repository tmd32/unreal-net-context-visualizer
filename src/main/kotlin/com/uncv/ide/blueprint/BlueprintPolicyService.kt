package com.uncv.ide.blueprint

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.openapi.vfs.newvfs.BulkFileListener
import com.intellij.openapi.vfs.newvfs.events.VFileEvent
import com.intellij.util.concurrency.AppExecutorUtil
import com.uncv.engine.analysis.BlueprintPolicyData
import com.uncv.engine.analysis.BlueprintSnapshot
import com.uncv.ide.index.NcvIndexListener
import com.uncv.ide.settings.NcvSettings
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * Blueprint GAS policy data of the Unreal projects open in this IDE project.
 *
 * Data files live in the IDE system directory (never inside the game project), one file per .uproject, overwritten by
 * each extraction. Freshness is checked in the background by comparing the recorded `.uasset` stamps with the files on
 * disk and by counting content files changed after the extraction; nothing is re-extracted unless the user runs the
 * extraction (or enabled automatic refresh).
 */
@Service(Service.Level.PROJECT)
class BlueprintPolicyService(private val project: Project) : Disposable {

    private class Entry(val root: Path) {
        @Volatile var data: BlueprintPolicyData? = null
        @Volatile var snapshot: BlueprintSnapshot? = null
        @Volatile var error: String? = null
        @Volatile var loadedStamp = -1L
        @Volatile var checkedAt = 0L
        /** A check is queued or running; [again] asks it to run once more (a request arrived meanwhile). */
        val checking = java.util.concurrent.atomic.AtomicBoolean(false)
        val again = java.util.concurrent.atomic.AtomicBoolean(false)
    }

    private val log = logger<BlueprintPolicyService>()
    private val executor = AppExecutorUtil.createBoundedApplicationPoolExecutor("Unreal Net Context Blueprint data", 1)
    private val entries = ConcurrentHashMap<Path, Entry>()
    private val version = AtomicLong()
    private val autoScheduled = ConcurrentHashMap.newKeySet<Path>()

    /** Changes whenever any snapshot changes (part of the analysis cache key). */
    val dataVersion: Long get() = version.get()

    @Volatile
    var extractionRunning: Path? = null
        internal set

    init {
        project.messageBus.connect(this).subscribe(VirtualFileManager.VFS_CHANGES, object : BulkFileListener {
            override fun after(events: List<VFileEvent>) {
                if (entries.isEmpty()) return
                val touched = events.mapNotNull { e -> e.path.takeIf { it.endsWith(".uasset", true) } }
                if (touched.isEmpty()) return
                for (en in entries.values) {
                    val rootStr = en.root.toString().replace('\\', '/')
                    if (touched.any { it.replace('\\', '/').startsWith(rootStr, true) }) {
                        en.checkedAt = 0L
                        scheduleCheck(en)
                    }
                }
            }
        })
    }

    /** Current snapshot for the Unreal project at [root] (null: no data). Never blocks; refreshes in the background. */
    fun snapshotFor(root: Path?): BlueprintSnapshot? {
        if (root == null || !NcvSettings.get().state.useBlueprintPolicies) return null
        val en = entries.computeIfAbsent(root) { Entry(it).also { e -> scheduleCheck(e) } }
        if (System.currentTimeMillis() - en.checkedAt > RECHECK_MS) scheduleCheck(en)
        return en.snapshot
    }

    /** One-line status for the detail popup / notifications. */
    fun statusFor(root: Path?): String {
        if (root == null) return "Not inside an Unreal project."
        val en = entries[root] ?: return "Blueprint data not loaded yet."
        en.error?.let { return "Blueprint data could not be read: $it" }
        val s = en.snapshot ?: return "No Blueprint GAS policy data. Run Tools > Unreal Net Context > Extract Blueprint GAS Policies."
        val state = if (s.isFresh) "up to date" else "OUTDATED (${s.staleAssets.size} changed Blueprint(s), ${s.unlistedChanges} other changed content file(s))"
        return "${s.data.abilities.size} Blueprint abilities, ${s.describeAge()}, $state."
    }

    fun dataFileFor(root: Path): Path {
        val name = root.name.replace(Regex("[^A-Za-z0-9_.-]"), "_")
        val hash = Integer.toHexString(root.toString().lowercase().replace('\\', '/').hashCode())
        return storageDir().resolve("$name-$hash.json")
    }

    fun storageDir(): Path = Path.of(PathManager.getSystemPath(), "unreal-net-context-visualizer", "blueprint-policies")

    /** Reloads the data file of [root] (after an extraction) and re-checks its freshness. */
    fun reload(root: Path) {
        val en = entries.computeIfAbsent(root) { Entry(it) }
        en.loadedStamp = -1L
        en.checkedAt = 0L
        scheduleCheck(en)
    }

    /** Coalesces requests: at most one check per entry runs, and a request during a check runs it once more afterwards. */
    private fun scheduleCheck(en: Entry) {
        en.again.set(true)
        if (!en.checking.compareAndSet(false, true)) return
        executor.execute {
            try {
                while (en.again.getAndSet(false)) {
                    try {
                        check(en)
                    } catch (e: Exception) {
                        log.warn("Blueprint policy check failed for ${en.root}", e)
                    }
                }
            } finally {
                en.checking.set(false)
                // A request that raced with the end of the loop.
                if (en.again.get()) scheduleCheck(en)
            }
        }
    }

    private fun check(en: Entry) {
        val file = dataFileFor(en.root)
        if (!Files.isRegularFile(file)) {
            if (en.snapshot != null || en.data != null) {
                en.data = null; en.snapshot = null; changed()
            }
            en.checkedAt = System.currentTimeMillis()
            return
        }
        val stamp = Files.getLastModifiedTime(file).toMillis()
        if (stamp != en.loadedStamp) {
            try {
                en.data = BlueprintPolicyData.parse(Files.readString(file), file.toString().replace('\\', '/'))
                en.error = null
            } catch (e: Exception) {
                en.data = null
                en.error = e.message ?: e.javaClass.simpleName
            }
            en.loadedStamp = stamp
        }
        val data = en.data
        val start = System.currentTimeMillis()
        val snapshot = data?.let { d ->
            val listed = d.abilities.mapNotNull { it.file?.lowercase() }.toSet()
            val problems = ArrayList<String>()
            val uproject = Files.newDirectoryStream(en.root, "*.uproject").use { it.firstOrNull() }
            if (uproject != null && !d.project.equals(uproject.toString().replace('\\', '/'), ignoreCase = true)) {
                problems += "extracted for ${d.project}"
            }
            BlueprintSnapshot.check(d, ::stat, countChangedContent(en.root, d.extractedAt, listed), problems)
        }
        val old = en.snapshot
        en.snapshot = snapshot
        en.checkedAt = System.currentTimeMillis()
        log.debug("Blueprint data check for ${en.root} took ${en.checkedAt - start} ms")
        if (old?.isFresh != snapshot?.isFresh || old?.staleAssets != snapshot?.staleAssets || old?.data !== snapshot?.data ||
            old?.unlistedChanges != snapshot?.unlistedChanges
        ) {
            changed()
            if (snapshot != null && !snapshot.isFresh) maybeAutoRefresh(en.root)
        }
    }

    private fun changed() {
        version.incrementAndGet()
        if (!project.isDisposed) project.messageBus.syncPublisher(NcvIndexListener.TOPIC).indexUpdated()
    }

    private fun stat(path: String): Pair<Long, Long>? = try {
        val a = Files.readAttributes(Path.of(path), BasicFileAttributes::class.java)
        a.size() to a.lastModifiedTime().toMillis()
    } catch (_: Exception) {
        null
    }

    /** `.uasset` files under Content/ and Plugins/ modified after the extraction and not in the data (possible new Blueprints). */
    private fun countChangedContent(root: Path, since: Long, listed: Set<String>): Int {
        var count = 0
        for (dir in listOf(root.resolve("Content"), root.resolve("Plugins"))) {
            if (!dir.isDirectory()) continue
            Files.walkFileTree(dir, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(d: Path, attrs: BasicFileAttributes): FileVisitResult =
                    if (d.name in SKIPPED_DIRS || project.isDisposed) FileVisitResult.SKIP_SUBTREE else FileVisitResult.CONTINUE

                override fun visitFile(f: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.lastModifiedTime().toMillis() > since && f.name.endsWith(".uasset", true) &&
                        f.toString().replace('\\', '/').lowercase() !in listed
                    ) count++
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(f: Path, exc: java.io.IOException) = FileVisitResult.CONTINUE
            })
        }
        return count
    }

    private fun maybeAutoRefresh(root: Path) {
        if (!NcvSettings.get().state.autoRefreshBlueprintPolicies || extractionRunning != null) return
        if (!autoScheduled.add(root)) return
        AppExecutorUtil.getAppScheduledExecutorService().schedule({
            autoScheduled.remove(root)
            if (!project.isDisposed && extractionRunning == null) BlueprintExtraction.start(project, root, automatic = true)
        }, AUTO_REFRESH_DELAY_S, TimeUnit.SECONDS)
    }

    fun notify(text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup(NOTIFICATION_GROUP).createNotification("Unreal Net Context", text, type).notify(project)
    }

    override fun dispose() {}

    companion object {
        const val NOTIFICATION_GROUP = "Unreal Net Context Visualizer"
        private const val RECHECK_MS = 60_000L
        private const val AUTO_REFRESH_DELAY_S = 20L
        private val SKIPPED_DIRS = setOf("Intermediate", "Binaries", "Saved", "DerivedDataCache", "Source", ".git", "__ExternalActors__", "__ExternalObjects__")

        fun getInstance(project: Project): BlueprintPolicyService = project.service()
    }
}
