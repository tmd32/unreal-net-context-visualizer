package com.uncv.ide

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import com.uncv.ide.editor.EditorController
import com.uncv.ide.editor.NetGutterBarRenderer
import com.uncv.ide.editor.TooltipFormatter
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.NcvState
import java.nio.file.Files
import java.nio.file.Path

/** GAS policy analysis through the IDE pipeline (project scan, editor analysis, gutter bars, tooltip / popup content). */
class GasIdeTest : BasePlatformTestCase() {

    private lateinit var root: Path
    // Unique per test: the light-test project is shared, and UE class names must be unique in a project.
    private val cls get() = "UGA_" + getTestName(false)

    override fun setUp() {
        super.setUp()
        NcvSettings.get().loadState(NcvState())
        root = FileUtil.createTempDirectory("uncv", "gas").toPath()
        Files.writeString(root.resolve("Game.uproject"), "{}")
        val module = Files.createDirectories(root.resolve("Source/Game"))
        Files.writeString(module.resolve("Game.Build.cs"), "")
        Files.writeString(Files.createDirectories(module.resolve("Public")).resolve("${cls}.h"), """
            UCLASS()
            class GAME_API $cls : public UGameplayAbility
            {
                GENERATED_BODY()
            public:
                $cls();
                virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
            };
        """.trimIndent())
        Files.writeString(Files.createDirectories(module.resolve("Private")).resolve("${cls}.cpp"), """
            #include "${cls}.h"

            $cls::$cls()
            {
                NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::LocalPredicted;
            }

            void $cls::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
            {
                CommonWork();
                if (HasAuthority(&ActivationInfo))
                {
                    SpawnProjectile();
                }
                else
                {
                    PlayLocalFx();
                }
            }
        """.trimIndent())
    }

    override fun tearDown() {
        try {
            NcvSettings.get().loadState(NcvState())
            NcvSettings.get().fireChanged()
        } finally {
            super.tearDown()
        }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 20_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(25)
        }
    }

    private fun lineOf(editor: Editor, text: String) = editor.document.text.lines().indexOfFirst { it.contains(text) }

    private fun regionOn(editor: Editor, text: String): Region? {
        val line = lineOf(editor, text)
        return EditorController.of(editor)?.currentSegments()?.firstOrNull { line in it.startLine..it.endLine }?.region
    }

    private fun barOn(editor: Editor, text: String): NetGutterBarRenderer? {
        val line = lineOf(editor, text)
        return editor.markupModel.allHighlighters.firstOrNull {
            it.gutterIconRenderer is NetGutterBarRenderer && editor.document.getLineNumber(it.startOffset) == line
        }?.gutterIconRenderer as NetGutterBarRenderer?
    }

    private fun open(): Editor {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("Source/Game/Private/${cls}.cpp"))!!
        myFixture.openFileInEditor(vf)
        return myFixture.editor
    }

    fun testLocalPredictedAbilityInEditor() {
        val editor = open()
        waitFor("policy analysis") { regionOn(editor, "CommonWork();")?.gasPolicy == "LocalPredicted" }
        val fn = regionOn(editor, "CommonWork();")!!
        assertEquals(NetContext.BOTH, fn.context)
        // Default display settings: Both is hidden, Server/Client branches are shown.
        assertNull(barOn(editor, "CommonWork();"))
        val server = barOn(editor, "SpawnProjectile();")!!
        val client = barOn(editor, "PlayLocalFx();")!!
        assertEquals(NetContext.SERVER, server.region.context)
        assertEquals(NetContext.CLIENT, client.region.context)

        val compact = TooltipFormatter.compactHtml(server.region)
        assertTrue(compact, compact.contains("Policy: <b>LocalPredicted</b>"))
        assertTrue(compact, compact.contains("GAS activation authority branch"))
        assertTrue(compact, compact.contains("Static analysis"))
        assertFalse(compact, compact.contains("Possible worlds"))

        val detail = TooltipFormatter.detailHtml(client.region)
        for (s in listOf("NetExecutionPolicy: LocalPredicted", "ActivationMode / prediction path", "{Predicting, Confirmed, Rejected}",
            "Not determined", "Blueprint subclass can override", "Limits", "Possible worlds", "Predicted activation path")) {
            assertTrue("missing '$s' in detail popup", detail.contains(s))
        }
    }

    fun testEditingThePolicyUpdatesTheAnalysis() {
        val editor = open()
        waitFor("initial policy") { regionOn(editor, "CommonWork();")?.gasPolicy == "LocalPredicted" }
        WriteCommandAction.runWriteCommandAction(project) {
            val doc = editor.document
            val at = doc.text.indexOf("LocalPredicted;")
            doc.replaceString(at, at + "LocalPredicted".length, "ServerOnly")
        }
        waitFor("updated policy") { regionOn(editor, "CommonWork();")?.gasPolicy == "ServerOnly" }
        assertEquals(NetContext.SERVER, regionOn(editor, "CommonWork();")!!.context)
        // The non-authority branch contradicts ServerOnly.
        val never = regionOn(editor, "PlayLocalFx();")!!
        assertEquals(NetContext.UNKNOWN, never.context)
        waitFor("bar for ServerOnly body") { barOn(editor, "CommonWork();")?.region?.context == NetContext.SERVER }
    }
}
