package com.uncv.ide.blueprint

import com.intellij.openapi.util.SystemInfo
import com.uncv.engine.analysis.MiniJson
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Finds the Unreal Engine install used by a `.uproject` without modifying anything:
 *  1. the engine directory configured in the plugin settings,
 *  2. `EngineAssociation` of the .uproject: a GUID of a source build registered under
 *     HKCU\Software\Epic Games\Unreal Engine\Builds, or a version installed by the Epic Games Launcher
 *     (LauncherInstalled.dat / HKLM\SOFTWARE\EpicGames\Unreal Engine\<version>),
 *  3. an engine tree that contains the project (empty association).
 */
object UnrealEngineLocator {
    class Result(val engineRoot: Path?, val association: String, val how: String)

    fun editorCmd(engineRoot: Path): Path = engineRoot.resolve("Engine/Binaries/Win64/UnrealEditor-Cmd.exe")

    fun isEngineRoot(p: Path?): Boolean = p != null && Files.isRegularFile(editorCmd(p))

    fun locate(uproject: Path, configured: String?): Result {
        val association = try {
            (MiniJson.parse(Files.readString(uproject).removePrefix("\uFEFF")) as? Map<*, *>)?.get("EngineAssociation") as? String ?: ""
        } catch (_: Exception) {
            ""
        }
        if (!configured.isNullOrBlank()) {
            val p = Path.of(configured).let { if (it.endsWith("Engine")) it.parent else it }
            return Result(p.takeIf { isEngineRoot(it) }, association, "configured in Settings")
        }
        if (association.isEmpty()) {
            var dir: Path? = uproject.parent
            while (dir != null) {
                if (isEngineRoot(dir)) return Result(dir, association, "engine tree containing the project")
                dir = dir.parent
            }
            return Result(null, association, "no EngineAssociation")
        }
        if (association.startsWith("{")) {
            val dir = readRegistry("HKCU\\Software\\Epic Games\\Unreal Engine\\Builds", association)
            return Result(dir?.let { Path.of(it) }?.takeIf { isEngineRoot(it) }, association, "source build registered as $association")
        }
        launcherInstall(association)?.let { return Result(it, association, "Epic Games Launcher install UE_$association") }
        val dir = readRegistry("HKLM\\SOFTWARE\\EpicGames\\Unreal Engine\\$association", "InstalledDirectory")
        return Result(dir?.let { Path.of(it) }?.takeIf { isEngineRoot(it) }, association, "registry UE $association")
    }

    private fun launcherInstall(version: String): Path? {
        val dat = Path.of(System.getenv("ProgramData") ?: "C:\\ProgramData", "Epic", "UnrealEngineLauncher", "LauncherInstalled.dat")
        if (!Files.isRegularFile(dat)) return null
        return try {
            val list = (MiniJson.parse(Files.readString(dat)) as? Map<*, *>)?.get("InstallationList") as? List<*> ?: return null
            list.filterIsInstance<Map<*, *>>()
                .firstOrNull { it["AppName"] == "UE_$version" }
                ?.let { (it["InstallLocation"] as? String)?.let { l -> Path.of(l) } }
                ?.takeIf { isEngineRoot(it) }
        } catch (_: Exception) {
            null
        }
    }

    /** `reg query <key> /v <value>` (read-only); null when missing or not on Windows. */
    private fun readRegistry(key: String, value: String): String? {
        if (!SystemInfo.isWindows) return null
        return try {
            val p = ProcessBuilder("reg", "query", key, "/v", value).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            if (!p.waitFor(10, TimeUnit.SECONDS)) { p.destroyForcibly(); return null }
            out.lines().firstOrNull { it.trim().startsWith(value) && "REG_SZ" in it }
                ?.substringAfter("REG_SZ")?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }
}
