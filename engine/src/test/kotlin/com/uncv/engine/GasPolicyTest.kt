package com.uncv.engine

import com.uncv.engine.analysis.ActivationKind
import com.uncv.engine.analysis.FnKey
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.NetExecutionPolicy
import com.uncv.engine.analysis.PolicyResolution
import com.uncv.engine.analysis.ProjectAnalyzer
import com.uncv.engine.analysis.RegionLayout
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.Region
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * GAS NetExecutionPolicy / activation analysis over a multi-file project. Expected values follow UE 5.8 source
 * (see docs/ARCHITECTURE.md §9), not assumptions about a particular game.
 */
class GasPolicyTest {

    private val header = """
        UCLASS()
        class UGA_LocalOnly : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            UGA_LocalOnly();
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
        };

        UCLASS()
        class UGA_Predicted : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            UGA_Predicted();
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
            void FireWeapon();
            void ApplyDamage();
        };

        UCLASS()
        class UGA_ServerOnly : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            UGA_ServerOnly();
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
        };

        UCLASS()
        class UGA_ServerInitiated : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            UGA_ServerInitiated() { NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerInitiated; }
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
        };

        UCLASS()
        class UGA_Default : public UGameplayAbility { GENERATED_BODY() };

        UCLASS()
        class UGA_ChildOfServerOnly : public UGA_ServerOnly { GENERATED_BODY() };

        UCLASS(Abstract, Blueprintable)
        class UGA_AbstractBase : public UGameplayAbility { GENERATED_BODY() public: UGA_AbstractBase(); };

        UCLASS()
        class UGA_Conditional : public UGameplayAbility { GENERATED_BODY() public: UGA_Conditional(); };

        UCLASS()
        class UGA_Runtime : public UGameplayAbility { GENERATED_BODY() public: void SwitchToServer(); };

        UCLASS()
        class UGA_MontageChild : public UGameplayAbility_Montage { GENERATED_BODY() };

        UCLASS()
        class AMyCharacter : public ACharacter
        {
            GENERATED_BODY()
        public:
            UFUNCTION(Server, Reliable) void ServerActivate();
            void OnFirePressed();
        };
    """.trimIndent()

    private val abilitiesCpp = """
        #include "Abilities.h"

        UGA_LocalOnly::UGA_LocalOnly()
        {
            NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::LocalOnly;
        }

        void UGA_LocalOnly::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            LocalWork(); //@Unknown
            if (HasAuthority(&ActivationInfo))
            {
                HostOrAiOnServer(); //@Server:MEDIUM
            }
            else
            {
                OwningClient(); //@Client:HIGH
            }
        }

        UGA_Predicted::UGA_Predicted()
        {
            InstancingPolicy = EGameplayAbilityInstancingPolicy::InstancedPerActor;
            NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::LocalPredicted;
        }

        void UGA_Predicted::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            FireWeapon(); //@Both:MEDIUM
            if (HasAuthority(&ActivationInfo))
            {
                ApplyDamage(); //@Server:MEDIUM
            }
            else
            {
                PlayPredictedFx(); //@Client:HIGH
            }
            if (ActivationInfo.GetActivationPredictionKey().IsValidKey())
            {
                PredictionKeyIsNotASide(); //@Both:MEDIUM
            }
        }

        void UGA_Predicted::FireWeapon()
        {
            Shoot(); //@Both:LOW
        }

        void UGA_Predicted::ApplyDamage()
        {
            Damage(); //@Server:LOW
        }

        UGA_ServerOnly::UGA_ServerOnly()
        {
            NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerOnly;
        }

        void UGA_ServerOnly::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            ServerBody(); //@Server:MEDIUM
            if (!HasAuthority(&ActivationInfo))
            {
                NeverForServerOnly(); //@Unknown
            }
            if (GetAvatarActorFromActorInfo()->HasAuthority())
            {
                AvatarAuthority(); //@Server:MEDIUM
            }
        }

        void UGA_ServerInitiated::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            BothInstances(); //@Both:MEDIUM
            if (HasAuthority(&ActivationInfo))
            {
                ServerInstance(); //@Server:MEDIUM
            }
            else
            {
                ConfirmedClientInstance(); //@Client:HIGH
            }
            if (!GetAvatarActorFromActorInfo()->HasAuthority())
            {
                AvatarIsProxy(); //@Client:HIGH
            }
        }

        void UGA_Default::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            DefaultPolicy(); //@Both:LOW
        }

        void UGA_ChildOfServerOnly::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            Super::ActivateAbility(Handle, ActorInfo, ActivationInfo, TriggerEventData); //@Server:MEDIUM
        }

        UGA_AbstractBase::UGA_AbstractBase()
        {
            NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerOnly;
        }

        void UGA_AbstractBase::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            AbstractBody(); //@Server:LOW
        }

        UGA_Conditional::UGA_Conditional()
        {
            if (bUseServer)
            {
                NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerOnly;
            }
        }

        void UGA_Conditional::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            ConditionalPolicy(); //@Unknown
        }

        void UGA_Runtime::SwitchToServer()
        {
            NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerOnly;
        }

        void UGA_Runtime::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            RuntimePolicy(); //@Unknown
        }

        void UGA_MontageChild::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            EngineServerInitiated(); //@Both:MEDIUM
        }
    """.trimIndent()

