package com.uncv.ide

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uncv.engine.model.Confidence
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import com.uncv.ide.editor.EditorController
import com.uncv.ide.editor.NetGutterBarRenderer
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.NcvState
import java.nio.file.Files
import java.nio.file.Path

/** Call-graph inference through the real IDE pipeline (background project scan + per-editor analysis). */
class CallGraphIdeTest : BasePlatformTestCase() {

    private lateinit var root: Path

    override fun setUp() {
        super.setUp()
        NcvSettings.get().loadState(NcvState().apply { showLowConfidence = true })
        root = FileUtil.createTempDirectory("uncv", "cg").toPath()
        Files.writeString(root.resolve("Game.uproject"), "{}")
        val module = Files.createDirectories(root.resolve("Source/Game"))
        Files.writeString(module.resolve("Game.Build.cs"), "")
        Files.writeString(Files.createDirectories(module.resolve("Public")).resolve("Turret.h"), """
            UCLASS()
            class GAME_API ATurret : public AActor
            {
                GENERATED_BODY()
            public:
                UFUNCTION(Server, Reliable)
                void ServerFire();
                void ApplyDamage();
                void Step1();
                void Step2();
            };
        """.trimIndent())
        val priv = Files.createDirectories(module.resolve("Private"))
        Files.writeString(priv.resolve("Turret.cpp"), """
            #include "Turret.h"

            void ATurret::ServerFire_Implementation()
            {
                ApplyDamage();
                Step1();
            }
        """.trimIndent())
        Files.writeString(priv.resolve("TurretDamage.cpp"), """
            #include "Turret.h"

            void ATurret::ApplyDamage()
            {
                Health -= 10.f;
            }

            void ATurret::Step1()
            {
                Step2();
            }

            void ATurret::Step2()
            {
                Deep();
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

    private fun regionOnLine(editor: Editor, text: String): Region? {
        val line = editor.document.text.lines().indexOfFirst { it.contains(text) }
        return EditorController.of(editor)?.currentSegments()?.firstOrNull { line in it.startLine..it.endLine }?.region
    }

    private fun openDamageFile(): Editor {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("Source/Game/Private/TurretDamage.cpp"))!!
        myFixture.openFileInEditor(vf)
        return myFixture.editor
    }

    fun testHelperInOtherFileIsInferredFromServerRpc() {
        val editor = openDamageFile()
        waitFor("inference of ApplyDamage") { regionOnLine(editor, "Health -= 10.f")?.context == NetContext.SERVER }
        val r = regionOnLine(editor, "Health -= 10.f")!!
        assertEquals(Confidence.LOW, r.confidence)
        val site = r.evidence.single { it.kind == EvidenceKind.CALL_SITE }
        assertTrue(site.text, site.text.contains("ATurret::ServerFire_Implementation"))
        assertEquals("Turret.cpp:5", site.location)
        assertTrue(site.targetPath!!.endsWith("/Source/Game/Private/Turret.cpp"))
        assertTrue(r.evidence.any { it.text.contains("not proven to run only") })
        // Rendered as a Low-confidence (outline) gutter bar.
        val bar = editor.markupModel.allHighlighters.mapNotNull { it.gutterIconRenderer as? NetGutterBarRenderer }
            .firstOrNull { it.region.context == NetContext.SERVER }
        assertNotNull(bar)
        // Two-step chain within the default depth.
        waitFor("inference of Step2") { regionOnLine(editor, "Deep();")?.context == NetContext.SERVER }
    }

    fun testDepthLimitAndDisableSetting() {
        NcvSettings.get().state.callGraphMaxDepth = 1
        val editor = openDamageFile()
        waitFor("inference of ApplyDamage") { regionOnLine(editor, "Health -= 10.f")?.context == NetContext.SERVER }
        // Step1 is depth 1 (inferred); Step2 would be depth 2 > 1.
        assertEquals(NetContext.SERVER, regionOnLine(editor, "Step2();")?.context)
        val deep = regionOnLine(editor, "Deep();")!!
        assertEquals(NetContext.UNKNOWN, deep.context)
        assertTrue(deep.evidence.any { it.text.contains("maximum call depth") })

        NcvSettings.get().state.callGraphEnabled = false
        NcvSettings.get().fireChanged()
        waitFor("call graph disabled") { regionOnLine(editor, "Health -= 10.f")?.context == NetContext.UNKNOWN }
    }
}
