package com.uncv.ide

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.testFramework.EditorTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import com.uncv.engine.model.NetContext
import com.uncv.ide.editor.EditorController
import com.uncv.ide.editor.GutterStripRenderer
import com.uncv.ide.editor.NetColors
import com.uncv.ide.editor.StripGeometry
import com.uncv.ide.editor.TextAreaStripRenderer
import com.uncv.ide.editor.TooltipFormatter
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.StripPosition
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Runs the real plugin wiring (editor factory listener -> controller -> background analysis -> highlighters) inside
 * the IntelliJ test framework and paints the editor into an image to check where and how bars are drawn.
 */
class StripRenderingTest : BasePlatformTestCase() {

    private val source = """
        UCLASS()
        class AMyActor : public AActor
        {
            GENERATED_BODY()
            UFUNCTION(Server, Reliable)
            void ServerFire();
        };

        void AMyActor::ServerFire_Implementation()
        {
            SpawnProjectile();
            PlaySound();
        }

        void AMyActor::Tick(float DeltaTime)
        {
            Prepare();
            if (GetNetMode() == NM_Client)
            {
                UpdateHud();
            }
        }
    """.trimIndent()

    override fun setUp() {
        super.setUp()
        // These tests cover the text-area and left-gutter renderers; GutterIconPlacementTest covers the default.
        NcvSettings.get().state.position = StripPosition.RIGHT_EDGE
    }

    override fun tearDown() {
        try {
            val s = NcvSettings.get().state
            s.position = StripPosition.GUTTER_ICONS
            s.showUnknown = false
            s.showBoth = false
            NcvSettings.get().fireChanged()
        } finally {
            super.tearDown()
        }
    }