    private val characterCpp = """
        #include "Abilities.h"

        void AMyCharacter::OnFirePressed()
        {
            if (IsLocallyControlled() && !HasAuthority())
            {
                AbilitySystem->TryActivateAbilityByClass(UGA_ServerOnly::StaticClass());
            }
            if (HasAuthority())
            {
                AbilitySystem->TryActivateAbilityByClass(UGA_Predicted::StaticClass());
            }
            ServerActivate();
            UAbilitySystemBlueprintLibrary::SendGameplayEventToActor(this, EventTag, Payload);
            AbilitySystem->TryActivateAbility(SavedHandle);
        }

        void AMyCharacter::ServerActivate_Implementation()
        {
            AbilitySystem->TryActivateAbilityByClass(UGA_ServerInitiated::StaticClass());
        }
    """.trimIndent()

    private val files = mapOf(
        "Game/Public/Abilities.h" to header,
        "Game/Private/Abilities.cpp" to abilitiesCpp,
        "Game/Private/MyCharacter.cpp" to characterCpp,
    )

    private val project = ProjectAnalyzer(files)
    private val marker = Regex("""//@(\w+)(?::(\w+))?\s*$""")

    private fun segments(path: String) = RegionLayout.flatten(project.regions(path), LineIndex(files.getValue(path)))

    private fun regionAt(path: String, text: String): Region {
        val code = files.getValue(path)
        val line = code.lines().indexOfFirst { it.contains(text) }
        return segments(path).first { line in it.startLine..it.endLine }.region
    }

    private fun check(path: String) {
        val code = files.getValue(path)
        val segs = segments(path)
        val failures = ArrayList<String>()
        code.lines().forEachIndexed { i, l ->
            val m = marker.find(l) ?: return@forEachIndexed
            val seg = segs.firstOrNull { i in it.startLine..it.endLine }
            val actual = seg?.region?.context?.label ?: "None"
            val conf = seg?.region?.confidence?.name
            val expConf = m.groupValues[2].ifEmpty { null }
            if (!actual.equals(m.groupValues[1], true) || (expConf != null && expConf != conf)) {
                failures += "$path:${i + 1}: expected ${m.groupValues[1]}${expConf?.let { ":$it" } ?: ""} but was $actual:$conf (${seg?.region?.title})  | ${l.trim()}"
            }
        }
        if (failures.isNotEmpty()) fail(failures.joinToString("\n"))
    }

    @Test
    fun `policies, defaults and activation paths`() = check("Game/Private/Abilities.cpp")

    @Test
    fun `policy resolution across header and cpp`() {
        val p = project.gas.policies
        assertEquals(PolicyResolution.Explicit(NetExecutionPolicy.LocalOnly, "UGA_LocalOnly", (p.resolve("UGA_LocalOnly") as PolicyResolution.Explicit).fact), p.resolve("UGA_LocalOnly"))
        assertEquals(NetExecutionPolicy.ServerInitiated, (p.resolve("UGA_ServerInitiated") as PolicyResolution.Explicit).policy) // inline header ctor
        assertEquals("UGA_ServerOnly", (p.resolve("UGA_ChildOfServerOnly") as PolicyResolution.Explicit).sourceClass)
        assertEquals(PolicyResolution.Default(NetExecutionPolicy.LocalPredicted), p.resolve("UGA_Default"))
        assertEquals("UGameplayAbility_Montage", (p.resolve("UGA_MontageChild") as PolicyResolution.Explicit).sourceClass)
        assertTrue((p.resolve("UGA_Conditional") as PolicyResolution.Unresolved).reasons.single().contains("conditionally"))
        assertTrue((p.resolve("UGA_Runtime") as PolicyResolution.Unresolved).reasons.single().contains("change at runtime"))
        assertEquals(PolicyResolution.NotAbility, p.resolve("AMyCharacter"))
    }

