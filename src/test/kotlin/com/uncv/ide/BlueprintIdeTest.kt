package com.uncv.ide

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uncv.engine.model.Confidence
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import com.uncv.ide.blueprint.BlueprintPolicyService
import com.uncv.ide.editor.EditorController
import com.uncv.ide.editor.NetGutterBarRenderer
import com.uncv.ide.editor.TooltipFormatter
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.NcvState
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

/**
 * Blueprint policy data through the IDE pipeline: data file in the IDE system directory -> freshness check ->
 * analysis -> bars / tooltip / popup. The data file mimics the extractor output; no Unreal Editor is started here.
 */
class BlueprintIdeTest : BasePlatformTestCase() {

    private lateinit var root: Path
    private lateinit var asset: Path
    private val cls get() = "UGA_" + getTestName(false)
    private val service get() = BlueprintPolicyService.getInstance(project)

    override fun setUp() {
        super.setUp()
        NcvSettings.get().loadState(NcvState())
        root = FileUtil.createTempDirectory("uncv", "bp").toPath()
        Files.writeString(root.resolve("Game.uproject"), """{"FileVersion": 3, "EngineAssociation": "5.8"}""")
        val module = Files.createDirectories(root.resolve("Source/Game"))
        Files.writeString(module.resolve("Game.Build.cs"), "")
        Files.writeString(Files.createDirectories(module.resolve("Public")).resolve("$cls.h"), """
            UCLASS()
            class GAME_API $cls : public UGameplayAbility
            {
                GENERATED_BODY()
            public:
                $cls();
                virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
            };
        """.trimIndent())
        Files.writeString(Files.createDirectories(module.resolve("Private")).resolve("$cls.cpp"), """
            #include "$cls.h"

            $cls::$cls()
            {
                NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerOnly;
            }

            void $cls::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
            {
                GrantRewards();
            }
        """.trimIndent())
        asset = Files.createDirectories(root.resolve("Content/Abilities")).resolve("GA_Child.uasset")
        Files.write(asset, ByteArray(64) { it.toByte() })
        Files.setLastModifiedTime(asset, FileTime.fromMillis(1_700_000_000_000))
        // Known to the VFS, so later changes produce VFS events (as for assets saved by the Unreal Editor).
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(asset)
    }

    override fun tearDown() {
        try {
            Files.deleteIfExists(service.dataFileFor(root))
            NcvSettings.get().loadState(NcvState())
            NcvSettings.get().fireChanged()
        } finally {
            super.tearDown()
        }
    }

