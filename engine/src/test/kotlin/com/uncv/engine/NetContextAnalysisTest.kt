package com.uncv.engine

import com.uncv.engine.analysis.FileAnalyzer
import com.uncv.engine.analysis.HeaderIndex
import com.uncv.engine.analysis.HeaderSummary
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.RegionLayout
import com.uncv.engine.model.Region
import com.uncv.engine.parse.CppStructureParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Fixture-driven tests. A line ending with `//@Server`, `//@Client:HIGH`, `//@Unknown`... asserts the context (and
 * optionally the confidence) of the innermost region covering that line. `//@None` asserts that no region covers it.
 */
class NetContextAnalysisTest {

    private val header = """
        #pragma once
        #include "CoreMinimal.h"
        #include "GameFramework/Actor.h"
        #include "MyActor.generated.h"

        DECLARE_DYNAMIC_MULTICAST_DELEGATE(FOnSomething)

        UCLASS()
        class MYGAME_API AMyActor : public AActor
        {
            GENERATED_BODY()
        public:
            AMyActor();

            UFUNCTION(Server, Reliable, WithValidation)
            void ServerFire(const FVector& Dir);

            UFUNCTION(Client, Reliable)
            void ClientNotify(int32 Code);

            UFUNCTION(NetMulticast, Unreliable)
            void MulticastPlayFx();

            UFUNCTION(BlueprintCallable, Category = "Net|Common")
            void Common();

            UFUNCTION(Server = "ServerCustomImpl", Reliable)
            void ServerCustom();

            UFUNCTION(BlueprintNativeEvent)
            void NativeEvent();

            UFUNCTION(Server, Unreliable, meta = (DisplayName = "Move"))
            virtual void ServerMove(FVector Location) PURE_VIRTUAL(AMyActor::ServerMove, );

        protected:
            UPROPERTY(ReplicatedUsing = OnRep_Health, BlueprintReadOnly, meta = (ClampMin = "0"))
            float Health = 100.f;

            UFUNCTION()
            void OnRep_Health();

            void InlineHelper() { if (HasAuthority()) { Foo(); } }
        };

        UCLASS()
        class ADerivedActor final : public AMyActor
        {
            GENERATED_BODY()
            virtual void ServerFire_Implementation(const FVector& Dir) override;
        };

        UCLASS()
        class AMyGameMode : public AGameModeBase { GENERATED_BODY() };

        UCLASS()
        class AMyGameModeChild : public AMyGameMode { GENERATED_BODY() };

        UCLASS()
        class UMyAbility : public UGameplayAbility { GENERATED_BODY() };

        UCLASS()
        class UMyDerivedAbility : public UMyAbility { GENERATED_BODY() };
    """.trimIndent()

    private fun analyze(cpp: String): Pair<List<Region>, LineIndex> {
        val index = HeaderIndex(listOf(HeaderSummary.from("MyActor.h", header, CppStructureParser.parse(header))))
        return FileAnalyzer.analyze(cpp, index) to LineIndex(cpp)
    }

    private val marker = Regex("""//@(\w+)(?::(\w+))?\s*$""")