    @Test
    fun `tooltip facts for a LocalPredicted ability`() {
        val path = "Game/Private/Abilities.cpp"
        val fn = regionAt(path, "FireWeapon(); //@Both")
        assertEquals("LocalPredicted", fn.gasPolicy)
        assertEquals("{Authority, Predicting, Confirmed, Rejected}", fn.activationModes)
        assertTrue(fn.title.startsWith("Both — LocalPredicted Ability"), fn.title)
        val policyEvidence = fn.evidence.filter { it.kind == EvidenceKind.GAS_POLICY && it.location != null }
        assertEquals(listOf("Abilities.cpp:24" to 23), policyEvidence.map { it.location to it.targetLine })
        assertTrue(fn.evidence.any { it.kind == EvidenceKind.UNDETERMINED && it.text.contains("Blueprint subclass can override") })

        val auth = regionAt(path, "ApplyDamage(); //@Server")
        assertTrue(auth.title.startsWith("Server — GAS activation authority branch"), auth.title)
        assertEquals("{Authority}", auth.activationModes)
        val predicted = regionAt(path, "PlayPredictedFx();")
        assertTrue(predicted.title.startsWith("Client — Predicted activation path"), predicted.title)
        assertEquals("{Predicting, Confirmed, Rejected}", predicted.activationModes)
        // Prediction keys are not treated as a side indicator.
        assertEquals(fn.title, regionAt(path, "PredictionKeyIsNotASide();").title)
    }

    @Test
    fun `actor authority and GAS activation authority stay distinct`() {
        val path = "Game/Private/Abilities.cpp"
        val gasFalse = regionAt(path, "ConfirmedClientInstance();")
        val actorFalse = regionAt(path, "AvatarIsProxy();")
        assertTrue(gasFalse.title.startsWith("Client — Client confirmed activation"), gasFalse.title)
        assertEquals("{Confirmed, Rejected}", gasFalse.activationModes)
        // The actor check says nothing about the activation mode.
        assertEquals("{Authority, Confirmed, Rejected}", actorFalse.activationModes)
        val never = regionAt(path, "NeverForServerOnly();")
        assertTrue(never.evidence.any { it.text.contains("contradict the ActivationModes allowed by NetExecutionPolicy ServerOnly") }, never.evidence.toString())
    }

    @Test
    fun `activation requests are classified and linked`() {
        val req = project.gas.requests
        val serverOnly = req.single { it.targetClass == "UGA_ServerOnly" }
        assertEquals(ActivationKind.DIRECT, serverOnly.kind)
        assertEquals("Client", serverOnly.callerContext)
        val predicted = req.single { it.targetClass == "UGA_Predicted" }
        assertTrue(predicted.callerContext.startsWith("Server"), predicted.callerContext)
        val viaRpc = req.single { it.targetClass == "UGA_ServerInitiated" }
        assertEquals(ActivationKind.VIA_RPC, viaRpc.kind)
        assertEquals("Server", viaRpc.callerContext)
        assertEquals(ActivationKind.EVENT, req.single { it.api == "SendGameplayEventToActor" }.kind)
        assertEquals(2, project.gas.unlinkedRequests) // event + by-handle request

        val path = "Game/Private/Abilities.cpp"
        val so = regionAt(path, "ServerBody();").evidence.filter { it.kind == EvidenceKind.ACTIVATION }
        assertTrue(so.any { it.text.contains("Forwarded to the server") && it.location == "MyCharacter.cpp:7" }, so.toString())
        val lp = regionAt(path, "FireWeapon(); //@Both").evidence.filter { it.kind == EvidenceKind.ACTIVATION }
        assertTrue(lp.any { it.text.contains("ClientTryActivateAbility") }, lp.toString())
        // Inherited ActivateAbility: requests for a subclass are listed on the base implementation.
        val child = regionAt(path, "Super::ActivateAbility(Handle")
        assertTrue(child.evidence.any { it.kind == EvidenceKind.GAS_POLICY && it.text.contains("UGA_ServerOnly constructor") })
    }

    @Test
    fun `activation is a boundary in the call graph`() {
        // OnFirePressed's context does not flow into any ActivateAbility through name matching.
        for ((key, entry) in project.inferred) {
            if (key.name == "ActivateAbility") assertTrue(entry.callers.none { it.caller.name == "OnFirePressed" }, "$key")
        }
        // ActivateAbility with a policy is a rule (fixed), not an inferred function.
        assertEquals(null, project.inferred[FnKey("UGA_Predicted", "ActivateAbility", 4)])
        // Helpers inside the ability inherit context from their call sites in ActivateAbility.
        assertTrue(project.inferred.getValue(FnKey("UGA_Predicted", "ApplyDamage", 0)).known)
    }
}
