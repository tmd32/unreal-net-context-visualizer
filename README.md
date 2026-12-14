# Unreal Net Context Visualizer (Rider Plugin)

Displays a colored bar next to Unreal Engine C++ code indicating which **network execution context** each function or code block runs in.

| Color | Meaning |
|---|---|
| Blue | Server |
| Green | Client |
| Purple | Both |
| Gray (hidden by default) | Unknown — cannot be statically determined |

The bar style indicates confidence: **solid** for High, **dashed** for Medium (relies on typical Unreal usage patterns or Authority checks), and **outlined** for Low (such as results inferred from the call graph).
**Hovering** over a bar shows a concise summary of the context, confidence, and key condition.
**Clicking** a bar or pressing `Ctrl+Alt+Shift+N` opens the detail popup showing evidence, limits, Possible Worlds, and confidence reasons. Condition lines and declaration locations in the popup are clickable and navigate directly to the corresponding code.

The default placement is in the gutter, ordered as: **Line numbers & gutter icons → Net context bar → Folding column → Git/Perforce change markers → Code**.
Because each bar is rendered as a right-aligned gutter icon, the IDE arranges it without overlapping breakpoints or other icons and provides standard tooltips.
The reason bars cannot be placed directly flush against VCS markers (folding column layout and internal API constraints) is documented in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) §1.3.1.

<img src="docs/images/gutter-icons.png" height="420" alt="gutter"> &nbsp; ![demo](docs/images/strip-demo.png)

*(Images produced by headless rendering tests. Left: default gutter placement at 3× zoom, where the green bar on the right simulates a VCS marker. Right: text-area placement option.)*

## What It Recognizes

- `UFUNCTION(Server | Client | NetMulticast | Remote)` implementations (`_Implementation`, `Server="CustomImpl"`, `_Validate`). Links `.h` declarations with `.cpp` implementations and follows inheritance chains.
- `UPROPERTY(ReplicatedUsing = OnRep_X)` RepNotify functions and members of `AGameMode` / `AGameModeBase` / `AGameSession` subclasses.
- `HasAuthority()`, `GetLocalRole()` / `GetRemoteRole()` / `GetOwnerRole()` compared against `ROLE_*`, `GetNetMode()` / `IsNetMode()` compared against `NM_*`, `UKismetSystemLibrary::IsServer` (and related helpers), `IsRunningDedicatedServer()`, `IsNetSimulating()`, and GAS `HasAuthority(&ActivationInfo)`.
- `!`, `&&`, `||`, `== true/false`, nested `if` and `else if` chains, early `return` / `continue` / `break` guards, and `const` local aliases.
- Lambda bodies do not inherit their enclosing definition context. They only receive a context when passed to a Timer or a traceable Delegate (using the invocation site's context); otherwise they remain Unknown.
- GAS activation authority is modeled separately from Actor Authority. Supported APIs: `HasAuthority(&ActivationInfo)`, `K2_HasAuthority`, `IsPredictingClient`, `IsForRemoteClient`, and `ActivationMode` comparisons (verified against UE 5.8 source).
- **GAS NetExecutionPolicy (v0.3.0):**
  - Resolves ability class policies from constructor assignments and inheritance chains. If unassigned, uses the engine default `LocalPredicted`.
  - Determines the context of `ActivateAbility` from its policy: `LocalPredicted` and `ServerInitiated` → Both, `ServerOnly` → Server, `LocalOnly` → Unknown.
  - Splits `HasAuthority(&ActivationInfo)` branches into server-authoritative execution and client-predicted execution.
  - Classifies activation requests as Direct, Via RPC, or GameplayEvent.
  - Because Blueprints can override the policy, results are capped at Medium or Low and note that fact under "Not determined".
- **Blueprint Policy Extraction (v0.4.0):**
  - Run via **Tools → Unreal Net Context → Extract Blueprint GAS Policies**.
  - Executes a read-only Python script via `UnrealEditor-Cmd` to read Blueprint ability CDO values: `NetExecutionPolicy`, `InstancingPolicy`, `NetSecurityPolicy`, and `ReplicationPolicy`.
  - Saves results inside the IDE system directory. Neither the game project nor the engine is modified.
  - Combines C++ policies with extracted Blueprint subclass policies. In the detail popup, an orange "Blueprint" section visually separates extracted CDO data from static C++ analysis.
  - Marks data as "outdated" and lowers confidence to Low whenever Blueprint assets change.
- **Callback Tracing (v0.4.0):**
  - AbilityTask callbacks: `WaitGameplayEvent`, `PlayMontageAndWait`, `WaitTargetData`, `WaitDelay`, `WaitInputPress` / `WaitInputRelease`. Context is taken from the `ReadyForActivation()` call site.
  - Delegate callbacks: functions bound via `AddDynamic`, `AddUObject`, `AddLambda`, `Bind*`, etc. Context is taken from the `Broadcast` / `Execute` call sites.
  - Timer callbacks: context is taken from the `SetTimer` call site.
  - The binding site's context is never used as the callback's context. Untraceable paths remain Unknown with an explanation.
- **Call Graph:**
  - Infers the context of functions called from server or client paths using their call sites (Low confidence, default max depth 4).
  - Virtual overrides, Blueprint-exposed functions, untraceable delegate bindings, lambdas, and callers with unknown context remain Unknown with reasons shown.

`IsLocallyControlled()` and project-specific helpers (e.g., a custom `IsServer()`) are **intentionally not interpreted.**
See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) for the full analysis model, evidence rules, and known limitations.