    private fun openAndWait(): Editor {
        myFixture.configureByText("MyActor.cpp", source)
        val editor = myFixture.editor
        val controller = EditorController.of(editor)
        assertNotNull("controller must be attached by the editor factory listener", controller)
        waitFor { controller!!.currentSegments().isNotEmpty() && ourHighlighters(editor).isNotEmpty() }
        return editor
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for analysis")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    private fun ourHighlighters(editor: Editor): List<RangeHighlighter> =
        editor.markupModel.allHighlighters.filter { it.customRenderer is TextAreaStripRenderer || it.lineMarkerRenderer is GutterStripRenderer }

    private fun line(editor: Editor, h: RangeHighlighter) = editor.document.getLineNumber(h.startOffset) to editor.document.getLineNumber(h.endOffset)

    fun testHighlightersMatchAnalysis() {
        val editor = openAndWait()
        val bars = ourHighlighters(editor).map { line(editor, it) to (it.customRenderer as TextAreaStripRenderer).region.context }
        // Unknown regions are hidden by default; only Server (RPC body) and Client (NM_Client branch) remain.
        assertEquals(
            listOf((8 to 12) to NetContext.SERVER, (19 to 19) to NetContext.CLIENT),
            bars.sortedBy { it.first.first },
        )
        // Bars live in the editor's own markup model, not in the document model shared with the error stripe/VCS.
        val docHighlighters = com.intellij.openapi.editor.impl.DocumentMarkupModel.forDocument(editor.document, project, true).allHighlighters
        assertTrue(docHighlighters.none { it.customRenderer is TextAreaStripRenderer })
        // No error-stripe marks are produced.
        assertTrue(ourHighlighters(editor).all { it.getErrorStripeMarkColor(editor.colorsScheme) == null && it.errorStripeTooltip == null })
    }

    fun testBarIsPaintedAtTheRightEdge() {
        val editor = openAndWait()
        EditorTestUtil.setEditorVisibleSize(editor, 100, 30)
        val area = editor.scrollingModel.visibleArea
        // Headless: no JViewport layout runs, so stretch the content component to the viewport like Swing would.
        val content = editor.contentComponent
        content.setSize(maxOf(content.width, area.x + area.width), maxOf(content.height, area.y + area.height))
        val image = BufferedImage(area.width, area.height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        editor.contentComponent.paint(g)
        g.dispose()
        val out = File(System.getProperty("user.dir"), "build/reports/strip-render.png")
        out.parentFile.mkdirs()
        ImageIO.write(image, "png", out)

        val width = JBUI.scale(NcvSettings.get().state.stripWidth)
        val x = StripGeometry.stripX(editor, StripPosition.RIGHT_EDGE, width) - area.x + width / 2
        fun colorAtLine(l: Int) = Color(image.getRGB(x, editor.visualLineToY(l) - area.y + editor.lineHeight / 2), true)

        assertColorNear(NetColors.SERVER, colorAtLine(10), "server RPC body (line 11)")
        assertColorNear(NetColors.CLIENT, colorAtLine(19), "NM_Client branch (line 20)")
        // Unknown lines (plain function body) stay unpainted: the bar must not claim a context.
        val bg = editor.colorsScheme.defaultBackground
        assertColorNear(bg, colorAtLine(16), "unknown line (line 17)")
        // Nothing painted left of the strip on a server line (the bar does not cover code).
        assertColorNear(bg, Color(image.getRGB(x - width * 3, editor.visualLineToY(10) - area.y + editor.lineHeight / 2), true), "left of strip")
    }

    fun testSettingsSwitchPositionAndUnknownVisibility() {
        val editor = openAndWait()
        val settings = NcvSettings.get()
        settings.state.position = StripPosition.GUTTER
        settings.state.showUnknown = true
        settings.fireChanged()
        waitFor { ourHighlighters(editor).any { it.lineMarkerRenderer is GutterStripRenderer } }
        val contexts = ourHighlighters(editor).map { (it.lineMarkerRenderer as GutterStripRenderer).region.context }.toSet()
        assertEquals(setOf(NetContext.SERVER, NetContext.CLIENT, NetContext.UNKNOWN), contexts)
        assertTrue(ourHighlighters(editor).none { it.customRenderer is TextAreaStripRenderer })
    }

    fun testReanalysisAfterEdit() {
        val editor = openAndWait()
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(project) {
            val doc = editor.document
            val at = doc.text.indexOf("UpdateHud();")
            doc.insertString(at, "if (HasAuthority()) { Weird(); }\n            ")
        }
        waitFor {
            ourHighlighters(editor).any { h -> editor.document.getText(com.intellij.openapi.util.TextRange(h.startOffset, h.endOffset)).contains("Weird") }
        }
        // `HasAuthority()` inside the NM_Client branch: client process with authority over the actor -> Client.
        val weird = ourHighlighters(editor).first { h -> editor.document.getText(com.intellij.openapi.util.TextRange(h.startOffset, h.endOffset)).contains("Weird") }
        assertEquals(NetContext.CLIENT, (weird.customRenderer as TextAreaStripRenderer).region.context)
    }

    fun testTooltipContainsEvidence() {
        val editor = openAndWait()
        val server = ourHighlighters(editor).map { (it.customRenderer as TextAreaStripRenderer).region }.first { it.context == NetContext.SERVER }
        val compact = TooltipFormatter.compactHtml(server)
        assertTrue(compact, compact.contains("Confidence: <b>High</b>"))
        assertTrue(compact, compact.contains("UFUNCTION(Server) RPC implementation"))
        assertTrue(compact, compact.contains("Static analysis"))
        assertFalse("compact tooltip must not list evidence", compact.contains("Evidence") || compact.contains("Possible worlds"))

        val detail = TooltipFormatter.detailHtml(server)
        assertTrue(detail, detail.contains("UFUNCTION(Server, Reliable)"))
        assertTrue(detail, detail.contains("Confidence: High"))
        assertTrue(detail, detail.contains("Every possible execution world is on the Server side"))
        assertTrue(detail, detail.contains("<b>Limits</b>"))
        assertTrue(detail, detail.contains("Possible worlds"))
        assertTrue(detail, detail.contains("static analysis"))
    }

    fun testDetailLinksNavigate() {
        val editor = openAndWait()
        val client = ourHighlighters(editor).map { (it.customRenderer as TextAreaStripRenderer).region }.first { it.context == NetContext.CLIENT }
        val detail = TooltipFormatter.detailHtml(client)
        // The `if (GetNetMode() == NM_Client)` condition (0-based line 17) is a link into this file.
        val href = Regex("href='([^']+)'").findAll(detail).map { it.groupValues[1] }.toList()
        val target = href.mapNotNull { TooltipFormatter.parseNav(it) }.firstOrNull { it.path == null }
        assertEquals(com.uncv.ide.editor.NavTarget(null, 17), target)
        com.uncv.ide.editor.NetContextDetailPopup.navigate(project, editor, target!!)
        assertEquals(17, editor.caretModel.logicalPosition.line)
        // Paths with spaces and non-ASCII characters survive the round trip.
        val nav = com.uncv.ide.editor.NavTarget("C:/Unreal Projects/Café/Source/My Actor.h", 41)
        val html = "<a href='uncv-nav:${java.net.URLEncoder.encode(nav.path, Charsets.UTF_8)}#41'>x</a>"
        assertEquals(nav, TooltipFormatter.parseNav(Regex("href='([^']+)'").find(html)!!.groupValues[1]))
    }

    /** RPC declared in a header of a real on-disk Unreal project, implemented in a separate .cpp. */
    fun testCrossFileRpcThroughProjectHeaderIndex() {
        val root = com.intellij.openapi.util.io.FileUtil.createTempDirectory("uncv", "proj").toPath()
        java.nio.file.Files.writeString(root.resolve("Game.uproject"), "{}")
        val module = java.nio.file.Files.createDirectories(root.resolve("Source/Game"))
        java.nio.file.Files.writeString(module.resolve("Game.Build.cs"), "")
        val pub = java.nio.file.Files.createDirectories(module.resolve("Public"))
        val priv = java.nio.file.Files.createDirectories(module.resolve("Private"))
        java.nio.file.Files.writeString(pub.resolve("Turret.h"), """
            UCLASS()
            class GAME_API ATurret : public AActor
            {
                GENERATED_BODY()
            public:
                UFUNCTION(Client, Reliable)
                void ClientShowHit();
            };
        """.trimIndent())
        val cpp = priv.resolve("Turret.cpp")
        java.nio.file.Files.writeString(cpp, """
            #include "Turret.h"

            void ATurret::ClientShowHit_Implementation()
            {
                PlayHitMarker();
            }
        """.trimIndent())
        val vf = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(cpp)!!
        myFixture.openFileInEditor(vf)
        val editor = myFixture.editor
        // The header is indexed in the background; the controller re-analyzes when the index update is published.
        waitFor { ourHighlighters(editor).any { (it.customRenderer as? TextAreaStripRenderer)?.region?.context == NetContext.CLIENT } }
        val region = ourHighlighters(editor).map { (it.customRenderer as TextAreaStripRenderer).region }.single()
        assertEquals(com.uncv.engine.model.Confidence.MEDIUM, region.confidence)
        // Location points at the declaration line (`void ClientShowHit();`), right below the UFUNCTION macro.
        assertTrue(region.evidence.toString(), region.evidence.any { it.location == "Turret.h:7" })
        val status = com.uncv.ide.index.UnrealHeaderIndexService.getInstance(project).statusText
        // The light-test project is shared between tests, so other tests' scopes may be indexed as well.
        assertTrue(status, Regex("""[1-9]\d* RPC declarations""").containsMatchIn(status))
    }

    /**
     * Gutter fallback: the bar must not share space with breakpoints (icon area) or VCS change markers, which the
     * platform paints at getLineMarkerFreePaintersAreaOffset()/getExtraLineMarkerFreePaintersAreaOffset().
     */
    fun testGutterBarAvoidsIconAndVcsAreas() {
        val editor = openAndWait() as com.intellij.openapi.editor.ex.EditorEx
        editor.settings.isLineNumbersShown = true
        val settings = NcvSettings.get()
        settings.state.position = StripPosition.GUTTER
        settings.fireChanged()
        waitFor { ourHighlighters(editor).any { it.lineMarkerRenderer is GutterStripRenderer } }
        val gutter = editor.gutterComponentEx
        gutter.revalidateMarkup()
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        val height = editor.visualLineToY(editor.document.lineCount)
        gutter.setSize(gutter.preferredSize.width, height)
        val image = BufferedImage(gutter.width, height, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        gutter.paint(g)
        g.dispose()
        ImageIO.write(image, "png", File(System.getProperty("user.dir"), "build/reports/strip-gutter.png"))

        val painted = ourHighlighters(editor).mapNotNull { (it.lineMarkerRenderer as? GutterStripRenderer)?.lastPaintedX }.filter { !it.isEmpty() }
        assertTrue("gutter renderer was not painted", painted.isNotEmpty())
        val iconStart = gutter.iconAreaOffset
        val vcsStart = minOf(gutter.lineMarkerFreePaintersAreaOffset, gutter.extraLineMarkerFreePaintersAreaOffset)
        for (r in painted) {
            assertTrue("bar $r overlaps icon area at $iconStart", r.last < iconStart)
            assertTrue("bar $r overlaps VCS marker area at $vcsStart", r.last < vcsStart)
        }
    }

    /** Renders a showcase file to build/reports/strip-demo.png (documentation screenshot; light theme, headless). */
    fun testRenderDemo() {
        val demo = """
            UCLASS()
            class AWeapon : public AActor
            {
                GENERATED_BODY()
                UFUNCTION(Server, Reliable) void ServerFire(FVector Dir);
                UFUNCTION(NetMulticast, Unreliable) void MulticastFx();
                UFUNCTION(Client, Reliable) void ClientAmmo(int32 Ammo);
            };

            void AWeapon::ServerFire_Implementation(FVector Dir)
            {
                SpawnProjectile(Dir);          // Server, high: Server RPC
                MulticastFx();
            }

            void AWeapon::MulticastFx_Implementation()
            {
                PlayMuzzleFlash();             // Both, medium: multicast
                if (!HasAuthority())
                {
                    PlayLocalSound();          // Client, high: proxy
                }
            }

            void AWeapon::ClientAmmo_Implementation(int32 Ammo)
            {
                UpdateHud(Ammo);               // Client, medium: owning client (typical)
            }

            void AWeapon::Reload()
            {
                StartAnim();                   // Unknown: depends on caller (hidden)
                if (!HasAuthority())
                {
                    return;
                }
                Ammo = MaxAmmo;                // Server, medium: authority (dashed)
                if (GetNetMode() == NM_DedicatedServer)
                {
                    LogToBackend();            // Server, high: dedicated server
                }
                GetWorldTimerManager().SetTimer(H, [this]()
                {
                    FinishReload();            // Unknown: lambda (hidden)
                }, 1.f, false);
            }
        """.trimIndent()
        NcvSettings.get().state.showBoth = true // hidden by default; the demo shows every style
        myFixture.configureByText("Weapon.cpp", demo)
        val editor = myFixture.editor
        waitFor { EditorController.of(editor)?.currentSegments()?.isNotEmpty() == true && ourHighlighters(editor).size >= 6 }
        EditorTestUtil.setEditorVisibleSize(editor, 80, 50)
        val area = editor.scrollingModel.visibleArea
        val content = editor.contentComponent
        content.setSize(maxOf(content.width, area.x + area.width), maxOf(content.height, area.y + area.height))
        val image = BufferedImage(area.width, editor.visualLineToY(editor.document.lineCount) + 4, BufferedImage.TYPE_INT_ARGB)
        val g = image.createGraphics()
        content.paint(g)
        g.dispose()
        val out = File(System.getProperty("user.dir"), "build/reports/strip-demo.png")
        ImageIO.write(image, "png", out)
        val contexts = ourHighlighters(editor).map { (it.customRenderer as TextAreaStripRenderer).region.let { r -> r.context to r.confidence } }.toSet()
        assertTrue(contexts.toString(), contexts.containsAll(listOf(
            NetContext.SERVER to com.uncv.engine.model.Confidence.HIGH,
            NetContext.SERVER to com.uncv.engine.model.Confidence.MEDIUM,
            NetContext.BOTH to com.uncv.engine.model.Confidence.MEDIUM,
            NetContext.CLIENT to com.uncv.engine.model.Confidence.HIGH,
            NetContext.CLIENT to com.uncv.engine.model.Confidence.MEDIUM,
        )))
    }

    private fun assertColorNear(expected: Color, actual: Color, what: String) {
        val d = Math.abs(expected.red - actual.red) + Math.abs(expected.green - actual.green) + Math.abs(expected.blue - actual.blue)
        assertTrue("$what: expected ~$expected but was $actual", d < 40)
    }
}