    /** Writes extractor-shaped data: one Blueprint child of [cls] that overrides ServerOnly with [policy]. */
    private fun writeData(policy: String) {
        val a = asset.toString().replace('\\', '/')
        val json = """
            {"schema": 1, "source": "editor-cdo-extraction", "note": "test", "engineVersion": "5.8.0-test",
             "project": "${root.resolve("Game.uproject").toString().replace('\\', '/')}", "extractedAt": ${System.currentTimeMillis()},
             "durationMs": 1, "stats": {}, "errors": [],
             "abilities": [{"asset": "/Game/Abilities/GA_Child.GA_Child", "generatedClass": "/Game/Abilities/GA_Child.GA_Child_C",
               "parentClass": "/Script/Game.${cls.removePrefix("U")}", "nativeParentClass": "/Script/Game.${cls.removePrefix("U")}",
               "blueprintParents": [], "file": "$a", "fileSize": ${Files.size(asset)}, "fileMtime": ${Files.getLastModifiedTime(asset).toMillis()},
               "netExecutionPolicy": "$policy", "instancingPolicy": "InstancedPerActor", "netSecurityPolicy": "ClientOrServer",
               "parentNetExecutionPolicy": "ServerOnly", "overridesNetExecutionPolicy": ${policy != "ServerOnly"}, "inProject": true, "loaded": true}],
             "nativeClasses": [{"cls": "/Script/Game.${cls.removePrefix("U")}", "cppName": "$cls", "netExecutionPolicy": "ServerOnly"}]}
        """.trimIndent()
        val file = service.dataFileFor(root)
        Files.createDirectories(file.parent)
        Files.writeString(file, json)
        service.reload(root)
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what; region=" + regionOn(myFixture.editor, "GrantRewards();")?.let { "${it.gasPolicy} [${it.policySource}] ${it.title}" } + "; status=" + service.statusFor(root) + "; snapshot=" + service.snapshotFor(root)?.data?.abilities?.size)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(25)
        }
    }

    private fun regionOn(editor: Editor, text: String): Region? {
        val line = editor.document.text.lines().indexOfFirst { it.contains(text) }
        return EditorController.of(editor)?.currentSegments()?.firstOrNull { line in it.startLine..it.endLine }?.region
    }

    private fun barOn(editor: Editor, text: String): NetGutterBarRenderer? {
        val line = editor.document.text.lines().indexOfFirst { it.contains(text) }
        return editor.markupModel.allHighlighters.firstOrNull {
            it.gutterIconRenderer is NetGutterBarRenderer && editor.document.getLineNumber(it.startOffset) == line
        }?.gutterIconRenderer as NetGutterBarRenderer?
    }

    private fun open(): Editor {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("Source/Game/Private/$cls.cpp"))!!
        myFixture.openFileInEditor(vf)
        return myFixture.editor
    }

    fun testBlueprintOverrideRemovesServerBar() {
        val editor = open()
        // Without Blueprint data: ServerOnly in C++ -> Server bar.
        waitFor("C++ policy") { regionOn(editor, "GrantRewards();")?.gasPolicy == "ServerOnly" }
        assertEquals("C++ static (Blueprints not extracted)", regionOn(editor, "GrantRewards();")!!.policySource)
        waitFor("server bar") { barOn(editor, "GrantRewards();")?.region?.context == NetContext.SERVER }

        writeData("LocalPredicted")
        waitFor("Blueprint policy") { regionOn(editor, "GrantRewards();")?.gasPolicy == "ServerOnly | LocalPredicted" }
        val r = regionOn(editor, "GrantRewards();")!!
        assertEquals(NetContext.BOTH, r.context)
        assertEquals("C++ static + Blueprint CDO", r.policySource)
        // Both is hidden by default: the Server claim disappears instead of being shown wrongly.
        waitFor("bar removed") { barOn(editor, "GrantRewards();") == null }

        val compact = TooltipFormatter.compactHtml(r)
        assertTrue(compact, compact.contains("[C++ + BP]"))
        val detail = TooltipFormatter.detailHtml(r, service.statusFor(root))
        for (s in listOf("C++ static analysis", "Blueprint classes — Unreal Editor CDO extraction (not runtime)", "GA_Child", "overrides the parent", "LocalPredicted (overrides",
            "Policy source: C++ static + Blueprint CDO", "up to date", "not a runtime observation")) {
            assertTrue("missing '$s' in detail popup", detail.contains(s))
        }
    }

    fun testChangedBlueprintMarksDataOutdated() {
        writeData("ServerOnly")
        val editor = open()
        waitFor("fresh Blueprint data") { regionOn(editor, "GrantRewards();")?.policySource == "C++ static + Blueprint CDO" }
        assertEquals(NetContext.SERVER, regionOn(editor, "GrantRewards();")!!.context)

        // The Blueprint asset changes after the extraction (e.g. saved in the Unreal Editor).
        Files.write(asset, ByteArray(80))
        VfsUtil.markDirtyAndRefresh(false, false, false, asset.toFile())
        waitFor("outdated marker") { regionOn(editor, "GrantRewards();")?.policySource?.contains("outdated") == true }
        val r = regionOn(editor, "GrantRewards();")!!
        assertEquals(Confidence.LOW, r.confidence)
        assertTrue(r.evidence.any { it.text.contains("CHANGED since extraction") })
        assertTrue(service.statusFor(root), service.statusFor(root).contains("OUTDATED"))
        assertTrue(TooltipFormatter.compactHtml(r).contains("outdated"))
    }

    fun testRemovedDataFallsBackToCppAnalysis() {
        writeData("LocalPredicted")
        val editor = open()
        waitFor("Blueprint data") { regionOn(editor, "GrantRewards();")?.gasPolicy == "ServerOnly | LocalPredicted" }
        Files.delete(service.dataFileFor(root))
        service.reload(root)
        waitFor("C++ only") { regionOn(editor, "GrantRewards();")?.policySource == "C++ static (Blueprints not extracted)" }
        assertEquals(NetContext.SERVER, regionOn(editor, "GrantRewards();")!!.context)
        // Disabled in settings: same as no data.
        writeData("LocalPredicted")
        waitFor("Blueprint data again") { regionOn(editor, "GrantRewards();")?.gasPolicy == "ServerOnly | LocalPredicted" }
        NcvSettings.get().state.useBlueprintPolicies = false
        NcvSettings.get().fireChanged()
        waitFor("disabled") { regionOn(editor, "GrantRewards();")?.gasPolicy == "ServerOnly" }
    }
}
