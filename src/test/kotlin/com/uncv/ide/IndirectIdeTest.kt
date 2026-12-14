package com.uncv.ide

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.util.io.FileUtil
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.uncv.engine.model.Confidence
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import com.uncv.ide.editor.EditorController
import com.uncv.ide.editor.NetGutterBarRenderer
import com.uncv.ide.editor.TooltipFormatter
import com.uncv.ide.settings.NcvSettings
import com.uncv.ide.settings.NcvState
import java.nio.file.Files
import java.nio.file.Path

/** AbilityTask / timer callbacks through the IDE pipeline: bars follow the invocation site, the popup lists the path. */
class IndirectIdeTest : BasePlatformTestCase() {

    private lateinit var root: Path
    private val cls get() = "UGA_" + getTestName(false)

    override fun setUp() {
        super.setUp()
        NcvSettings.get().loadState(NcvState())
        root = FileUtil.createTempDirectory("uncv", "indirect").toPath()
        Files.writeString(root.resolve("Game.uproject"), "{}")
        val module = Files.createDirectories(root.resolve("Source/Game"))
        Files.writeString(module.resolve("Game.Build.cs"), "")
        Files.writeString(Files.createDirectories(module.resolve("Public")).resolve("$cls.h"), """
            UCLASS()
            class GAME_API $cls : public UGameplayAbility
            {
                GENERATED_BODY()
            public:
                virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
                UFUNCTION() void OnServerEvent(FGameplayEventData Payload);
                UFUNCTION() void OnAnyEvent(FGameplayEventData Payload);
                void OnTimer();
            };
        """.trimIndent())
        Files.writeString(Files.createDirectories(module.resolve("Private")).resolve("$cls.cpp"), """
            #include "$cls.h"

            void $cls::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
            {
                UAbilityTask_WaitGameplayEvent* AnyTask = UAbilityTask_WaitGameplayEvent::WaitGameplayEvent(this, AnyTag);
                AnyTask->EventReceived.AddDynamic(this, &$cls::OnAnyEvent);
                AnyTask->ReadyForActivation();
                if (HasAuthority(&ActivationInfo))
                {
                    UAbilityTask_WaitGameplayEvent* Task = UAbilityTask_WaitGameplayEvent::WaitGameplayEvent(this, ServerTag);
                    Task->EventReceived.AddDynamic(this, &$cls::OnServerEvent);
                    Task->ReadyForActivation();
                    GetWorld()->GetTimerManager().SetTimer(Handle2, this, &$cls::OnTimer, 1.f, false);
                }
            }

            void $cls::OnServerEvent(FGameplayEventData Payload)
            {
                ApplyServerDamage();
            }

            void $cls::OnAnyEvent(FGameplayEventData Payload)
            {
                PlayCue();
            }

            void $cls::OnTimer()
            {
                ServerTimerWork();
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
            if (System.currentTimeMillis() > deadline) fail("timed out waiting for $what; PlayCue region: " + regionOn(myFixture.editor, "PlayCue();")?.let { r -> r.title + " | " + r.evidence.joinToString(" | ") { it.text } })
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

    fun testTaskAndTimerCallbacksInEditor() {
        val vf = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root.resolve("Source/Game/Private/$cls.cpp"))!!
        myFixture.openFileInEditor(vf)
        val editor = myFixture.editor
        waitFor("callback analysis") { barOn(editor, "ApplyServerDamage();")?.region?.context == NetContext.SERVER }
        val server = regionOn(editor, "ApplyServerDamage();")!!
        assertEquals(Confidence.LOW, server.confidence)
        // Task activated outside the authority branch: both instances run it -> Both (hidden by default). This needs the
        // ability class from the header index, which may arrive after the first analysis.
        waitFor("ability policy") { regionOn(editor, "PlayCue();")?.context == NetContext.BOTH }.also { }
        assertNull(barOn(editor, "PlayCue();"))
        waitFor("timer callback") { barOn(editor, "ServerTimerWork();")?.region?.context == NetContext.SERVER }

        val compact = TooltipFormatter.compactHtml(server)
        assertTrue(compact, compact.contains("Callback"))
        assertTrue(compact, compact.contains("Static analysis"))
        val detail = TooltipFormatter.detailHtml(server)
        for (s in listOf("Callback paths (AbilityTask / delegate / timer)", "AbilityTask callback", "UAbilityTask_WaitGameplayEvent",
            "registration only", "ReadyForActivation", "ShouldBroadcastAbilityTaskDelegates", "Lifetime")) {
            assertTrue("missing '$s' in detail popup", detail.contains(s))
        }
    }
}
