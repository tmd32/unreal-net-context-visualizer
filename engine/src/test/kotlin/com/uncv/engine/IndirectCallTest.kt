package com.uncv.engine

import com.uncv.engine.analysis.CallKind
import com.uncv.engine.analysis.FnKey
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.ProjectAnalyzer
import com.uncv.engine.analysis.RegionLayout
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * AbilityTask, delegate, timer and lambda callbacks (v0.4). The callback context comes from the invocation site
 * (ReadyForActivation of the task, Broadcast / Execute, SetTimer) — never from the binding site. Markers as in
 * NetContextAnalysisTest: `//@Server:LOW` = innermost region on that line.
 */
class IndirectCallTest {

    private val abilityHeader = """
        UCLASS()
        class UGA_Predicted : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
            UFUNCTION() void OnEvent(FGameplayEventData Payload);
            UFUNCTION() void OnMontageDone();
            UFUNCTION() void OnServerEvent(FGameplayEventData Payload);
            UFUNCTION() void OnTargetData(const FGameplayAbilityTargetDataHandle& Data);
            UFUNCTION() void OnNeverActivated();
            UFUNCTION() void OnUnknownDelegate();
            UFUNCTION() void OnAttribute();
            UPROPERTY() TObjectPtr<UAbilityTask_WaitDelay> DelayTask;
            UFUNCTION() void OnDelay();
        };

        UCLASS()
        class UGA_ServerOnly : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            UGA_ServerOnly();
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
            UFUNCTION() void OnPressed(float TimeWaited);
        };
    """.trimIndent()

    private val abilityCpp = """
        #include "Abilities.h"

        UGA_ServerOnly::UGA_ServerOnly()
        {
            NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerOnly;
        }

        void UGA_Predicted::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            UAbilityTask_WaitGameplayEvent* WaitEventTask = UAbilityTask_WaitGameplayEvent::WaitGameplayEvent(this, EventTag, nullptr, false, true);
            if (WaitEventTask)
            {
                WaitEventTask->EventReceived.AddDynamic(this, &UGA_Predicted::OnEvent);
                WaitEventTask->ReadyForActivation();
            }
            auto* Montage = UAbilityTask_PlayMontageAndWait::CreatePlayMontageAndWaitProxy(this, NAME_None, MontageToPlay);
            Montage->OnCompleted.AddDynamic(this, &UGA_Predicted::OnMontageDone);
            Montage->OnInterrupted.AddDynamic(this, &UGA_Predicted::OnMontageDone);
            Montage->OnCancelled.AddDynamic(this, &UGA_Predicted::OnMontageDone);
            Montage->ReadyForActivation();
            if (HasAuthority(&ActivationInfo))
            {
                UAbilityTask_WaitGameplayEvent* ServerTask = UAbilityTask_WaitGameplayEvent::WaitGameplayEvent(this, OtherTag);
                ServerTask->EventReceived.AddDynamic(this, &UGA_Predicted::OnServerEvent);
                ServerTask->ReadyForActivation();
            }
            UAbilityTask_WaitTargetData* Targeting = UAbilityTask_WaitTargetData::WaitTargetDataUsingActor(this, NAME_None, EGameplayTargetingConfirmation::Instant, TargetActor);
            Targeting->ValidData.AddDynamic(this, &UGA_Predicted::OnTargetData);
            Targeting->ReadyForActivation();
            UAbilityTask_WaitGameplayEvent* Unused = UAbilityTask_WaitGameplayEvent::WaitGameplayEvent(this, UnusedTag);
            Unused->EventReceived.AddDynamic(this, &UGA_Predicted::OnNeverActivated);
            Targeting->OnSomethingElse.AddDynamic(this, &UGA_Predicted::OnUnknownDelegate);
            UAbilityTask_WaitAttributeChange* AttrTask = UAbilityTask_WaitAttributeChange::WaitForAttributeChange(this, Attr, FGameplayTag(), FGameplayTag());
            AttrTask->OnChange.AddDynamic(this, &UGA_Predicted::OnAttribute);
            AttrTask->ReadyForActivation();
            DelayTask = UAbilityTask_WaitDelay::WaitDelay(this, 1.f);
            DelayTask->OnFinish.AddDynamic(this, &UGA_Predicted::OnDelay);
            DelayTask->ReadyForActivation();
        }

        void UGA_Predicted::OnEvent(FGameplayEventData Payload)
        {
            HandleEvent(); //@Both:LOW
        }

        void UGA_Predicted::OnMontageDone()
        {
            Finish(); //@Both:LOW
        }

        void UGA_Predicted::OnServerEvent(FGameplayEventData Payload)
        {
            ApplyDamage(); //@Server:LOW
        }

        void UGA_Predicted::OnTargetData(const FGameplayAbilityTargetDataHandle& Data)
        {
            UseTargets(); //@Both:LOW
        }

        void UGA_Predicted::OnNeverActivated()
        {
            Nothing(); //@Unknown
        }

        void UGA_Predicted::OnUnknownDelegate()
        {
            Nothing2(); //@Unknown
        }

        void UGA_Predicted::OnAttribute()
        {
            Nothing3(); //@Unknown
        }

        void UGA_Predicted::OnDelay()
        {
            Delayed(); //@Both:LOW
        }

        void UGA_ServerOnly::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            UAbilityTask_WaitInputPress* Press = UAbilityTask_WaitInputPress::WaitInputPress(this);
            Press->OnPress.AddDynamic(this, &UGA_ServerOnly::OnPressed);
            Press->ReadyForActivation();
        }

        void UGA_ServerOnly::OnPressed(float TimeWaited)
        {
            ServerReact(); //@Server:LOW
        }
    """.trimIndent()

