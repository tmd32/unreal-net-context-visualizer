package com.uncv.engine

import com.uncv.engine.analysis.CallKind
import com.uncv.engine.analysis.FnKey
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.ProjectAnalyzer
import com.uncv.engine.analysis.RegionLayout
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.NetContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Call-graph propagation over a small multi-file project. Markers as in NetContextAnalysisTest:
 * `//@Server:LOW` = innermost region on that line.
 */
class CallGraphTest {

    private val header = """
        UCLASS()
        class AMyActor : public AActor
        {
            GENERATED_BODY()
        public:
            UFUNCTION(Server, Reliable) void ServerLogic();
            UFUNCTION(Client, Reliable) void ClientLogic();
            void ProcessDamage();
            void UpdateHealth();
            void SharedHelper();
            void ClientOnlyHelper();
            void Recursive(int32 N);
            void PingA();
            void PingB();
            void CycleA();
            void CycleB();
            void Overloaded(int32 A);
            void Overloaded(int32 A, int32 B);
            void WithDefault(int32 A, int32 B = 0);
            void Deep1(); void Deep2(); void Deep3(); void Deep4(); void Deep5(); void Deep6();
            virtual void BeginPlay() override;
            virtual void ProjectVirtual();
            void OnHitCallback();
            void TimerCallback();
            UFUNCTION(BlueprintCallable) void BlueprintEntry();
            void CalledFromLambda();
            void CalledFromUnknown();
            void CalledFromAsyncLambda();
            void GuardedFromUnknown();
            void CalledOnOtherObject();
            void FromOtherFile();
            void Setup();
            void Untouched();
            UFUNCTION() void OnRep_Health();
            UPROPERTY(ReplicatedUsing = OnRep_Health) float Health;
        };
    """.trimIndent()

    private val actorCpp = """
        #include "MyActor.h"

        void AMyActor::ServerLogic_Implementation()
        {
            ProcessDamage(); //@Server:HIGH
            SharedHelper();
            Recursive(3);
            PingA();
            Overloaded(1);
            WithDefault(1);
            Deep1();
            ProjectVirtual();
            OnHitCallback();
            BlueprintEntry();
            OtherActor->CalledOnOtherObject();
            FromOtherFile();
            GetWorldTimerManager().SetTimer(H, [this]()
            {
                CalledFromLambda(); //@Server:LOW
            }, 1.f, false);
            AsyncTask(ENamedThreads::GameThread, [this]()
            {
                CalledFromAsyncLambda(); //@Unknown
            });
        }

        void AMyActor::ClientLogic_Implementation()
        {
            if (!HasAuthority())
            {
                ClientOnlyHelper();
                SharedHelper();
                Overloaded(1, 2);
            }
        }

        void AMyActor::ProcessDamage()
        {
            UpdateHealth(); //@Server:LOW
        }

        void AMyActor::UpdateHealth()
        {
            Health -= 1.f; //@Server:LOW
        }

        void AMyActor::SharedHelper()
        {
            Common(); //@Both:LOW
        }

        void AMyActor::ClientOnlyHelper()
        {
            Hud(); //@Client:LOW
        }

        void AMyActor::Recursive(int32 N)
        {
            if (N > 0) Recursive(N - 1); //@Server:LOW
        }

        void AMyActor::PingA()
        {
            PingB(); //@Server:LOW
        }

        void AMyActor::PingB()
        {
            PingA(); //@Server:LOW
        }

        void AMyActor::CycleA()
        {
            CycleB(); //@Unknown
        }

        void AMyActor::CycleB()
        {
            CycleA(); //@Unknown
        }

        void AMyActor::Overloaded(int32 A)
        {
            ServerOverload(); //@Server:LOW
        }

        void AMyActor::Overloaded(int32 A, int32 B)
        {
            ClientOverload(); //@Client:LOW
        }

        void AMyActor::WithDefault(int32 A, int32 B)
        {
            DefaultArgs(); //@Server:LOW
        }

        void AMyActor::Deep1()
        {
            Deep2(); //@Server:LOW
        }

        void AMyActor::Deep2()
        {
            Deep3(); //@Server:LOW
        }

        void AMyActor::Deep3()
        {
            Deep4(); //@Server:LOW
        }

        void AMyActor::Deep4()
        {
            Deep5(); //@Server:LOW
        }

        void AMyActor::Deep5()
        {
            Deep6(); //@Unknown
        }

        void AMyActor::Deep6()
        {
            TooDeep(); //@Unknown
        }

        void AMyActor::BeginPlay()
        {
            Super::BeginPlay(); //@Unknown
            CalledFromUnknown();
            if (HasAuthority())
            {
                GuardedFromUnknown(); //@Server:MEDIUM
            }
            ServerLogic();
        }

        void AMyActor::CalledFromUnknown()
        {
            A(); //@Unknown
        }

        void AMyActor::GuardedFromUnknown()
        {
            B(); //@Server:LOW
        }

        void AMyActor::ProjectVirtual()
        {
            C(); //@Server:LOW
        }

        void AMyActor::OnHitCallback()
        {
            D(); //@Unknown
        }

        void AMyActor::TimerCallback()
        {
            T(); //@Unknown
        }

        void AMyActor::BlueprintEntry()
        {
            E(); //@Unknown
        }

        void AMyActor::CalledFromLambda()
        {
            F(); //@Server:LOW
        }

        void AMyActor::CalledFromAsyncLambda()
        {
            F2(); //@Unknown
        }

        void AMyActor::CalledOnOtherObject()
        {
            G(); //@Server:LOW
        }

        void AMyActor::Setup()
        {
            OnHit.AddDynamic(this, &AMyActor::OnHitCallback);
            GetWorldTimerManager().SetTimer(Handle, this, &AMyActor::TimerCallback, 1.f, true);
            ClientLogic();
        }

        void AMyActor::OnRep_Health()
        {
            Recompute(); //@Client:MEDIUM
        }

        void AMyActor::Untouched()
        {
            I(); //@Unknown
        }
    """.trimIndent()

