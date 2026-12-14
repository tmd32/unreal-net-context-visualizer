package com.uncv.engine

import com.uncv.engine.analysis.BlueprintPolicyData
import com.uncv.engine.analysis.BlueprintSnapshot
import com.uncv.engine.analysis.LineIndex
import com.uncv.engine.analysis.MiniJson
import com.uncv.engine.analysis.NetExecutionPolicy
import com.uncv.engine.analysis.ProjectAnalyzer
import com.uncv.engine.analysis.RegionLayout
import com.uncv.engine.model.Confidence
import com.uncv.engine.model.EvidenceKind
import com.uncv.engine.model.NetContext
import com.uncv.engine.model.Region
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Blueprint CDO policies (extracted in the Unreal Editor) combined with the C++ policy analysis. The JSON below has the
 * same shape as the extractor output (src/main/resources/uncv/uncv_extract_gas_policies.py, schema 1).
 */
class BlueprintPolicyTest {

    private val header = """
        UCLASS()
        class UGA_Base : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
        };

        UCLASS()
        class UGA_ServerOnlyCpp : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            UGA_ServerOnlyCpp();
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
        };

        UCLASS(Abstract)
        class UGA_AbstractBase : public UGameplayAbility
        {
            GENERATED_BODY()
        public:
            virtual void ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData) override;
        };
    """.trimIndent()

    private val cpp = """
        #include "Abilities.h"

        UGA_ServerOnlyCpp::UGA_ServerOnlyCpp()
        {
            NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::ServerOnly;
        }

        void UGA_Base::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            BaseWork();
        }

        void UGA_ServerOnlyCpp::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            ServerWork();
        }

        void UGA_AbstractBase::ActivateAbility(const FGameplayAbilitySpecHandle Handle, const FGameplayAbilityActorInfo* ActorInfo, const FGameplayAbilityActivationInfo ActivationInfo, const FGameplayEventData* TriggerEventData)
        {
            AbstractWork();
        }
    """.trimIndent()

    private val files = mapOf("Game/Abilities.h" to header, "Game/Abilities.cpp" to cpp)

    private fun bp(asset: String, nativeParent: String, policy: String?, parentPolicy: String?, overrides: Boolean?, bpParents: List<String> = emptyList(), mtime: Long = 1000) = """
        {"asset": "/Game/$asset.$asset", "generatedClass": "/Game/$asset.${asset}_C",
         "parentClass": ${if (bpParents.isEmpty()) "\"/Script/Game.$nativeParent\"" else "\"/Game/${bpParents[0]}.${bpParents[0]}_C\""},
         "nativeParentClass": "/Script/Game.$nativeParent", "blueprintParents": [${bpParents.joinToString { "\"/Game/$it.$it\"" }}],
         "file": "C:/P/Content/$asset.uasset", "fileSize": 100, "fileMtime": $mtime,
         "netExecutionPolicy": ${policy?.let { "\"$it\"" } ?: "null"}, "instancingPolicy": "InstancedPerActor", "netSecurityPolicy": "ClientOrServer",
         "parentNetExecutionPolicy": ${parentPolicy?.let { "\"$it\"" } ?: "null"}, "overridesNetExecutionPolicy": ${overrides ?: "null"},
         "inProject": true, "loaded": true, "chainStamps": [], "nativeParentValues": {}}
    """.trimIndent()

    private fun native(name: String, policy: String) =
        """{"cls": "/Script/Game.${name.removePrefix("U")}", "cppName": "$name", "netExecutionPolicy": "$policy", "instancingPolicy": "InstancedPerActor", "netSecurityPolicy": "ClientOrServer", "replicationPolicy": "ReplicateNo"}"""

    private fun json(abilities: List<String>, natives: List<String>) = """
        {"schema": 1, "source": "editor-cdo-extraction", "note": "x", "engineVersion": "5.8.0-test", "project": "C:/P/P.uproject",
         "extractedAt": 1700000000000, "durationMs": 1, "stats": {}, "errors": [],
         "abilities": [${abilities.joinToString(",\n")}], "nativeClasses": [${natives.joinToString(",\n")}]}
    """.trimIndent()

    private val data = BlueprintPolicyData.parse(
        json(
            listOf(
                // inherits the C++ default
                bp("GA_Inherit", "GA_Base", "LocalPredicted", "LocalPredicted", false),
                // overrides a ServerOnly C++ ability to LocalPredicted
                bp("GA_Override", "GA_ServerOnlyCpp", "LocalPredicted", "ServerOnly", true),
                // two Blueprints of the same abstract C++ class, one through a Blueprint parent (multi-level)
                bp("GA_Mid", "GA_AbstractBase", "ServerInitiated", "LocalPredicted", true),
                bp("GA_Leaf", "GA_AbstractBase", "ServerInitiated", "ServerInitiated", false, bpParents = listOf("GA_Mid"), mtime = 2000),
            ),
            listOf(native("UGA_Base", "LocalPredicted"), native("UGA_ServerOnlyCpp", "ServerOnly"), native("UGA_AbstractBase", "LocalPredicted")),
        ),
        "C:/IDE/system/uncv/P.json",
    )

    private fun allCurrent(path: String): Pair<Long, Long>? = when (path) {
        "C:/P/Content/GA_Leaf.uasset" -> 100L to 2000L
        else -> 100L to 1000L
    }

    private fun regions(snapshot: BlueprintSnapshot?): List<Region> =
        ProjectAnalyzer(files, blueprints = snapshot).regions("Game/Abilities.cpp")

    private fun regionOf(snapshot: BlueprintSnapshot?, text: String): Region {
        val line = cpp.lines().indexOfFirst { it.contains(text) }
        return RegionLayout.flatten(regions(snapshot), LineIndex(cpp)).first { line in it.startLine..it.endLine }.region
    }