    private val actorHeader = """
        DECLARE_DYNAMIC_MULTICAST_DELEGATE(FOnDied);
        DECLARE_MULTICAST_DELEGATE_OneParam(FOnHealthChanged, float);

        UCLASS()
        class UHealthComponent : public UActorComponent
        {
            GENERATED_BODY()
        public:
            UPROPERTY(BlueprintAssignable) FOnDied OnDied;
            FOnHealthChanged OnHealthChanged;
            UPROPERTY(BlueprintAssignable, BlueprintCallable) FOnDied OnBlueprintEvent;
            FOnDied OnNeverBroadcast;
            void ApplyDamage(float Amount);
            void ClientEffects();
        };

        UCLASS()
        class AMyCharacter : public ACharacter
        {
            GENERATED_BODY()
        public:
            UFUNCTION(Server, Reliable) void ServerHit();
            UFUNCTION(Client, Reliable) void ClientNotify();
            virtual void BeginPlay() override;
            void Setup();
            UFUNCTION() void HandleDied();
            void HandleHealth(float NewHealth);
            UFUNCTION() void HandleBlueprintEvent();
            UFUNCTION() void HandleNever();
            void OnServerTimer();
            void OnDelegateTimer();
            void OnLocalDelegate();
            void BothSides();
            UFUNCTION() void HandleUnknownReceiver();
            void FromParam(UHealthComponent* Comp);
            UFUNCTION() void HandleFromParam();
            UPROPERTY() TObjectPtr<UHealthComponent> Health;
        };
    """.trimIndent()

