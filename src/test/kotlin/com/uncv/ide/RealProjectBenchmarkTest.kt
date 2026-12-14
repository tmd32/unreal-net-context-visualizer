package com.uncv.ide

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uncv.ide.blueprint.BlueprintExtraction
import com.uncv.ide.blueprint.BlueprintPolicyService
import com.uncv.ide.editor.EditorController
import com.uncv.ide.index.UnrealHeaderIndexService
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.NcvState
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Opt-in benchmark on a real Unreal project through the full IDE pipeline:
 * `gradlew test -PtestPlatform=IC -PrealProject=<dir with .uproject> -PrealFile=<relative .cpp>`.
 * Skipped (passes trivially) when no project is given.
 */
class RealProjectBenchmarkTest : BasePlatformTestCase() {

    /**
     * Opt-in end-to-end run of the Blueprint extraction through the plugin code (engine lookup, UnrealEditor-Cmd, result
     * loading): `-PrealProject=<dir> -PrealExtract=true`. The result goes to the test IDE system directory and is removed.
     */
    fun testRealBlueprintExtraction() {
        val projectDir = System.getProperty("uncv.realProject").orEmpty()
        if (projectDir.isEmpty() || System.getProperty("uncv.realExtract") != "true") {
            println("EXTRACT skipped (no -PrealProject / -PrealExtract=true)")
            return
        }
        NcvSettings.get().loadState(NcvState())
        val root = Path.of(projectDir)
        val service = BlueprintPolicyService.getInstance(project)
        val out = service.dataFileFor(root)
        Files.deleteIfExists(out)
        try {
            val t = System.nanoTime()
            BlueprintExtraction.start(project, root)
            val deadline = System.currentTimeMillis() + 900_000
            while (service.extractionRunning != null || service.snapshotFor(root) == null) {
                if (System.currentTimeMillis() > deadline) fail("extraction timed out")
                if (service.extractionRunning == null && !Files.isRegularFile(out)) fail("extraction produced no data; see the notifications / log next to $out")
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(50)
            }
            println("EXTRACT storage=${service.storageDir()} files=" + Files.list(service.storageDir()).use { s -> s.map { "${it.fileName}(${Files.size(it)})" }.toList() })
            println("EXTRACT ms=${(System.nanoTime() - t) / 1_000_000} status=${service.statusFor(root)}")
            val data = service.snapshotFor(root)!!.data
            println("EXTRACT overrides=" + data.abilities.filter { it.overridesNetExecutionPolicy == true }.joinToString { "${it.shortName}:${it.parentNetExecutionPolicy}->${it.netExecutionPolicy}" })
            assertTrue(data.abilities.isNotEmpty())
        } finally {
            Files.deleteIfExists(out)
        }
    }

    fun testIndexAndEditLatency() {
        val projectDir = System.getProperty("uncv.realProject").orEmpty()
        val relFile = System.getProperty("uncv.realFile").orEmpty()
        if (projectDir.isEmpty() || relFile.isEmpty()) {
            println("BENCH skipped (no -PrealProject / -PrealFile)")
            return
        }
        NcvSettings.get().loadState(NcvState())
        val file = Path.of(projectDir, relFile)
        // Optional Blueprint data (-PrealBp=<extractor output>): installed where the plugin keeps it, removed afterwards.
        val bp = System.getProperty("uncv.realBp").orEmpty()
        val bpService = BlueprintPolicyService.getInstance(project)
        val bpTarget = bpService.dataFileFor(Path.of(projectDir))
        if (bp.isNotEmpty()) {
            Files.createDirectories(bpTarget.parent)
            Files.copy(Path.of(bp), bpTarget, StandardCopyOption.REPLACE_EXISTING)
            val tb = System.nanoTime()
            bpService.reload(Path.of(projectDir))
            while (bpService.snapshotFor(Path.of(projectDir)) == null && System.nanoTime() - tb < 60_000_000_000L) Thread.sleep(10)
            println("BENCH blueprintLoadAndFreshnessCheckMs=${(System.nanoTime() - tb) / 1_000_000} status=${bpService.statusFor(Path.of(projectDir))}")
        }
        try {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file) ?: error("not found: $file")
        val t0 = System.nanoTime()
        myFixture.openFileInEditor(vf)
        val editor = myFixture.editor
        val service = UnrealHeaderIndexService.getInstance(project)
        fun pump(until: () -> Boolean, limitMs: Long = 120_000) {
            val deadline = System.currentTimeMillis() + limitMs
            while (!until()) {
                if (System.currentTimeMillis() > deadline) fail("timeout; status=${service.statusText}")
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
                Thread.sleep(10)
            }
        }
        pump({ service.statusText.contains("C++ files indexed") && EditorController.of(editor)?.currentSegments()?.isNotEmpty() == true })
        val tIndexed = (System.nanoTime() - t0) / 1_000_000
        // Let the post-index re-analysis settle.
        Thread.sleep(800)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        val controller = EditorController.of(editor)!!
        val timings = ArrayList<Long>()
        // The game project is never modified: edits stay in the in-memory document and are discarded below; read-only
        // (e.g. Perforce) files are not edited at all and only the re-analysis is timed.
        val writable = editor.document.isWritable
        repeat(5) { i ->
            val before = controller.currentSegments()
            val t = System.nanoTime()
            if (writable) {
                WriteCommandAction.runWriteCommandAction(project) {
                    editor.document.insertString(editor.document.getLineEndOffset(0), " // bench $i")
                }
            } else {
                controller.requestAnalysis()
            }
            // Debounce is 350 ms (edits only); measure until the new analysis is applied.
            pump({ controller.currentSegments() !== before })
            timings += (System.nanoTime() - t) / 1_000_000
        }
        if (writable) FileDocumentManager.getInstance().reloadFromDisk(editor.document)
        println("BENCH status=${service.statusText}")
        println("BENCH firstResultWithFullIndexMs=$tIndexed " + (if (writable) "editToResultMs=$timings (includes the 350 ms debounce)" else "reanalysisMs=$timings (read-only file, no edit, no debounce)"))
        } finally {
            if (bp.isNotEmpty()) Files.deleteIfExists(bpTarget)
        }
    }
}