    private val otherCpp = """
        #include "MyActor.h"

        void AMyActor::FromOtherFile()
        {
            J(); //@Server:LOW
        }
    """.trimIndent()

    private val files = mapOf(
        "Game/Public/MyActor.h" to header,
        "Game/Private/MyActor.cpp" to actorCpp,
        "Game/Private/Other.cpp" to otherCpp,
    )

    private val project = ProjectAnalyzer(files, maxDepth = 4)
    private val marker = Regex("""//@(\w+)(?::(\w+))?\s*$""")

    private fun check(path: String) {
        val code = files.getValue(path)
        val segments = RegionLayout.flatten(project.regions(path), LineIndex(code))
        val failures = ArrayList<String>()
        code.lines().forEachIndexed { i, l ->
            val m = marker.find(l) ?: return@forEachIndexed
            val seg = segments.firstOrNull { i in it.startLine..it.endLine }
            val actual = seg?.region?.context?.label ?: "None"
            val conf = seg?.region?.confidence?.name
            val expConf = m.groupValues[2].ifEmpty { null }
            if (!actual.equals(m.groupValues[1], true) || (expConf != null && expConf != conf)) {
                failures += "$path:${i + 1}: expected ${m.groupValues[1]}${expConf?.let { ":$it" } ?: ""} but was $actual:$conf (${seg?.region?.title})  | ${l.trim()}"
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    private fun inferred(name: String, params: Int = 0) = project.inferred[FnKey("AMyActor", name, params)]

    @Test
    fun `contexts propagate through the call graph`() = check("Game/Private/MyActor.cpp")

    @Test
    fun `functions defined in another file are resolved through the header`() = check("Game/Private/Other.cpp")

    @Test
    fun `call-site context and function context are distinct and evidence lists call sites`() {
        val shared = inferred("SharedHelper")!!
        assertTrue(shared.known)
        assertEquals(2, shared.callers.size)
        assertEquals(setOf("Server", "Client"), shared.callers.map { it.contextLabel }.toSet())
        val clientSite = shared.callers.first { it.contextLabel == "Client" }
        assertEquals("`!HasAuthority()` is true", clientSite.conditionText)
        assertEquals("Game/Private/MyActor.cpp", clientSite.path)

        val regions = project.regions("Game/Private/MyActor.cpp")
        val fn = regions.first { it.title.startsWith("Both — Inferred") }
        val sites = fn.evidence.filter { it.kind == EvidenceKind.CALL_SITE }
        assertEquals(2, sites.size)
        assertTrue(sites.all { it.targetPath == "Game/Private/MyActor.cpp" && it.targetLine != null })
        assertTrue(fn.evidence.any { it.kind == EvidenceKind.CAVEAT && it.text.contains("not proven to run only") })
        assertEquals(com.uncv.engine.model.Confidence.LOW, fn.confidence)
        assertTrue(fn.confidenceReason.contains("Inferred from 2 known call site(s)"), fn.confidenceReason)
    }

    @Test
    fun `unanalyzable paths are explained`() {
        fun reasons(name: String) = inferred(name)!!.unknownReasons.joinToString(" | ").lowercase()
        // v0.4: the delegate binding is analyzed; `OnHit` is not declared in project code (engine delegate), so it stays unknown.
        assertTrue(reasons("OnHitCallback").contains("engine or plugin delegate"), reasons("OnHitCallback"))
        // v0.4: the timer fires where SetTimer was called (Setup), whose own context is unknown.
        assertTrue(reasons("TimerCallback").contains("setup") && reasons("TimerCallback").contains("whose own context is unknown"), reasons("TimerCallback"))
        assertTrue(reasons("BlueprintEntry").contains("blueprint"), reasons("BlueprintEntry"))
        assertTrue(reasons("BeginPlay").contains("overrides a virtual function"), reasons("BeginPlay"))
        assertTrue(reasons("CalledFromAsyncLambda").contains("lambda"), reasons("CalledFromAsyncLambda"))
        // v0.4: the SetTimer lambda in a Server RPC runs on the server (timer of the calling world).
        assertEquals(true, inferred("CalledFromLambda")?.known)
        assertTrue(reasons("CalledFromUnknown").contains("whose own context is unknown"), reasons("CalledFromUnknown"))
        assertTrue(reasons("Deep5").contains("maximum call depth"), reasons("Deep5"))
        assertTrue(reasons("CycleA").contains("call cycle"), reasons("CycleA"))
        // ServerLogic_Implementation keeps its RPC rule (the BeginPlay call is an RPC boundary, not a direct call).
        assertEquals(null, project.inferred[FnKey("AMyActor", "ServerLogic_Implementation", 0)])
        assertTrue(project.graph.rpcBoundaryCalls >= 2)
    }

    @Test
    fun `name matched and virtual calls are flagged`() {
        val other = inferred("CalledOnOtherObject")!!
        assertTrue(other.known)
        assertEquals(CallKind.NAME_MATCH, other.callers.single().kind)
        assertTrue(other.notes.any { it.contains("matched by name") })
        val virt = inferred("ProjectVirtual")!!
        assertTrue(virt.known)
        assertTrue(virt.notes.any { it.contains("Virtual function") })
    }

    @Test
    fun `overloads are separated by argument count`() {
        assertEquals(1, inferred("Overloaded", 1)!!.callers.size)
        assertEquals(1, inferred("Overloaded", 2)!!.callers.size)
        assertEquals("Client", inferred("Overloaded", 2)!!.callers.single().contextLabel)
        // WithDefault(1) matches the two-parameter definition through the default argument in the header.
        assertTrue(inferred("WithDefault", 2)!!.known)
        assertFalse(inferred("WithDefault", 2)!!.callers.isEmpty())
    }
}