    private val actorCpp = """
        #include "MyCharacter.h"

        void UHealthComponent::ApplyDamage(float Amount)
        {
            if (!GetOwner()->HasAuthority()) return;
            OnHealthChanged.Broadcast(Amount);
            OnDied.Broadcast();
        }

        void AMyCharacter::Setup()
        {
            Health->OnDied.AddDynamic(this, &AMyCharacter::HandleDied);
            Health->OnHealthChanged.AddUObject(this, &AMyCharacter::HandleHealth);
            Health->OnBlueprintEvent.AddDynamic(this, &AMyCharacter::HandleBlueprintEvent);
            Health->OnNeverBroadcast.AddDynamic(this, &AMyCharacter::HandleNever);
            Health->OnHealthChanged.AddLambda([this](float NewHealth)
            {
                LambdaOnServer(); //@Server:LOW
            });
            GetHealthComponent()->OnDied.AddDynamic(this, &AMyCharacter::HandleUnknownReceiver);
        }

        void AMyCharacter::FromParam(UHealthComponent* Comp)
        {
            Comp->OnDied.AddDynamic(this, &AMyCharacter::HandleFromParam);
        }

        void AMyCharacter::HandleDied()
        {
            Ragdoll(); //@Server:LOW
        }

        void AMyCharacter::HandleHealth(float NewHealth)
        {
            UpdateUI(); //@Server:LOW
        }

        void AMyCharacter::HandleBlueprintEvent()
        {
            Bp(); //@Unknown
        }

        void AMyCharacter::HandleNever()
        {
            Never(); //@Unknown
        }

        void AMyCharacter::HandleUnknownReceiver()
        {
            Unk(); //@Unknown
        }

        void AMyCharacter::HandleFromParam()
        {
            ViaParam(); //@Server:LOW
        }

        void AMyCharacter::ServerHit_Implementation()
        {
            GetWorldTimerManager().SetTimer(TimerHandle, this, &AMyCharacter::OnServerTimer, 0.5f, false);
            FTimerDelegate Del = FTimerDelegate::CreateUObject(this, &AMyCharacter::OnDelegateTimer);
            GetWorldTimerManager().SetTimer(Other, Del, 1.f, false);
            GetWorldTimerManager().SetTimerForNextTick([this]()
            {
                NextTick(); //@Server:LOW
            });
            FSimpleDelegate Local;
            Local.BindUObject(this, &AMyCharacter::OnLocalDelegate);
            Local.ExecuteIfBound();
            BothSides();
        }

        void AMyCharacter::ClientNotify_Implementation()
        {
            BothSides();
        }

        void AMyCharacter::OnServerTimer()
        {
            TimerWork(); //@Server:LOW
        }

        void AMyCharacter::OnDelegateTimer()
        {
            DelegateTimerWork(); //@Server:LOW
        }

        void AMyCharacter::OnLocalDelegate()
        {
            LocalWork(); //@Server:LOW
        }
    """.trimIndent()

