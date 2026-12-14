package com.uncv.ide.blueprint

import com.intellij.notification.NotificationType
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.uncv.engine.analysis.BlueprintPolicyData
import com.uncv.ide.settings.NcvSettings
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.TimeUnit

/**
 * Runs the read-only Python extractor in `UnrealEditor-Cmd` (PythonScriptCommandlet) for one Unreal project:
 *
 *   UnrealEditor-Cmd <Project.uproject> -run=pythonscript -script=uncv_extract_gas_policies.py
 *       -EnablePlugins=PythonScriptPlugin -SCCProvider=None -unattended -nullrhi -nosplash -nosound
 *
 * The script and its output live in the IDE system directory; the game project and the engine are not modified (the
 * editor itself may still update its usual caches under the project's Saved/ and DerivedDataCache/ directories).
 */
object BlueprintExtraction {
    private val log = logger<BlueprintExtraction>()
    private const val SCRIPT = "uncv_extract_gas_policies.py"
    private const val TIMEOUT_MIN = 20L

    fun start(project: Project, root: Path, automatic: Boolean = false) {
        val service = BlueprintPolicyService.getInstance(project)
        if (service.extractionRunning != null) {
            service.notify("A Blueprint policy extraction is already running.", NotificationType.INFORMATION)
            return
        }
        val uproject = Files.newDirectoryStream(root, "*.uproject").use { it.firstOrNull() }
        if (uproject == null) {
            service.notify("No .uproject found in $root.", NotificationType.WARNING)
            return
        }
        service.extractionRunning = root
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "Extracting Blueprint GAS policies (Unreal Editor)", true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    extract(service, root, uproject, indicator, automatic)
                } finally {
                    service.extractionRunning = null
                }
            }
        })
    }

    private fun extract(service: BlueprintPolicyService, root: Path, uproject: Path, indicator: ProgressIndicator, automatic: Boolean) {
        indicator.isIndeterminate = true
        indicator.text = "Locating Unreal Engine…"
        val located = UnrealEngineLocator.locate(uproject, NcvSettings.get().state.unrealEngineDir)
        val engine = located.engineRoot
        if (engine == null) {
            service.notify(
                "Could not find the Unreal Engine for ${uproject.fileName} (EngineAssociation \"${located.association}\", ${located.how}). " +
                    "Set the engine directory in Settings > Tools > Unreal Net Context Visualizer.",
                NotificationType.WARNING,
            )
            return
        }
        val dir = service.storageDir()
        Files.createDirectories(dir)
        val scriptDir = dir.resolveSibling("scripts")
        Files.createDirectories(scriptDir)
        val script = scriptDir.resolve(SCRIPT)
        BlueprintExtraction::class.java.getResourceAsStream("/uncv/$SCRIPT").use { input ->
            requireNotNull(input) { "missing resource $SCRIPT" }
            Files.copy(input, script, StandardCopyOption.REPLACE_EXISTING)
        }
        val out = service.dataFileFor(root)
        val logFile = out.resolveSibling(out.fileName.toString().removeSuffix(".json") + ".log")
        val args = mutableListOf(
            UnrealEngineLocator.editorCmd(engine).toString(), uproject.toString(),
            "-run=pythonscript", "-script=$SCRIPT",
            "-EnablePlugins=PythonScriptPlugin", "-SCCProvider=None",
            "-unattended", "-nullrhi", "-nosplash", "-nosound", "-NoLogTimes",
            // Avoid writing into the project (UE 5.8): no config saves (ConfigCacheIni.cpp AreWritesAllowedGlobally), no
            // asset registry cache (AssetDataGatherer.cpp), no pip setup under Intermediate/ (Python restrictive mode,
            // PythonScriptPlugin.cpp), and the log goes to the IDE system directory instead of Saved/Logs.
            "-nowrite", "-NoAssetRegistryCacheWrite",
            "-ini:Engine:[ConsoleVariables]:Engine.Python.IsPythonInRestrictiveMode=1",
            // Do not purge the project's old logs at startup (FMaintenance::DeleteOldLogs, [LogFiles] in Engine.ini).
            "-ini:Engine:[LogFiles]:PurgeLogsDays=-1", "-ini:Engine:[LogFiles]:MaxLogFilesOnDisk=-1",
        )
        // UE reads ABSLOG= up to the first space unless the value itself is quoted, which ProcessBuilder's Windows quoting
        // does not preserve; an unusable value makes UE write the log next to the editor executable. So only pass a
        // space-free path; without one the editor writes its log to the project's Saved/Logs as usual (reported below).
        val logPath = spaceFreeLogPath(logFile)
        if (logPath != null) args += "-abslog=$logPath"
        val pb = ProcessBuilder(args).redirectErrorStream(true)
        // The script is found through UE_PYTHONPATH (added to sys.path by the Python plugin), so its path needs no quoting.
        pb.environment()["UE_PYTHONPATH"] = scriptDir.toString()
        pb.environment()["UNCV_OUT"] = out.toString()
        // Skip the UBT platform-SDK validation at startup (it writes Saved/Logs/AutoSDKInfo.*; TargetPlatformManagerModule.cpp).
        pb.environment()["UE_SKIP_UBT_SDK_SETUP"] = "1"
        if (Files.isRegularFile(out)) pb.environment()["UNCV_PREV"] = out.toString()
        val startedAt = System.currentTimeMillis()
        indicator.text = "Starting ${engine.fileName} editor for ${uproject.fileName} (${located.how})…"
        log.info("Blueprint extraction: ${args.joinToString(" ")}")
        val process = pb.start()
        val tail = ArrayDeque<String>()
        val reader = Thread {
            process.inputStream.bufferedReader().useLines { lines ->
                for (l in lines) {
                    synchronized(tail) { tail.addLast(l); if (tail.size > 40) tail.removeFirst() }
                    if ("[UNCV]" in l || "LogInit: Display: Loading" in l || "Running Python script" in l) indicator.text2 = l.take(160)
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            while (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                if (indicator.isCanceled || System.currentTimeMillis() - startedAt > TimeUnit.MINUTES.toMillis(TIMEOUT_MIN)) {
                    process.descendants().forEach { it.destroyForcibly() }
                    process.destroyForcibly()
                    service.notify(if (indicator.isCanceled) "Blueprint policy extraction cancelled." else "Blueprint policy extraction timed out after $TIMEOUT_MIN min.", NotificationType.WARNING)
                    return
                }
            }
        } finally {
            reader.join(2000)
        }
        val seconds = (System.currentTimeMillis() - startedAt) / 1000
        val produced = Files.isRegularFile(out) && Files.getLastModifiedTime(out).toMillis() >= startedAt
        if (!produced) {
            val lastErrors = synchronized(tail) { tail.filter { "Error" in it || "Traceback" in it || "Exception" in it }.takeLast(4) }
            service.notify(
                "Blueprint policy extraction failed (exit code ${process.exitValue()}, ${seconds}s). ${lastErrors.joinToString(" / ").take(600)}" +
                    (if (logPath != null && Files.isRegularFile(Path.of(logPath))) " Log: $logPath" else ""),
                NotificationType.ERROR,
            )
            return
        }
        val data = try { BlueprintPolicyData.parse(Files.readString(out)) } catch (e: Exception) {
            service.notify("Blueprint policy data could not be read: ${e.message}", NotificationType.ERROR)
            return
        }
        service.reload(root)
        val overrides = data.abilities.count { it.overridesNetExecutionPolicy == true }
        val msg = "Extracted ${data.abilities.size} Blueprint abilities ($overrides override NetExecutionPolicy) in ${seconds}s" +
            (if (data.errors.isNotEmpty()) "; ${data.errors.size} warning(s), first: ${data.errors.first().take(200)}" else "") +
            ". These are editor class-default values, not runtime observations."
        if (!automatic || data.errors.isNotEmpty()) service.notify(msg, if (data.errors.isEmpty()) NotificationType.INFORMATION else NotificationType.WARNING)
        if (logPath == null) {
            service.notify("The IDE system directory path contains spaces, so the Unreal Editor wrote its log to the project's Saved/Logs folder.", NotificationType.INFORMATION)
        }
    }

    /** [preferred] if its path has no spaces, else a file in the temp directory or the 8.3 short form of its directory. */
    private fun spaceFreeLogPath(preferred: Path): String? {
        if (' ' !in preferred.toString()) return preferred.toString()
        val tmp = Path.of(System.getProperty("java.io.tmpdir"), preferred.fileName.toString())
        if (' ' !in tmp.toString()) return tmp.toString()
        return try {
            val dir = preferred.parent.toString()
            val p = ProcessBuilder("cmd", "/c", "for %I in (\"$dir\") do @echo %~sI").redirectErrorStream(true).start()
            val short = p.inputStream.bufferedReader().readText().trim()
            p.waitFor(10, TimeUnit.SECONDS)
            "$short\\${preferred.fileName}".takeIf { ' ' !in it && short.isNotEmpty() && Files.isDirectory(Path.of(short)) }
        } catch (_: Exception) {
            null
        }
    }
}
