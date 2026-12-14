# Changelog

## 0.4.0
- **Blueprint GAS Policy Extraction** (`Tools > Unreal Net Context > Extract Blueprint GAS Policies`)
  - Runs a read-only Python script via `UnrealEditor-Cmd`'s Python commandlet to read `NetExecutionPolicy`, `InstancingPolicy`, `NetSecurityPolicy`, and `ReplicationPolicy` from the CDOs of Blueprint `UGameplayAbility` subclasses.
  - Does not modify the game project or engine (verified: 0 project file changes).
  - Stores extracted data in a single JSON file per project inside the IDE system directory.
  - Incremental extraction: skips reloading unchanged Blueprints.
  - Staleness detection: monitors `.uasset` size/mtime and newly modified content since extraction, marking stale data as `"outdated"` with Low confidence. Auto re-extraction is optional (off by default).
  - Policy composition: computes the union across the class itself, its C++ subclasses, and its Blueprint subclasses (including multi-level inheritance).
  - Flags mismatches between compiled native CDO values and static C++ analysis.
- **AbilityTask Callbacks** (6 types verified against UE 5.8: `WaitGameplayEvent`, `PlayMontageAndWait`, `WaitTargetData`, `WaitDelay`, `WaitInputPress`, `WaitInputRelease`)
  - Takes callback execution context from the Task's `ReadyForActivation()` call site.
- **Delegate / Timer / Lambda Callbacks**
  - Distinguishes binding sites from invocation (`Broadcast`/`Execute`) sites when linking callbacks.
  - Models lambdas as separate nodes; they only receive a context when passed to a Timer or a traceable Delegate.
  - Untraceable paths remain Unknown with explicit reasons.
- Added 3 indirect edge kinds to the call graph (`AbilityTask`, `Delegate`, and `Timer` callbacks), each carrying evidence and link quality (`verified` / `resolved` / `name-matched`).
- **UI**
  - Added policy source badges to tooltips: `[C++]` and orange `[C++ + BP]`.
  - Added two sections to the detail popup: `"Blueprint classes — Unreal Editor CDO extraction (not runtime)"` and `"Callback paths"`.
  - Added the `"Blueprint GAS Policies"` settings group.
- Parser: recognizes class member variables, function parameter types, local variable declarations, and `DECLARE_*DELEGATE*` / `DECLARE_EVENT*` macros.
- **Tests:** 47 engine tests (+16) and 29 IDE tests (+5). Line-by-line comparison against v0.3.0 on real projects showed 0 Server↔Client inversions.
- **Intentional behavior changes:**
  - Lambdas passed to `SetTimer` now inherit the `SetTimer` call site's context.
  - Policies from C++ subclasses are now merged into `ActivateAbility` results, making some cases conservatively Both or Unknown.

## 0.3.0
- GAS `NetExecutionPolicy` analysis
  - Supports `LocalPredicted`, `LocalOnly`, `ServerInitiated`, and `ServerOnly`.
  - Traces constructor assignments across headers and `.cpp` files along inheritance chains.
  - Accounts for the engine default (`LocalPredicted`) and built-in engine ability classes.
  - Marks conditional or runtime assignments as undetermined.
  - Caps Abstract classes and potential Blueprint overrides at Low confidence and notes them under `"Not determined"`.
- Tracks `ActivationMode` as a separate property
  - Displays `"GAS activation authority branch"`, `"Predicted activation path"`, and `"Client confirmed activation"`.
  - Marks branches contradicting the policy as Unknown.
  - Does not use `PredictionKey` to infer execution side.
- Treats GAS activation APIs as call-graph boundaries
  - Classifies activation requests as Direct / Via RPC / GameplayEvent and links `StaticClass()` arguments to target abilities.
  - Explains engine behavior per policy.
- `ActivateAbility` policy rules serve as entry points for call-graph propagation.
- Added Policy to tooltips and `NetExecutionPolicy` / `ActivationMode` / `Activation paths` / `From the call graph` / `Not determined` sections to the detail popup.
- Tests: 31 engine tests (+6 GAS) and 24 IDE tests (+2 GAS).

## 0.2.0
- Separated GAS activation authority from Actor authority.
- Added compact hover tooltips and clickable detail popups.
- Added display filters: context, Authority-conditional, and confidence.
- Added call-graph-based context inference (Low confidence).

## 0.1.0
- Initial release: RPC / Authority / NetMode analysis and gutter icon column bars.