    private val files = mapOf(
        "Game/Public/Abilities.h" to abilityHeader,
        "Game/Private/Abilities.cpp" to abilityCpp,
        "Game/Public/MyCharacter.h" to actorHeader,
        "Game/Private/MyCharacter.cpp" to actorCpp,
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

    private fun inferred(owner: String, name: String, params: Int = 0) = project.inferred[FnKey(owner, name, params)]

    private fun reasons(owner: String, name: String, params: Int = 0) =
        inferred(owner, name, params)?.unknownReasons.orEmpty().joinToString(" | ")

    private fun regionOf(path: String, lineText: String): Region {
        val code = files.getValue(path)
        val line = code.lines().indexOfFirst { it.contains(lineText) }
        return RegionLayout.flatten(project.regions(path), LineIndex(code)).first { line in it.startLine..it.endLine }.region
    }

    @Test
    fun `AbilityTask callbacks follow the task's activation site`() = check("Game/Private/Abilities.cpp")

    @Test
    fun `delegate, timer and lambda callbacks follow their invocation site`() = check("Game/Private/MyCharacter.cpp")

    @Test
    fun `task callback evidence separates binding and activation`() {
        val r = regionOf("Game/Private/Abilities.cpp", "HandleEvent();")
        val indirect = r.evidence.filter { it.kind == EvidenceKind.INDIRECT }
        assertTrue(indirect.any { it.text.contains("AbilityTask callback") && it.text.contains("WaitEventTask->EventReceived") && it.text.contains("UAbilityTask_WaitGameplayEvent") }, indirect.joinToString("\n") { it.text })
        assertTrue(indirect.any { it.text.startsWith("Bound with AddDynamic (registration only") && it.location == "Abilities.cpp:13" }, indirect.joinToString("\n") { "${it.text} @ ${it.location}" })
        // The invocation evidence points at ReadyForActivation, not at the binding.
        assertTrue(indirect.any { it.text.contains("ReadyForActivation") && it.location == "Abilities.cpp:14" }, indirect.joinToString("\n") { "${it.text} @ ${it.location}" })
        assertTrue(r.evidence.any { it.kind == EvidenceKind.UNDETERMINED && it.text.contains("ShouldBroadcastAbilityTaskDelegates") })
        assertTrue(r.evidence.any { it.kind == EvidenceKind.CAVEAT && it.text.contains("ActivationMode can change") })
        val caller = inferred("UGA_Predicted", "OnEvent", 1)!!.callers.single()
        assertEquals(CallKind.ABILITY_TASK, caller.kind)
        assertEquals("verified", caller.via?.linkQuality)
    }

    @Test
    fun `several delegates of one task reach the same callback once per binding`() {
        val callers = inferred("UGA_Predicted", "OnMontageDone")!!.callers
        assertEquals(3, callers.size)
        assertTrue(callers.all { it.kind == CallKind.ABILITY_TASK })
        assertEquals(setOf("OnCompleted", "OnInterrupted", "OnCancelled"), callers.map { it.via!!.delegateText.substringAfter("->").substringBefore(" ") }.toSet())
    }

    @Test
    fun `task callbacks that cannot be placed stay unknown with a reason`() {
        assertTrue(reasons("UGA_Predicted", "OnNeverActivated", 0).contains("ReadyForActivation() call was not found"), reasons("UGA_Predicted", "OnNeverActivated"))
        assertTrue(reasons("UGA_Predicted", "OnUnknownDelegate").contains("not a verified delegate"), reasons("UGA_Predicted", "OnUnknownDelegate"))
        assertTrue(reasons("UGA_Predicted", "OnAttribute").contains("not in the verified AbilityTask catalog"), reasons("UGA_Predicted", "OnAttribute"))
    }

    @Test
    fun `delegate bindings without traceable broadcasts stay unknown`() {
        assertTrue(reasons("AMyCharacter", "HandleBlueprintEvent").contains("BlueprintCallable"), reasons("AMyCharacter", "HandleBlueprintEvent"))
        assertTrue(reasons("AMyCharacter", "HandleNever").contains("no Broadcast / Execute"), reasons("AMyCharacter", "HandleNever"))
        assertTrue(reasons("AMyCharacter", "HandleUnknownReceiver").contains("could not be identified"), reasons("AMyCharacter", "HandleUnknownReceiver"))
    }

    @Test
    fun `binding site context is not used as the callback context`() {
        // Setup() itself has no known context; the callbacks still get the broadcast context.
        assertFalse(inferred("AMyCharacter", "Setup")?.known ?: false)
        val died = inferred("AMyCharacter", "HandleDied")!!
        assertTrue(died.known)
        assertEquals(CallKind.DELEGATE, died.callers.single().kind)
        assertEquals(FnKey("UHealthComponent", "ApplyDamage", 1), died.callers.single().caller)
    }

    @Test
    fun `timer and local delegate callbacks`() {
        assertEquals(CallKind.TIMER, inferred("AMyCharacter", "OnServerTimer")!!.callers.single().kind)
        assertEquals(CallKind.TIMER, inferred("AMyCharacter", "OnDelegateTimer")!!.callers.single().kind)
        assertEquals(CallKind.DELEGATE, inferred("AMyCharacter", "OnLocalDelegate")!!.callers.single().kind)
        val both = regionOf("Game/Private/MyCharacter.cpp", "void AMyCharacter::ClientNotify_Implementation")
        assertEquals(NetContext.CLIENT, both.context)
        val stats = project.graph.bindingStats
        assertTrue((stats["timer"] ?: 0) >= 3, stats.toString())
        assertTrue((stats["AbilityTask"] ?: 0) >= 6, stats.toString())
    }
}