    private fun check(cpp: String) {
        val code = cpp.trimIndent()
        val (regions, lines) = analyze(code)
        val segments = RegionLayout.flatten(regions, lines)
        val failures = ArrayList<String>()
        var checked = 0
        code.lines().forEachIndexed { i, l ->
            val m = marker.find(l) ?: return@forEachIndexed
            checked++
            val expected = m.groupValues[1]
            val expectedConf = m.groupValues[2].ifEmpty { null }
            val seg = segments.firstOrNull { i in it.startLine..it.endLine }
            val actual = seg?.region?.context?.label ?: "None"
            val actualConf = seg?.region?.confidence?.name
            if (!actual.equals(expected, ignoreCase = true) || (expectedConf != null && expectedConf != actualConf)) {
                failures += "line ${i + 1}: expected $expected${expectedConf?.let { ":$it" } ?: ""} but was $actual:$actualConf " +
                    "(${seg?.region?.title} ${seg?.region?.worlds})  | ${l.trim()}"
            }
        }
        assertTrue(checked > 0, "fixture has no markers")
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun `header declarations are indexed`() {
        val s = HeaderSummary.from("MyActor.h", header, CppStructureParser.parse(header))
        assertEquals(
            setOf("ServerFire:SERVER", "ClientNotify:CLIENT", "MulticastPlayFx:MULTICAST", "ServerCustom:SERVER", "ServerMove:SERVER"),
            s.rpcs.map { "${it.functionName}:${it.kind}" }.toSet(),
        )
        assertTrue(s.rpcs.all { it.className == "AMyActor" })
        assertEquals(listOf("OnRep_Health"), s.repNotifies.map { it.functionName })
        assertEquals(listOf("AActor"), s.classBases["AMyActor"])
        assertEquals(listOf("AMyActor"), s.classBases["ADerivedActor"])
        assertEquals("MyActor.h:16", s.rpcs.first { it.functionName == "ServerFire" }.location)
    }

    @Test
    fun `server RPC implementation and validation`() = check(
        """
        void AMyActor::ServerFire_Implementation(const FVector& Dir)
        {
            SpawnProjectile(Dir); //@Server:HIGH
        }

        bool AMyActor::ServerFire_Validate(const FVector& Dir)
        {
            return !Dir.IsNearlyZero(); //@Server:HIGH
        }
        """,
    )

    @Test
    fun `client RPC is client with medium confidence`() = check(
        """
        void AMyActor::ClientNotify_Implementation(int32 Code)
        {
            ShowMessage(Code); //@Client:MEDIUM
            if (!HasAuthority())
            {
                OnlyOnRemoteClient(); //@Client:HIGH
            }
            if (HasAuthority())
            {
                ListenHostOrUnowned(); //@Unknown
            }
        }
        """,
    )

    @Test
    fun `multicast is both and splits by authority`() = check(
        """
        void AMyActor::MulticastPlayFx_Implementation()
        {
            PlaySound(); //@Both:MEDIUM
            if (HasAuthority())
            {
                ServerSide(); //@Server:MEDIUM
            }
            else
            {
                RemoteClients(); //@Client:HIGH
            }
        }
        """,
    )

    @Test
    fun `authority branches in a plain function`() = check(
        """
        void AMyActor::Common()
        {
            Prepare(); //@Unknown
            if (HasAuthority())
            {
                DoServerLogic(); //@Server:MEDIUM
            }
            else
            {
                DoOtherLogic(); //@Client:HIGH
            }
            After(); //@Unknown
            if (HasAuthority() == false)
            {
                Proxy(); //@Client:HIGH
            }
            if (GetOwner()->HasAuthority() && GetLocalRole() == ROLE_AutonomousProxy)
            {
                Contradiction(); //@Unknown
            }
        }
        """,
    )

    @Test
    fun `net mode and role conditions`() = check(
        """
        void AMyActor::Tick(float DeltaTime)
        {
            if (GetNetMode() == NM_DedicatedServer)
            {
                DedicatedOnly(); //@Server:HIGH
            }
            if (GetNetMode() != NM_DedicatedServer)
            {
                Cosmetics(); //@Both:HIGH
            }
            if (GetWorld()->GetNetMode() < NM_Client)
            {
                ServerOrStandalone(); //@Server:HIGH
            }
            if (IsNetMode(NM_Client))
            {
                ClientOnly(); //@Client:HIGH
            }
            if (NM_Client == GetNetMode())
            {
                ClientToo(); //@Client:HIGH
            }
            if (GetLocalRole() == ROLE_SimulatedProxy)
            {
                Simulated(); //@Client:HIGH
            }
            if (GetLocalRole() < ROLE_Authority)
            {
                AnyProxy(); //@Client:HIGH
            }
            if (GetRemoteRole() == ROLE_Authority)
            {
                RemoteIsServer(); //@Client:HIGH
            }
            if (UKismetSystemLibrary::IsServer(this))
            {
                KismetServer(); //@Server:HIGH
            }
            if (IsServer())
            {
                ProjectHelperIsNotGuessed(); //@Unknown
            }
        }
        """,
    )

    @Test
    fun `nested conditions and else-if chains`() = check(
        """
        void AMyActor::Nested()
        {
            if (GetLocalRole() == ROLE_Authority)
            {
                Auth(); //@Server:MEDIUM
                if (GetNetMode() == NM_ListenServer)
                {
                    ListenHost(); //@Server:HIGH
                }
                if (GetNetMode() == NM_Client)
                {
                    ClientOwnedActor(); //@Client:HIGH
                }
            }

            if (GetNetMode() == NM_DedicatedServer)
            {
                A(); //@Server:HIGH
            }
            else if (GetNetMode() == NM_Client)
            {
                B(); //@Client:HIGH
            }
            else
            {
                C(); //@Server:HIGH
            }
        }
        """,
    )

    @Test
    fun `early return guards`() = check(
        """
        void AMyActor::Guarded()
        {
            if (!HasAuthority())
            {
                return;
            }
            ServerWork(); //@Server:MEDIUM
        }

        void AMyActor::Guarded2()
        {
            Before(); //@Unknown
            if (GetLocalRole() < ROLE_Authority) return;
            ServerWork(); //@Server:MEDIUM
        }

        void AMyActor::Guarded3()
        {
            if (GetNetMode() == NM_DedicatedServer) { return; }
            Cosmetic(); //@Both:HIGH
        }

        void AMyActor::GuardInLoop()
        {
            for (AActor* A : Actors)
            {
                if (!HasAuthority()) continue;
                Touch(A); //@Server:MEDIUM
            }
            AfterLoop(); //@Unknown
        }

        void AMyActor::OtherActorChecks(AActor* Other)
        {
            for (AActor* A : Actors)
            {
                // Another actor having authority does not tell where *we* run (client-local actors have authority).
                if (!A->HasAuthority()) continue;
                Touch(A); //@Unknown
            }
            if (!Other->HasAuthority())
            {
                OtherIsProxySoThisIsAClient(); //@Client:HIGH
            }
            if (Other->GetLocalRole() == ROLE_Authority)
            {
                NoInformation(); //@Unknown
            }
            if (GetOwner()->HasAuthority())
            {
                ComponentOwnerAuthority(); //@Server:MEDIUM
            }
        }

        void AMyActor::IfElseBothReturn()
        {
            if (HasAuthority()) { return; } else { return; }
        }
        """,
    )

    @Test
    fun `switch labels reset guards`() = check(
        """
        void AMyActor::Switchy(int32 Mode)
        {
            switch (Mode)
            {
            case 0:
                if (!HasAuthority()) break;
                Authoritative(); //@Server:MEDIUM
                break;
            case 1:
                ReachedWithoutGuard(); //@Unknown
                break;
            }
        }
        """,
    )

    @Test
    fun `lambdas reset to unknown`() = check(
        """
        void AMyActor::ServerFire_Implementation(const FVector& Dir)
        {
            Before(); //@Server:HIGH
            GetWorldTimerManager().SetTimer(Handle, [this]()
            {
                Later(); //@Unknown
                if (HasAuthority())
                {
                    LaterOnAuthority(); //@Server:MEDIUM
                }
            }, 1.f, false);
            AfterTimer(); //@Server:HIGH
        }
        """,
    )

    @Test
    fun `contradiction inside server RPC`() = check(
        """
        void AMyActor::ServerFire_Implementation(const FVector& Dir)
        {
            if (!HasAuthority())
            {
                NeverHere(); //@Unknown
            }
            if (HasAuthority())
            {
                StillServer(); //@Server:HIGH
            }
        }
        """,
    )

    @Test
    fun `rep notify, game mode and inherited RPC`() = check(
        """
        void AMyActor::OnRep_Health()
        {
            UpdateHealthBar(); //@Client:MEDIUM
        }

        void AMyGameMode::PostLogin(APlayerController* NewPlayer)
        {
            Super::PostLogin(NewPlayer); //@Server:MEDIUM
        }

        void AMyGameModeChild::StartMatch()
        {
            Go(); //@Server:MEDIUM
        }

        void ADerivedActor::ServerFire_Implementation(const FVector& Dir)
        {
            Super::ServerFire_Implementation(Dir); //@Server:HIGH
        }

        void UUnrelated::ServerFire_Implementation(const FVector& Dir)
        {
            NameOnlyMatch(); //@Server:MEDIUM
        }

        void AMyActor::ServerCustomImpl()
        {
            CustomImplementationName(); //@Server:HIGH
        }

        void AMyActor::NativeEvent_Implementation()
        {
            BlueprintNativeEventIsNotAnRpc(); //@Unknown
        }
        """,
    )

    @Test
    fun `aliases and unrecognized conditions`() = check(
        """
        void AMyActor::Aliases()
        {
            const bool bIsServer = HasAuthority();
            if (bIsServer)
            {
                Aliased(); //@Server:MEDIUM
            }
            const ENetMode NetMode = GetNetMode();
            if (NetMode == NM_Client)
            {
                AliasedMode(); //@Client:HIGH
            }
            bool bMutable = HasAuthority();
            bMutable = false;
            if (bMutable)
            {
                NotTrusted(); //@Unknown
            }
            if (IsLocallyControlled())
            {
                LocalControlIsNotARole(); //@Unknown
            }
            if (IsLocallyControlled() && !HasAuthority())
            {
                OwningClient(); //@Client:HIGH
            }
            if (HasAuthority() || IsLocallyControlled())
            {
                Mixed(); //@Unknown
            }
        }
        """,
    )

    @Test
    fun `robust against literals, comments and preprocessor branches`() = check(
        """
        #include "MyActor.h"

        static const TCHAR* Braces = TEXT("{ if (HasAuthority()) { } ");
        /* { unbalanced in comment */
        // } also here

        AMyActor::AMyActor()
            : Super()
            , Value{0}
        {
            bReplicates = true; //@Unknown
        }

        #if WITH_EDITOR
        void AMyActor::EditorThing()
        {
        #else
        void AMyActor::EditorThing() const
        {
        #endif
            if (HasAuthority())
            {
                X(); //@Server
            }
        }

        #if 0
        void Dead() { {
        #endif

        namespace Detail
        {
            template<typename T>
            void Helper(T* Obj)
            {
                if (Obj->GetNetMode() == NM_Client)
                {
                    ClientSide(); //@Client:HIGH
                }
            }
        }

        void FreeFunction()
        {
            const char* Raw = R"x( } ) { )x";
            if (IsRunningDedicatedServer())
            {
                Dedicated(); //@Server:HIGH
            }
            else
            {
                PieMayStillBeServer(); //@Unknown
            }
        }
        """,
    )

    @Test
    fun `local predicted gameplay ability is not collapsed`() = check(
        """
        void UMyAbility::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            CommitAbility(Handle, ActorInfo, ActivationInfo); //@Unknown
            if (HasAuthority(&ActivationInfo))
            {
                SpawnProjectile(); //@Server:MEDIUM
            }
            else
            {
                PredictedCosmetics(); //@Client:HIGH
            }
        }
        """,
    )

    @Test
    fun `GAS activation authority is a separate rule`() = check(
        """
        void UMyAbility::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            if (HasAuthority(&ActivationInfo))
            {
                ServerSideOfActivation(); //@Server:MEDIUM
            }
            else
            {
                PredictingOrConfirmedClient(); //@Client:HIGH
            }
            if (K2_HasAuthority())
            {
                BlueprintStyle(); //@Server:MEDIUM
            }
            if (IsPredictingClient())
            {
                Predicting(); //@Client:HIGH
            }
            if (IsForRemoteClient())
            {
                ServerForRemotePlayer(); //@Server:MEDIUM
            }
            if (!HasAuthorityOrPredictionKey(ActorInfo, &ActivationInfo))
            {
                ClientWithoutPrediction(); //@Client:HIGH
            }
            if (HasAuthorityOrPredictionKey(ActorInfo, &ActivationInfo))
            {
                ServerOrPredictingClient(); //@Unknown
            }
            if (GetCurrentActivationInfo().ActivationMode == EGameplayAbilityActivationMode::Predicting)
            {
                PredictingMode(); //@Client:HIGH
            }
            if (CurrentActivationInfo.ActivationMode != EGameplayAbilityActivationMode::Authority)
            {
                NotAuthorityMode(); //@Client:HIGH
            }
        }

        void UMyDerivedAbility::Helper(const FGameplayAbilityActivationInfo* Info)
        {
            if (HasAuthority(Info))
            {
                DerivedAbilityContext(); //@Server:MEDIUM
            }
        }

        void AMyActor::NotAnAbility(int32 SomeArg)
        {
            if (HasAuthority(SomeArg))
            {
                UnknownOverloadIsNotGuessed(); //@Unknown
            }
            if (Ability->HasAuthority(&ActivationInfo))
            {
                OtherAbilityAuthorityTellsNothing(); //@Unknown
            }
            if (!Ability->HasAuthority(&ActivationInfo))
            {
                OtherAbilityNotAuthorityMeansClient(); //@Client:HIGH
            }
        }
        """,
    )

    @Test
    fun `GAS and actor authority carry different explanations`() {
        val code = """
            void UMyAbility::ActivateAbility(const FGameplayAbilityActivationInfo ActivationInfo)
            {
                if (HasAuthority(&ActivationInfo))
                {
                    Gas();
                }
                if (GetAvatarActorFromActorInfo()->HasAuthority())
                {
                    Actor();
                }
                if (GetNetMode() == NM_Client)
                {
                    NetMode();
                }
            }
        """.trimIndent()
        val (regions, lines) = analyze(code)
        fun at(marker: String) = RegionLayout.flatten(regions, lines).first { code.lines()[it.startLine].contains(marker) }.region
        val gas = at("Gas();")
        val texts = gas.evidence.map { it.text }
        assertTrue(texts.any { it.startsWith("GAS ActivationMode == Authority") }, texts.toString())
        assertTrue(texts.none { it.startsWith("Actor authority") }, texts.toString())
        assertTrue(gas.typicalWorlds.contains("Client(Authority)").not(), gas.typicalWorlds)
        assertTrue(gas.worlds.contains("Client(Authority)"), gas.worlds)
        assertTrue(gas.authorityConditional)
        assertTrue(gas.confidenceReason.contains("GAS activation authority"), gas.confidenceReason)

        val actor = at("Actor();")
        val actorTexts = actor.evidence.map { it.text }
        assertTrue(actorTexts.any { it.startsWith("Actor authority") }, actorTexts.toString())
        assertTrue(actorTexts.none { it.startsWith("GAS ActivationMode") }, actorTexts.toString())

        val netMode = at("NetMode();")
        assertEquals(false, netMode.authorityConditional)
        assertEquals(com.uncv.engine.model.Confidence.HIGH, netMode.confidence)
    }

    @Test
    fun `inline header definitions use the enclosing class`() {
        val parsed = CppStructureParser.parse(header)
        val inline = parsed.functions.single { it.name == "InlineHelper" }
        assertEquals("AMyActor", inline.ownerClass)
    }

    @Test
    fun `macro without semicolon does not swallow the next statement`() = check(
        """
        void AMyActor::Macros()
        {
            SCOPE_CYCLE_COUNTER(STAT_Foo)
            if (GetNetMode() == NM_Client)
            {
                AfterMacro(); //@Client:HIGH
            }
        }
        """,
    )
}