## Installation

1. Download the prebuilt zip from [Releases](https://github.com/tmd32/unreal-net-context-visualizer/releases) (or use `releases/unreal-net-context-visualizer-0.4.0.zip`, or build from source as shown below to produce `build/distributions/unreal-net-context-visualizer-0.4.0.zip`). Prebuilt archives for `0.2.0`, `0.3.0`, and `0.4.0` are also stored in `releases/`.
2. In Rider, open **Settings → Plugins → ⚙ → Install Plugin from Disk…** and select the zip file.
3. Reopen any editor tabs that were already open before installation for the bars to appear.

Settings are located under **Settings → Tools → Unreal Net Context Visualizer**:
- Global enable/disable and visibility toggles for Server / Client / Both / Unknown (default: only Server and Client enabled)
- Conditional Authority / Non-Authority filter and High / Medium / Low confidence filters (filters apply only at rendering time and do not alter analysis results)
- Call graph toggle and max depth (1–5)
- Bar placement: right edge of gutter icon column (default, 3–5px), right of line numbers in gutter, right edge of text area, or right margin guide
- Bar width and project header indexing toggle
- Blueprint GAS policies:
  - Enable/disable extracted Blueprint data
  - Unreal Engine directory (if left blank, resolved automatically from `.uproject`'s `EngineAssociation`)
  - Auto re-extraction (off by default)

Actions are available under **Tools → Unreal Net Context** (toggle bars, explain context at caret, rescan headers, extract Blueprint GAS policies).

## Building and Testing

JDK 21 is required. On Windows, you can use the JBR bundled with Rider:

```powershell
$env:JAVA_HOME = "C:\Program Files\JetBrains\JetBrains Rider 2025.3.1\jbr"
.\gradlew.bat buildPlugin                 # Build plugin zip
.\gradlew.bat :engine:test                # Analysis engine unit tests (47: core 19, call graph 6, GAS 6, Blueprint policy 8, callbacks 8)
.\gradlew.bat :test -PtestPlatform=IC     # Headless editor integration/rendering tests (29; downloads IntelliJ IDEA 2025.3.1)
.\gradlew.bat :test -PtestPlatform=IC --tests "*testIndexAndEditLatency" "-PrealProject=C:\path\Lyra" "-PrealFile=Source/LyraGame/Character/LyraCharacter.cpp" "-PrealBp=policies.json"
.\gradlew.bat :test -PtestPlatform=IC --tests "*testRealBlueprintExtraction" "-PrealProject=C:\path\Project" -PrealExtract=true   # Run real UE extraction (optional)
.\gradlew.bat :engine:compare "-Pprevious=releases\unreal-net-context-visualizer-0.3.0.zip" "-Pbp=policies.json" "-Proots=C:\path\Project\Source"  # Line-by-line diff against previous release
.\gradlew.bat :engine:policycheck "-Pbp=policies.json" "-Proots=C:\path\Project\Source"   # Compare C++ static policy analysis vs extracted CDO
.\gradlew.bat :engine:callgraph "-Proots=C:\path\Project\Source" -Psamples=20   # Call graph statistics and samples on a real project
.\gradlew.bat :engine:gas "-Proots=C:\path\Project\Source"                        # GAS policy / ActivateAbility / activation request report
.\gradlew.bat verifyPlugin                # JetBrains Plugin Verifier (against installed Rider)
.\gradlew.bat :engine:bulk "-Proots=C:\path\to\Project\Source"           # Bulk parsing / performance benchmark
.\gradlew.bat :engine:analyze "-Pfile=C:\path\MyActor.cpp" "-Proot=C:\path\Source" "-Pbp=policies.json"  # Dump full-pipeline analysis for a single file
```

The build uses the local Rider installation specified by `riderLocalPath` in `gradle.properties`. If that directory does not exist, Gradle downloads Rider `platformVersion` automatically.

## Structure

- `engine/` — IDE-independent pure Kotlin analysis engine: lexer, structure parser, condition interpreter, analyzer, and header index
- `src/main/kotlin/com/uncv/ide/` — Rider frontend integration: editor controller, renderers, header index service, settings, and actions