    private val fresh = BlueprintSnapshot.check(data, ::allCurrent)

    @Test
    fun `extractor JSON is parsed`() {
        assertEquals(4, data.abilities.size)
        val leaf = data.abilities.first { it.shortName == "GA_Leaf" }
        assertEquals("UGA_AbstractBase", leaf.nativeParentCpp)
        assertEquals(listOf("/Game/GA_Mid.GA_Mid"), leaf.blueprintParents)
        assertEquals(NetExecutionPolicy.ServerInitiated, leaf.netExecutionPolicy)
        assertEquals(NetExecutionPolicy.ServerOnly, data.native("UGA_ServerOnlyCpp")?.netExecutionPolicy)
        assertTrue(fresh.isFresh)
        assertFailsWith<IllegalArgumentException> { BlueprintPolicyData.parse("""{"schema": 99, "source": "editor-cdo-extraction"}""") }
        assertFailsWith<IllegalArgumentException> { BlueprintPolicyData.parse("""{"schema": 1, "source": "runtime"}""") }
        assertEquals(listOf(1L, "a\"b", null, true), MiniJson.parse("""[1, "a\"b", null, true]"""))
    }

    @Test
    fun `Blueprint inheriting the C++ default confirms it`() {
        val r = regionOf(fresh, "BaseWork();")
        assertEquals("LocalPredicted", r.gasPolicy)
        assertEquals("C++ static + Blueprint CDO", r.policySource)
        // Default policy, but the compiled CDO and the only Blueprint confirm it -> Medium instead of Low.
        assertEquals(NetContext.BOTH, r.context)
        assertEquals(Confidence.MEDIUM, r.confidence)
        assertTrue(r.evidence.any { it.kind == EvidenceKind.BLUEPRINT && it.text.contains("GA_Inherit") && it.text.contains("inherits") })
        assertFalse(r.evidence.any { it.text.contains("C++ code alone cannot rule that out") })
    }

    @Test
    fun `Blueprint override of a ServerOnly ability removes the Server-only claim`() {
        // Without Blueprint data the C++ policy says ServerOnly -> Server.
        assertEquals(NetContext.SERVER, regionOf(null, "ServerWork();").context)
        val r = regionOf(fresh, "ServerWork();")
        assertEquals("ServerOnly | LocalPredicted", r.gasPolicy)
        assertEquals(NetContext.BOTH, r.context)
        assertTrue(r.evidence.any { it.kind == EvidenceKind.BLUEPRINT && it.text.contains("GA_Override") && it.text.contains("overrides the parent's ServerOnly") })
    }

    @Test
    fun `Abstract class uses only its Blueprint subclasses, including multi-level ones`() {
        val r = regionOf(fresh, "AbstractWork();")
        assertEquals("ServerInitiated", r.gasPolicy)
        assertTrue(r.evidence.any { it.text.contains("GA_Leaf") && it.text.contains("via GA_Mid") }, r.evidence.joinToString("\n") { it.text })
        assertTrue(r.evidence.any { it.text.contains("only its subclasses' policies") })
    }

    @Test
    fun `missing Blueprint data keeps the C++ analysis unchanged`() {
        val r = regionOf(null, "BaseWork();")
        assertEquals("LocalPredicted", r.gasPolicy)
        assertEquals("C++ static (Blueprints not extracted)", r.policySource)
        assertEquals(Confidence.LOW, r.confidence)
        assertTrue(r.evidence.any { it.kind == EvidenceKind.UNDETERMINED && it.text.contains("C++ code alone cannot rule that out") })
        assertFalse(r.evidence.any { it.kind == EvidenceKind.BLUEPRINT })
    }

    @Test
    fun `changed Blueprints make the data stale, including children of a changed parent`() {
        val changed = BlueprintSnapshot.check(data, { p -> if (p == "C:/P/Content/GA_Mid.uasset") 100L to 9999L else allCurrent(p) })
        assertEquals(setOf("/Game/GA_Mid.GA_Mid", "/Game/GA_Leaf.GA_Leaf"), changed.staleAssets)
        val r = regionOf(changed, "AbstractWork();")
        assertEquals(Confidence.LOW, r.confidence)
        assertEquals("C++ static + Blueprint CDO (outdated)", r.policySource)
        assertTrue(r.evidence.any { it.kind == EvidenceKind.UNDETERMINED && it.text.contains("Blueprint data is outdated") })
        assertTrue(r.evidence.any { it.text.contains("CHANGED since extraction") })
        val deleted = BlueprintSnapshot.check(data, { p -> if (p.endsWith("GA_Inherit.uasset")) null else allCurrent(p) })
        assertEquals(setOf("/Game/GA_Inherit.GA_Inherit"), deleted.staleAssets)
    }

    @Test
    fun `other changed content files mark the data as possibly incomplete`() {
        val s = BlueprintSnapshot.check(data, ::allCurrent, unlistedChanges = 3)
        assertFalse(s.isFresh)
        val r = regionOf(s, "BaseWork();")
        assertEquals(Confidence.LOW, r.confidence)
        assertTrue(r.evidence.any { it.text.contains("3 other content file(s) changed") })
    }

    @Test
    fun `compiled CDO that disagrees with the source analysis is reported, not hidden`() {
        val mismatch = BlueprintPolicyData.parse(json(emptyList(), listOf(native("UGA_ServerOnlyCpp", "LocalPredicted"))))
        val r = regionOf(BlueprintSnapshot.check(mismatch, { null }), "ServerWork();")
        assertEquals(NetContext.BOTH, r.context)
        assertTrue(r.evidence.any { it.kind == EvidenceKind.UNDETERMINED && it.text.contains("compiled class default of UGA_ServerOnlyCpp has LocalPredicted") })
    }
}
