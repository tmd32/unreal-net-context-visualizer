package com.uncv.ide

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.xmlb.XmlSerializer
import com.uncv.engine.model.Confidence
import com.uncv.engine.model.NetContext
import com.uncv.ide.editor.EditorController
import com.uncv.ide.editor.NetGutterBarRenderer
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.NcvState

/** Display filters are render-only: analysis results stay identical, hidden ranges stay blank and are not merged over. */
class DisplayFilterTest : BasePlatformTestCase() {

    private val source = """
        UCLASS()
        class AMyActor : public AActor
        {
            GENERATED_BODY()
            UFUNCTION(Server, Reliable) void ServerFire();
            UFUNCTION(NetMulticast, Unreliable) void MulticastFx();
        };

        void AMyActor::ServerFire_Implementation()
        {
            Before();
            Before2();
            // v0.4: a SetTimer lambda would follow the timer (Server); AsyncTask lambdas stay Unknown.
            AsyncTask(ENamedThreads::GameThread, [this]()
            {
                InLambda();
            });
            After();
        }

        void AMyActor::MulticastFx_Implementation()
        {
            PlayFx();
            if (!HasAuthority())
            {
                OnlyRemote();
            }
        }

        void AMyActor::Tick(float DeltaTime)
        {
            if (HasAuthority())
            {
                AuthorityOnly();
            }
            if (GetNetMode() == NM_Client)
            {
                NetModeClient();
            }
        }
    """.trimIndent()

    override fun setUp() {
        super.setUp()
        NcvSettings.get().loadState(NcvState())
    }

    override fun tearDown() {
        try {
            NcvSettings.get().loadState(NcvState())
            NcvSettings.get().fireChanged()
        } finally {
            super.tearDown()
        }
    }

    private fun open(): Editor {
        myFixture.configureByText("Filters.cpp", source)
        val editor = myFixture.editor
        waitFor { EditorController.of(editor)?.currentSegments()?.isNotEmpty() == true && bars(editor).isNotEmpty() }
        return editor
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) fail("timed out")
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            Thread.sleep(20)
        }
    }

    private fun bars(editor: Editor): List<RangeHighlighter> =
        editor.markupModel.allHighlighters.filter { it.gutterIconRenderer is NetGutterBarRenderer }

    private fun barLines(editor: Editor): Map<Int, NetGutterBarRenderer> =
        bars(editor).associate { editor.document.getLineNumber(it.startOffset) to it.gutterIconRenderer as NetGutterBarRenderer }

    private fun lineOf(text: String) = source.lines().indexOfFirst { it.contains(text) }

    private fun change(block: NcvState.() -> Unit) {
        NcvSettings.get().state.block()
        NcvSettings.get().fireChanged()
    }

    fun testDefaults() {
        val s = NcvState()
        assertTrue(s.showServer)
        assertTrue(s.showClient)
        assertFalse(s.showBoth)
        assertFalse(s.showUnknown)
        assertTrue(s.showAuthorityConditional)
        assertTrue(s.showHighConfidence && s.showMediumConfidence && s.showLowConfidence)
    }

    fun testSettingsSurviveSerialization() {
        val s = NcvState().apply {
            showBoth = true
            showAuthorityConditional = false
            showMediumConfidence = false
            callGraphMaxDepth = 3
        }
        val restored = XmlSerializer.deserialize(XmlSerializer.serialize(s), NcvState::class.java)
        assertTrue(restored.showBoth)
        assertFalse(restored.showAuthorityConditional)
        assertFalse(restored.showMediumConfidence)
        assertEquals(3, restored.callGraphMaxDepth)
        assertTrue(restored.showServer)
    }

    fun testBothHiddenByDefaultAndFiltersDoNotChangeAnalysis() {
        val editor = open()
        val controller = EditorController.of(editor)!!
        val analysisBefore = controller.currentSegments()
        val lines = barLines(editor)
        // Multicast body is Both -> hidden; its !HasAuthority() branch (Client) stays visible as its own segment.
        assertFalse(lineOf("PlayFx();") in lines)
        val remote = lines[lineOf("OnlyRemote();")]!!
        assertEquals(NetContext.CLIENT, remote.region.context)
        assertTrue(remote.barIcon.first && remote.barIcon.last)

        change { showBoth = true }
        // Applied synchronously from the cached analysis (no waiting): Both lines now have bars.
        val withBoth = barLines(editor)
        assertEquals(NetContext.BOTH, withBoth[lineOf("PlayFx();")]!!.region.context)
        // The Client branch is still its own segment, not merged into the Both bar.
        assertEquals(NetContext.CLIENT, withBoth[lineOf("OnlyRemote();")]!!.region.context)
        assertTrue(withBoth[lineOf("OnlyRemote();")]!!.barIcon.first)
        // Both bar: ends on the `{` line above the branch and restarts on the `}` line below it.
        assertTrue(withBoth[lineOf("OnlyRemote();") - 1]!!.barIcon.last)
        assertTrue(withBoth[lineOf("OnlyRemote();") + 1]!!.barIcon.first)
        // The analysis itself is untouched by the filter.
        assertEquals(analysisBefore, controller.currentSegments())
    }

    fun testHiddenRangeIsNotBridged() {
        val editor = open()
        val lines = barLines(editor)
        // Lambda body is Unknown (hidden): no bars inside, and the Server bar is split around it.
        assertNull(lines[lineOf("InLambda();")])
        val beforeLambda = lines[lineOf("AsyncTask(")]!!
        val afterLambda = lines[lineOf("After();")]!!
        assertEquals(NetContext.SERVER, beforeLambda.region.context)
        assertTrue("segment before the hidden range must end there", beforeLambda.barIcon.last)
        assertTrue("segment after the hidden range must start there", afterLambda.barIcon.first)
    }

    fun testAuthorityFilterIsIndependentOfNetModeAndRules() {
        val editor = open()
        assertEquals(NetContext.SERVER, barLines(editor)[lineOf("AuthorityOnly();")]!!.region.context)
        change { showAuthorityConditional = false }
        val lines = barLines(editor)
        assertNull("HasAuthority() branch is hidden", lines[lineOf("AuthorityOnly();")])
        assertNull("!HasAuthority() branch is hidden", lines[lineOf("OnlyRemote();")])
        assertEquals("net-mode branch is unaffected", NetContext.CLIENT, lines[lineOf("NetModeClient();")]!!.region.context)
        assertEquals("RPC rule is unaffected", NetContext.SERVER, lines[lineOf("Before();")]!!.region.context)
    }

    fun testConfidenceFilter() {
        val editor = open()
        val authority = barLines(editor)[lineOf("AuthorityOnly();")]!!.region
        assertEquals(Confidence.MEDIUM, authority.confidence)
        change { showMediumConfidence = false }
        val lines = barLines(editor)
        assertNull(lines[lineOf("AuthorityOnly();")])
        assertEquals(Confidence.HIGH, lines[lineOf("Before();")]!!.region.confidence)
        change { showHighConfidence = false; showMediumConfidence = true }
        val lines2 = barLines(editor)
        assertNull(lines2[lineOf("Before();")])
        assertNotNull(lines2[lineOf("AuthorityOnly();")])
    }
}
