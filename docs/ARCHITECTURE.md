# Unreal Net Context Visualizer — Phase 1 Technical Verification & Architecture

This document summarizes the Phase 1 technical verification results, architecture decisions and rationale, SDK APIs used, analysis model, current limitations, and next steps.
All IDE API names were **verified directly for existence and signatures against the jars/dlls of an installed Rider 2025.3.1 (`RD-253.29346.144`)**, and Unreal API semantics were verified against **local UE 5.8 engine source**.

---

## 1. Phase 1 Investigation

### 1.1 Plugin SDK & Build Tools

| Item | Version Used | Basis |
|---|---|---|
| Target IDE | Rider 2025.3.1 (`RD-253.29346.144`) | `product-info.json` |
| Build plugin | IntelliJ Platform Gradle Plugin **2.19.0** | Latest release on Gradle Plugin Portal |
| Gradle | **9.8.1** (Gradle 9 required since 2.12.0) | services.gradle.org / plugin CHANGELOG |
| JDK | Java 21 (Rider-bundled JBR 21.0.9) | Build 253 requires Java 21 |
| Kotlin | 2.4.21 compiler, `apiVersion = 2.2` | Matches Rider 2025.3 bundled stdlib 2.2.x (`kotlin.stdlib.default.dependency=false`) |
| Platform dependency | `local("C:/Program Files/JetBrains/JetBrains Rider 2025.3.1")` | Falls back to `rider(...) { useInstaller = false }` if not installed locally |

### 1.2 Can the Frontend Access C++ Syntax Information? (Key Question)

**The Rider frontend (IntelliJ/Kotlin side) does not provide a real C++ PSI.**

- `lib/modules/intellij.rider.cpp.core.languages.jar` contains only `CppLexer`, `CppParserDefinition`, `CppDummyBlock`, and `CppDummyNode`—just a token stream and brace-block "dummy" tree. That module is marked `visibility="internal"` and must not be used by third-party plugins.
- Meaningful C++ syntax trees (functions, `if` statements, expressions) exist only in the **ReSharper C++ backend (.NET)**.
  Direct metadata inspection of `lib/ReSharperHost/JetBrains.ReSharper.Cpp.dll` confirmed the presence of `JetBrains.ReSharper.Psi.Cpp.Tree.CppFile`, `IfStatement`, `CompoundStatement`, `ReturnStatement`, `BinaryExpression`, and `UnaryExpression`.
- However, this assembly is **not included in the `JetBrains.Rider.SDK` NuGet package**. It requires a separate package, `JetBrains.Psi.Features.Cpp.Src.Core`. JetBrains' open-source UnrealLink references it via `DotNetSdkForRdPlugins/Build/SubplatformReference.ReSharperCpp_RiderPlugin.Props`, which exists only in the Maven Rider SDK and not in local installations.
- Building a backend plugin would require all of the following:
  - A .NET backend plugin
  - An `rd` protocol model (generating C#/Kotlin bindings from Kotlin DSL)
  - Rebuilding for every Rider release (the SDK is pinned to `Wave [253.0.0.0]`)
  - Undocumented C++ PSI APIs

### 1.3 Editor Extension API Comparison (All Verified Against Rider 2025.3.1 Jars)

| Approach | API | Assessment |
|---|---|---|
| **Right edge of gutter icon column (current default)** | `GutterIconRenderer` + `Alignment.RIGHT`, per line | See §1.3.1 |
| Standalone bar on right edge of text area (optional) | `RangeHighlighter.setCustomRenderer(CustomHighlighterRenderer)`, `CustomHighlighterRenderer.paint(Editor, RangeHighlighter, Graphics)` | Can draw anywhere inside the editor text area. Attached to the editor-local markup model so it never shares space with Error Stripe, VCS markers, or breakpoints. **Implemented and verified via rendering tests.** |
| Gutter line marker (alternative, implemented) | `RangeHighlighter.setLineMarkerRenderer(LineMarkerRendererEx)` + `Position.LEFT` | VCS change markers draw in `getLineMarkerFreePaintersAreaOffset()` (verified from `LineStatusMarkerDrawUtil` bytecode). `LEFT` sits between line numbers and icons with no overlap (verified by tests). |
| Code Vision | C++ Code Vision is driven by the backend (`ICodeInsightsProvider`) | Hard to attach to C++ files from the frontend alone. Deferred to a future backend plugin stage. |
| Inlay Hints | Frontend `InlayHintsProvider` requires PSI | Deferred for the same reason. Direct `Editor.inlayModel` is possible, but bars fit the design better. |
| Reusing Error Stripe | — | Explicitly avoided as required. Tests assert `errorStripeMarkColor == null`. |

### 1.3.1 Gutter Placement Investigation: "Directly Left of VCS Markers" (2025.3 Source & Measurements)

Verified against platform source (`intellij-community` tag `idea/253.29346.138`: `EditorGutterLayout`, `EditorGutterComponentImpl`, `LineStatusMarkerDrawUtil`). In the New UI (default in 2025.3), gutter regions are arranged left-to-right as:

```
annotations → line numbers → LEFT free painters → ICONS → gap → RIGHT free painters → FOLDING → EXTRA(=VCS markers) → 1px → code
```

- VCS change markers are painted in the `EXTRA` area (`getGutterArea`: `getExtraLineMarkerFreePaintersAreaOffset() + 1 + 2`).
  **Immediately to its left is the folding column**, whose width matches the folding icon width (18px at 100% scale). Placing bars 2–3px next to VCS markers would require drawing inside the folding column, occluding folding arrows—incompatible with the requirement not to cover folding icons.
- Width-reservation APIs (`reserveRight/LeftFreePaintersAreaWidth`, `setRight/LeftFreePaintersAreaState`, `getExtraLineMarkerFreePaintersAreaOffset`) are all `@ApiStatus.Internal`, and even those reserve space to the **left** of the folding column.
- `LineMarkerRendererEx.Position.RIGHT` has width `max(0, internal reserved width)` in New UI—meaning **0px** without internal APIs.
- `Position.CUSTOM` can paint anywhere across the gutter but reserves no space, giving no non-overlap guarantee.

**Adopted design (public APIs only):** Attach a `GutterIconRenderer` with `Alignment.RIGHT` to each line, where the icon paints the vertical bar segment directly.
- The platform places `RIGHT`-aligned icons at the right edge of the icon column, right before the folding column (`processIconsRowForY`).
- Per-line layout automatically prevents overlapping breakpoints or other icons on the same line.
- Alignment stays intact across scrolling, folding, line-number toggles, and font size changes.
- Tooltips (`getTooltipText`) and accessibility names are handled natively by the platform.
- Resulting order: **Line numbers & gutter icons → Net context bar → Folding column → VCS markers → Code**.

Headless measurements (New UI, 100%, `GutterIconPlacementTest`):

| | Breakpoint | Net context bar | Folding column start | VCS marker |
|---|---|---|---|---|
| Line numbers shown | 29–45 | **48–52** (4px) | 52 | 73–77 |
| Line numbers hidden | 6–22 | **25–29** | 29 | 50–54 |

Constraints:
- The folding column (~18px + 3px) always separates the bar from VCS markers. Because folding arrows only appear on hover in New UI, this column normally looks empty.
- Since icons are per-line, the bar breaks on soft-wrap continuation lines and block inlays (e.g., Code Vision lines).
- Turning off "Show gutter icons" hides the icon column and the bars along with it; users can switch to text-area placement in settings.
- When bars first appear on a file, the gutter may widen once to accommodate the icon column.
- If another plugin also places a `RIGHT`-aligned icon on the same line, ordering between them is not fixed (though they will not overlap).

Additional platform APIs used: `GutterIconRenderer` (`Alignment.RIGHT`, `getTooltipText`, `getAccessibleName`, `DumbAware`), `EditorEx.PROP_FONT_SIZE`, `Editor.offsetToVisualLine(int, boolean)`, `Editor.visualLineToY(int)`, `ScrollingModel.addVisibleAreaListener`, `Editor.addEditorMouseMotionListener`, `JBPopupFactory.createHtmlTextBalloonBuilder(String, Icon, Color, HyperlinkListener)`, `EditorFactoryListener` (EP `com.intellij.editorFactoryListener`), `SimplePersistentStateComponent`, `BoundConfigurable` + Kotlin UI DSL, `AppExecutorUtil.createBoundedApplicationPoolExecutor`, `VirtualFileManager.VFS_CHANGES`.

### 1.4 Performance Measurements (Standalone Engine, Local Machine)

| Target | Result |
|---|---|
| UE 5.8 `Runtime/Engine` + GAS plugin | 2,580 headers indexed in 1.7s. 1,767 `.cpp` files (38 MB) and 46,337 functions analyzed in 1.9s. Worst single file: 27 ms. **0 parse failures.** |
| Lyra + Blaster + ActionRoguelike | 800 files, 2,923 functions in 0.35s. **0 failures.** |

IDE caching strategy:
- 350 ms debounce after edits.
- Captures an immutable document snapshot (`immutableCharSequence`) on EDT and analyzes it on a background thread; results are applied only if `modificationStamp` still matches.
- Headers are cached by `(mtime, size)`. Headers containing no reflection macros are skipped.
- Unsaved edits in open headers are reflected via an in-memory overlay.
- VFS change events re-scan only the modified header.
- Scanning is restricted to `Source/` and `Plugins/` under `.uproject`. Engine source is scanned only for the relevant module, capped at 30,000 files per root.

---

## 2. Architecture Decisions

```
┌──────────────── Rider Frontend plugin (Kotlin) ─────────────────┐
│ NcvEditorFactoryListener → EditorController (per editor)        │
│   ├ document snapshot → background analysis → highlighters      │
│   ├ TextAreaStripRenderer / GutterStripRenderer                 │
│   └ hover balloon (TooltipFormatter)                            │
│ UnrealHeaderIndexService (project) — header facts cache          │
│ NcvSettings / NcvConfigurable / actions                          │
└────────────┬────────────────────────────────────────────────────┘
             │ ParsedFile, UnrealSymbolIndex (seams)
┌────────────▼──────── engine (pure Kotlin, no IDE deps) ─────────┐
│ CppLexer → CppStructureParser → ExprParser                       │
│ ConditionInterpreter (world-set lattice)                         │
│ FileAnalyzer (entry rules + flow) → Region → RegionLayout        │
│ HeaderSummary / HeaderIndex (RPC, RepNotify, class bases)        │
└──────────────────────────────────────────────────────────────────┘
```

**Choice: Frontend-only plugin + custom C++ structure parser (MVP)**

1. No usable C++ PSI exists on the frontend (§1.2).
2. Backend PSI exists but is expensive to maintain: private NuGet packages, `rd` protocol models, and mandatory rebuilds per Rider version. That risk is unsuitable for a stable MVP release.
3. The custom parser is not regex-based: it consists of a lexer (handling comments, string literals, raw strings, and preprocessor directives), an error-tolerant recursive structure parser, and a precedence-climbing expression parser.
4. Because `engine/` has zero IDE dependencies, it can be unit-tested quickly with JUnit and regression-tested against large real codebases. `ParsedFile` and `UnrealSymbolIndex` provide clean seams to swap in a backend PSI implementation later.
5. The plugin depends solely on `com.intellij.modules.platform`, passes JetBrains Plugin Verifier as **Compatible**, and passes Dynamic Plugin Eligibility (can be enabled/disabled without restarting Rider).

---

## 3. Analysis Model

### 3.1 Execution World Set

Possible execution environments are modeled as 6 combinations of `(process NetMode × this actor's LocalRole)`:

| Symbol | Meaning |
|---|---|
| SA | Standalone (authoritative) |
| DS | Dedicated Server (authoritative) |
| LS | Listen Server (authoritative) |
| CA | Client process where this actor has Authority (client-spawned or non-replicated actor) |
| CAP | Client, Autonomous Proxy |
| CSP | Client, Simulated Proxy |

Each condition expression evaluates to a pair `(T, F)` representing possible worlds when true vs. when false. Both are **sound over-approximations**:
- `!` swaps `T` and `F`.
- `&&` produces `T = T₁ ∩ T₂`, `F = F₁ ∪ F₂`.
- `||` produces `T = T₁ ∪ T₂`, `F = F₁ ∩ F₂`.
- Unrecognized terms evaluate to `(ALL, ALL)`, narrowing nothing.

| Recognized Pattern | T / F | Verified Basis (UE 5.8) |
|---|---|---|
| `HasAuthority()` | {SA,DS,LS,CA} / {CAP,CSP} | `Actor.h`: `GetLocalRole() == ROLE_Authority` |
| `GetLocalRole()`, `GetOwnerRole()` compared against `ROLE_*` (`==`, `!=`, `<`, `<=`, `>`, `>=`) | Union of matching role worlds | Comparisons with `ROLE_None` are ignored (transient state) |
| `GetRemoteRole()` compared against `ROLE_*` | Remote == Authority → proxy; otherwise authoritative side | |
| `GetNetMode()`, `IsNetMode()` compared against `NM_*` | Worlds per NetMode (`NM_Standalone < NM_DedicatedServer < NM_ListenServer < NM_Client`) | |
| `UKismetSystemLibrary::IsServer` / `IsDedicatedServer` / `IsStandalone` | Narrows `T` only; `F` remains ALL | Returns `false` if World is null (`KismetSystemLibrary.cpp`) |
| `IsRunningDedicatedServer()` | {DS} / ALL | Returns `false` in single-process PIE (`CoreMisc.h` comment) |
| `IsNetSimulating()` | {CAP,CSP} / ALL | `ActorComponent.h`: `GetIsReplicated() && GetOwnerRole() != ROLE_Authority` |
| GAS `HasAuthority(&ActivationInfo)`, `K2_HasAuthority()`, `ActivationMode == Authority` | {SA,DS,LS,CA} (typical: Server) / Client process | Separate rule; see §8.1 |
| GAS `IsPredictingClient()` / `IsForRemoteClient()` / `HasAuthorityOrPredictionKey()` | See §8.1 | `GameplayAbility.cpp:1943,1961,1999`, `AbilitySystemComponent.cpp:1977` |
| `IsOwnerActorAuthoritative()` | Authority / Proxy (assumes replicated ASC; noted in tooltip) | `AbilitySystemComponent.cpp`: `!bCachedIsNetSimulated` |
| `IsLocallyControlled()`, etc. | **Not interpreted** | Local control is orthogonal to Authority |
| Project-specific helpers (e.g., `IsServer()`) | **Not interpreted** | Never guessed |

**Another object's role** (`Other->HasAuthority()`) is projected only onto process-level information, not this actor's role: `!Other->HasAuthority()` implies a client process, while `Other->HasAuthority()` yields no constraint.
Exceptions: `GetOwner()`, `GetOwningActor()`, and `GetAvatarActorFromActorInfo()` are treated as referring to the same actor (common pattern in components and abilities).

### 3.2 Entry Rules (`possible` = guaranteed bound, `typical` = intended/common case)

| Function | `possible` | `typical` | Max Confidence |
|---|---|---|---|
| Server RPC implementation (`X_Implementation`, or `Server="Name"`) | {SA,DS,LS} | Same | High |
| Server RPC `X_Validate` | {SA,DS,LS} | Same | High |
| Client RPC implementation | ALL | Client | Medium (tooltip notes Listen Server host, unowned actor, and client-side call exceptions) |
| NetMulticast implementation | ALL | Server + Proxy | Medium (does not assume "runs on all clients") |
| Remote RPC (verified from UE 5.8 UHT `RemoteSpecifier`) | ALL | ALL | Low |
| `ReplicatedUsing=OnRep_X` function | ALL | Proxy | Medium |
| Members of `AGameModeBase` / `AGameMode` / `AGameSession` subclasses (via indexed inheritance chain) | {SA,DS,LS} | Same | Medium |

RPCs are looked up by `(class, implementation name)`, walking the indexed header inheritance chain to resolve overrides in derived classes. If still unresolved, name-only matching is used as a fallback with confidence lowered by one level and noted in the tooltip.

### 3.3 Control-Flow Handling

- **`if` / `else` / `else if`, nesting:** Each branch intersects the current state with `T` or `F`.
- **Early exit guards:** If the `then` branch unconditionally exits (`return`/`throw`/`break`/`continue`/`goto`), subsequent statements in the same block are narrowed with `F` (`AFTER_GUARD` region). If only the `else` branch exits, subsequent statements are narrowed with `T`.
- **`case` / labels:** Jumps can bypass earlier guards, so state resets to block entry state.
- **Lambdas:** Execution timing is determined by the caller, so lambdas reset to Unknown and mask enclosing bars.
- **`const` local aliases:** Only `const` aliases (e.g., `const bool bIsServer = HasAuthority();`) are tracked. Reassignable variables are ignored.
- **Contradictions** (e.g., `!HasAuthority()` inside a Server RPC) are marked Unknown with a note that the branch should not execute in this context.

### 3.4 Classification and Confidence

1. If `possible` falls strictly on one side (Server or Client), classify as that side.
   - If Authority worlds remain (`{…, CA}`), classify as Server but lower confidence to **Medium** and attach a caveat.
2. If `possible` spans both sides, use `typical`: if `typical` is one-sided, classify as that side at **Medium**; otherwise classify as Both.
3. If `possible` and `typical` point to opposite sides, classify as Unknown with `"conflicting evidence"` (e.g., `HasAuthority()` inside a Client RPC).
4. With no evidence, classify as Unknown (`"depends on caller"`), hidden by default.

Bar shapes encode confidence: solid = High, dashed = Medium, outline = Low.
Tooltips display evidence, declaration locations (`MyActor.h:42`), limits, Possible Worlds, and **"Static analysis, not runtime observation"**.

---

## 4. Testing

| Requirement | Test (`engine/src/test/.../NetContextAnalysisTest.kt`) |
|---|---|
| Server RPC | `server RPC implementation and validation` |
| Client RPC | `client RPC is client with medium confidence` |
| NetMulticast RPC | `multicast is both and splits by authority` |
| `HasAuthority()` true/false | `authority branches in a plain function` |
| `GetNetMode()` | `net mode and role conditions` |
| Nested conditions | `nested conditions and else-if chains` |
| Early return guards | `early return guards`, `switch labels reset guards` |
| Plain C++ / shared functions | Remains Unknown (`Prepare()`, `After()` in `authority branches…`) |
| Local Predicted Gameplay Ability | `local predicted gameplay ability is not collapsed` |
| False-positive prevention | Other-actor authority, non-const alias, `IsLocallyControlled`, project helpers, `IsRunningDedicatedServer` in PIE, `BlueprintNativeEvent` `_Implementation`, contradictory branches |

Tests added in v0.2:
- `NetContextAnalysisTest`: 2 GAS rules tests
- `CallGraphTest` (6): direct calls from server/client-only functions, shared helpers, multi-path merging, recursion & cycles, overloads & default args, virtual functions, Delegate/Timer/RPC boundaries, unanalyzable paths (lambdas, Blueprint, depth limit), cross-file implementations
- IDE tests: `DisplayFilterTest` (6), `CallGraphIdeTest` (2), `RealProjectBenchmarkTest` (opt-in)

IDE integration tests (`src/test/.../StripRenderingTest.kt`, `gradlew test -PtestPlatform=IC`) verify:
- End-to-end flow: `EditorFactoryListener` → `EditorController` → background analysis → highlighters
- Pixel colors rendered along the right edge of the editor image
- Zero usage of Error Stripe or document-level markup model
- Re-analysis after edits
- Non-overlap with icons and VCS column in gutter mode
- Cross-file header ↔ `.cpp` RPC resolution using an on-disk `.uproject`

> Headless Rider cannot start without a .NET solution (`RiderDefaultBackend`: `"solution can't be null"`).
> Therefore, editor tests run on **IntelliJ IDEA of the same 2025.3.1 platform generation**. The editor and markup implementation is shared platform code.
> Rider compatibility is verified with Plugin Verifier (`RD-253.29346.144`: Compatible).
> **Manual verification in the live Rider GUI is still recommended** using the checklist below.

### Manual Rider Verification Checklist
1. Open a `.cpp` file and verify bars appear cleanly without clashing with Rider backend highlighting.
2. Verify no visual conflict with Git change markers, breakpoints, or the error stripe.
3. Verify alignment holds across horizontal scrolling, code folding, soft wrap, and tab switching.
4. Verify hover tooltips appear and `Ctrl+Alt+Shift+N` (*Explain Net Context at Caret*) works.
5. Switch placement modes in **Settings → Tools → Unreal Net Context Visualizer** and verify gutter layout in Rider.

---

## 5. Unsupported Unreal Execution Rules (Current)

- Call graph inference was added in v0.2 (§8.3); results are always Low confidence, and engine/Blueprint/reflection callers are not visible.
- Preprocessor contexts such as `#if UE_SERVER`, `WITH_SERVER_CODE`, and `UE_BUILD_SHIPPING` are not interpreted. `#if/#else` parses only the first branch (except `#if 0`).
- `check(HasAuthority())`, `ensure()`, and `checkf()` are not treated as guards because they are stripped in Shipping builds.
- Engine lifecycle callbacks (`BeginPlay`, `PossessedBy`, `OnRep_Controller`, `PostLogin`, `ClientRestart`) are not modeled, except indexed RepNotify and GameMode members.
- `BlueprintAuthorityOnly` and `BlueprintCosmetic` affect Blueprint calls only and are ignored.
- Pre-v0.3/v0.4 note: GAS `NetExecutionPolicy`, Blueprint policies, and verified `AbilityTask`/Delegate/Timer callbacks were subsequently implemented in v0.3.0 (§9) and v0.4.0 (§10). Prediction Keys remain unused for execution-side inference.
- Member-variable caches (`bIsServer` member), reassignable local variables, and indirect conditions through function return values are not tracked.
- Relevancy, Dormancy, Replication Graph, and Iris ("which client receives it") are not modeled.
- Engine headers are not indexed when opening a project, so overrides of engine RPCs (such as `ServerMove`) rely on name matching or stay Unknown.

## 6. Inherent Static Analysis Limitations

- Macros are not expanded; custom macros hiding `if` or `return` statements are invisible.
- Full C++ type and symbol resolution is not performed. Any function named `HasAuthority` is treated as the engine API; an unrelated function of the same name could cause a false positive (solvable via a backend PSI integration).
- Template instantiation and full overload resolution are not performed.
- Within a single PIE process hosting multiple Worlds, `GetNetMode()` calls on distinct World objects are not distinguished.
- Results are **over-approximations of possible execution worlds**: unobserved execution is never treated as impossible, and anything unverifiable remains Unknown.

## 7. Roadmap / Future Directions

**Phase 3 — Deeper Analysis**
- Call graph (implemented in v0.2): collect per-call-site contexts and present them as separate evidence without asserting the function itself; mark virtual, Delegate, and Blueprint paths explicitly.
- Add `UE_SERVER` / `WITH_SERVER_CODE` blocks and `check()` as Low-confidence evidence, plus member-alias tracking.
- Backend PoC: supply symbol-resolved `ParsedFile` / `UnrealSymbolIndex` implementations via ReSharper C++ PSI (`JetBrains.ReSharper.Psi.Cpp.Tree`) and an `rd` model to eliminate name-based ambiguity and resolve engine header RPCs.

**Phase 4 — Advanced Unreal Integration**
- GAS (implemented in v0.3–v0.4): parse constructor `NetExecutionPolicy` assignments and extract Blueprint CDO overrides.
- PIE runtime integration: an optional UE editor plugin logs `(file, function, NetMode, World/Client index)` and Rider renders a separate thin **"Observed"** strip without overwriting static analysis results.

---

## 8. v0.2 Changes

### 8.1 GAS Authority Analysis (Verified Against UE 5.8 Source)

| Source Location | Fact |
|---|---|
| `AbilitySystemComponent_Abilities.cpp:1869` | On activation, `ActivationInfo = FGameplayAbilityActivationInfo(ActorInfo->OwnerActor.Get())` |
| `GameplayAbilityTypes.cpp:158` | Constructor: `Authority` if **OwnerActor**'s `GetLocalRole() == ROLE_Authority`, else `NonAuthority` |
| `GameplayAbilitySpec.h:119` | Default constructor initializes to `Authority` |
| `AbilitySystemComponent_Abilities.cpp:1932` | Client `LocalPredicted` activation calls `SetPredicting` → `Predicting` |
| `AbilitySystemComponent_Abilities.cpp:2409` | After server confirmation, client calls `SetActivationConfirmed` → `Confirmed` |
| `GameplayAbility.cpp:1991` | `HasAuthority(&Info) == (Info->ActivationMode == Authority)` |

**Conclusion.** `Client(Authority)` appearing in Possible Worlds for a GAS true branch is genuinely reachable, though for different reasons than Actor Authority (client-spawned actors):
- The ASC's `OwnerActor` has Authority on that client, or
- `ActivationInfo` was default-constructed and has not yet been activated.

Changes made:
- Separated Actor Authority (`AuthorityKind.ACTOR`) from GAS activation authority (`AuthorityKind.GAS_ACTIVATION`), each with its own tooltip caveats and confidence reasons.
- GAS true branch: `possible = {SA,DS,LS,CA}`, **`typical` = Server** → Server (Medium), reason `"GAS activation authority"`.
- GAS false branch: Client process → Client (High).
- Single-argument `HasAuthority(x)` applies the GAS rule only when the argument references `ActivationInfo` or the enclosing class derives from `UGameplayAbility`; otherwise Unknown.
- `Ability->HasAuthority(&Info)` on another ability projects only to process info (`true` yields no constraint, `false` implies Client).
- `IsPredictingClient()` true → Client (OwnerActor is proxy and locally controlled). `IsForRemoteClient()` true → authoritative side, typical Server. `HasAuthorityOrPredictionKey()` narrows only when false (Client).

### 8.2 Tooltips, Detail Popup, and Display Filters

- **Hover:** Shows context, confidence, key condition, and `"Static analysis"`.
- **Click (`getClickAction` on gutter icons, mouse click in other modes, or `Ctrl+Alt+Shift+N`):** Opens the detail popup.
  - Shows full Evidence, Limits, Possible/Typical worlds, confidence, and reasons.
  - Condition lines, header declarations, and call sites are clickable links (moves caret in the same file, or opens another file via `OpenFileDescriptor`).
- **Filters (application-level settings):** Server/Client on by default; Both/Unknown off by default; conditional Authority/Non-Authority and High/Medium/Low on by default.
  - Filters apply **only during rendering** (`NcvSettings.isVisible(region)`); analysis segments remain untouched (verified by tests).
  - Hidden regions leave empty space; each line's icon tracks its original segment boundaries so non-adjacent bars never merge.
  - The Authority filter is an additional gate: regions derived from Authority/Role/GAS conditions must pass context, confidence, and Authority filters. NetMode and RPC/RepNotify rules are unaffected by the Authority filter.
  - Per-project settings were evaluated and omitted because all current options are display preferences; this can be extended later with a project-level `@State` override if needed.

### 8.3 Call-Graph-Based Context Analysis

**Collection (per file, `FileAnalyzer.summary()`):**
- Function definitions keyed by `(owner class, name, param count)`.
- Call sites: receiver kind (`implicit` / `this` / `Super` / `Class::` / other object), argument count, **condition-only world set at the call site**, and whether inside a lambda.
- Function references: `&AClass::Fn`, `GET_FUNCTION_NAME_CHECKED`, `BindUFunction("Fn")`.
- Header method declarations: `virtual`/`override`/`static`, min/max parameter counts (default args), `UFUNCTION` specifiers.

**Resolution (`CallGraph`):**
- `implicit`, `this->`, `Super::`, and `Class::` calls walk the indexed inheritance hierarchy following C++ name hiding. Overloads are filtered by argument count and default parameters; remaining ambiguity is attributed to all candidates (over-approximation).
- Calls on other objects (`Obj->Fn()`) lack type info, so they are attributed to all project functions matching name and compatible parameter count, with that fact noted in the result.
- RPC wrapper calls act as **network boundaries**: caller context does not propagate across them, and `_Implementation` retains its RPC entry rule.
- Direct self-recursion adds no new information and is skipped.

**Propagation:**
- Starts from functions with entry rules (RPC, RepNotify, GameMode) and propagates up to `maxDepth` (default 4, configurable 1–5).
- A function's inferred context is the **union of all known call-site contexts**.
- Functions stay Unknown with explicit reasons in any of these cases:
  - Caller has unknown entry context (unless call-site conditions narrow it)
  - Call inside a lambda
  - Function exposed to Blueprint / console
  - Virtual function override
  - Function bound to a Delegate, Timer, or function pointer
  - Constructors and destructors
  - Exceeds max call depth
  - Cycle with no entry point
- Inferred results always have **Low** confidence and show clickable call-site links plus the warning `"Callers from other modules, engine, or Blueprint are outside analysis scope"`.
- **Call-site context** is shown on the caller's line; **function context** is shown as `"Inferred from N known call site(s)"`.

**Caching and incremental updates:**
- Per-file summaries are cached by `(mtime, size)`. Two-pass scan: first collect all header facts to build the class hierarchy, then build call summaries.
- Edited files apply via overlay. Other open editors are notified **only when call structure changes** (not on mere line shifts).
- Propagation results are cached by `(index generation, current file summary, depth)`.
- All work runs on background threads with a 350 ms edit debounce; call-graph inference can be disabled or depth-limited in settings.

**Measurements (local machine):**

| Project | Files / Functions / Call sites | Timing | Inferred Results |
|---|---|---|---|
| Lyra (`Source` + `Plugins`) | 707 / 3,264 / 13,247 | Parse 198 ms, summary 96 ms, graph 36 ms, propagation 38 ms | Known 25 (Server 20, Both 4, Client 1), Unknown (with reason) 2,914 |
| Blaster | 29 / 82 / 363 | < 100 ms total | Known 6 |
| ActionRoguelike | 63 / 107 / 464 | < 100 ms total | Known 0 (mostly overrides, Delegates, Blueprint paths) |
| IDE pipeline, Lyra `LyraCharacter.cpp` | 707 files | 2.2 s from open to full index; 390–500 ms from edit to update (including 350 ms debounce) | |

**Accuracy spot-check:** 10 inferred functions (7 from Lyra, 3 from Blaster) were independently verified via `grep`. All 10 matched the graph's exact caller sets and intended network contexts:
- Blaster `UCombatComponent::EquipWeapon` → Server (called only from `HasAuthority()` branches and Server RPCs).
- Lyra `StartExperienceLoad` → Both (called from server paths and `OnRep_CurrentExperience`).

Because the sample is small, this supports high precision rather than proving completeness. Recall is intentionally conservative, since most functions are reached through engine overrides (`BeginPlay`/`Tick`) or Delegates.

**Limitations:**
- Without type resolution, calls on other objects over-approximate by name.
- Overloads with identical parameter counts are merged.
- Templates, macro-generated calls, and calls through returned objects are not resolved.
- External callers (engine / other projects) are invisible.
- Call-site line numbers shown in other editors may not refresh until call structure changes.

---

## 9. v0.3.0: GAS Execution Policy Analysis

### 9.1 Facts Verified Against UE 5.8 Source

| Fact | Source |
|---|---|
| Policy enum values: `LocalPredicted=0`, `LocalOnly`, `ServerInitiated`, `ServerOnly` | `GameplayAbilityTypes.h:59-76` |
| `NetExecutionPolicy` is `UPROPERTY(EditDefaultsOnly)`, so Blueprint subclasses can override it | `GameplayAbility.h:713-715` |
| `UGameplayAbility`'s constructor does not assign it; UObject memory is zero-initialized, so the **actual C++ default is `LocalPredicted`** | `GameplayAbility.cpp` constructor |
| Engine class defaults: `UGameplayAbility_Montage` = `ServerInitiated`, `UGameplayAbility_CharacterJump` = `LocalPredicted` | `GameplayAbility_Montage.cpp:19`, `GameplayAbility_CharacterJump.cpp:17` |
| If not locally controlled and `LocalOnly`/`LocalPredicted`, calls `ClientTryActivateAbility`. If non-authoritative and `ServerOnly`/`ServerInitiated`, calls `CallServerTryActivateAbility` | `UAbilitySystemComponent::TryActivateAbility` |
| Execution-side check (`NetMode` from PlayerController role, falling back to Avatar role) and `ActivationInfo(OwnerActor)` setup | `InternalTryActivateAbility` (`…Abilities.cpp:1735-1870`) |
| Client `LocalPredicted` activation calls `SetPredicting`; server confirmation calls `ConfirmActivateSucceed` → `Confirmed` | `…Abilities.cpp:1932`, `:2411-2430`, `GameplayAbility.cpp:1033` |
| `ServerInitiated` runs on server first, then on client via `ClientActivateAbilitySucceed` as `Confirmed` (no prediction) | `…Abilities.cpp:2405-2440` |
| GameplayEvent path: `HandleGameplayEvent` → `TriggerAbilityFromGameplayEvent` → `InternalTryActivateAbility` (same policy check) | `…Abilities.cpp` |
| `ActivateAbilityFromEvent` is Blueprint-only (`K2_ActivateAbilityFromEvent`); C++ overrides `ActivateAbility` | `GameplayAbility.h:567` |

### 9.2 Model Extension (Extending the Existing Engine, Not a Rewrite)

- Tracks an **`ActivationMode` set** (`ModeSet`: `Authority` / `NonAuthority` / `Predicting` / `Confirmed` / `Rejected`) alongside the world set (`process × actor role`).
  - Narrowed only when GAS conditions refer to *this ability's current activation* (`&ActivationInfo`, `CurrentActivationInfo`, `K2_HasAuthority`, `GetCurrentActivationInfo()`).
  - An empty set indicates a contradiction and resolves to Unknown (e.g., `!HasAuthority(&ActivationInfo)` in a `ServerOnly` ability).
- **Actor Authority, GAS Activation Authority, local control, and prediction state** remain separate properties. Server/Client/Both is strictly a presentation summary.
- **`PredictionKey` is never used to infer execution side**, because the server also holds the client's prediction key. Conditions like `GetActivationPredictionKey().IsValidKey()` are ignored (verified by tests).

| Policy | `possible` | `typical` | `ActivationMode` | Function Result (`ActivateAbility`) |
|---|---|---|---|---|
| `LocalPredicted` | ALL | Server + Client Proxy | Authority, Predicting, Confirmed, Rejected | **Both** (Medium; Low if default or Abstract) |
| `ServerInitiated` | ALL | Server + Client Proxy | Authority, Confirmed, Rejected | **Both** |
| `ServerOnly` | Server + (edge case: client-authoritative Avatar with no PlayerController) | Server | Authority | **Server** (Medium) |
| `LocalOnly` | Unconstrained | — | Authority, NonAuthority | **Unknown** (depends on local controller; evidence still shown) |

- Policy origin walks the class hierarchy: top-level constructor assignment sets the policy; if absent, engine default applies.
  - Conditional assignments, assignments outside constructors (runtime changes), or conflicting assignments produce **Undetermined (Unknown)**.
- Confidence cap: explicit C++ constructor assignment → Medium; default value, `UCLASS(Abstract)`, or possible Blueprint override → Low (potential Blueprint override is always noted under `"Not determined"`).
- Branch labels: `"GAS activation authority branch"`, `"Predicted activation path"` (`LocalPredicted` false branch), `"Client confirmed activation"` (`ServerInitiated` false branch).

### 9.3 Activation Paths and Call Graph

- The following calls are recorded as **GAS activation boundaries** (not propagated like ordinary calls, and not linked by name to project `ActivateAbility` overrides):
  - Direct: `TryActivateAbility`, `TryActivateAbilityByClass`, `TryActivateAbilitiesByTag`, `InternalTryActivateAbility`, `GiveAbilityAndActivateOnce`, `ActivateAbility`, `CallActivateAbility`
  - Event: `SendGameplayEventToActor`, `HandleGameplayEvent`, `TriggerAbilityFromGameplayEvent`
- Requests are categorized as Direct / Via RPC (`VIA_RPC`) / GameplayEvent.
  - Caller context is computed from the call graph and call-site conditions.
  - `X::StaticClass()` arguments link to the target ability and its subclasses under `"Activation paths"` in the detail popup.
  - Engine behavior per policy (forwarding to server, `ClientTryActivateAbility`, predicted execution, etc.) is explained.
  - Handle/tag requests and event requests are not linked; their counts appear under `"Not determined"`.
- `ActivateAbility` policy rules act as call-graph roots (e.g., `LocalPredicted ActivateAbility → FireWeapon(Both, Low) → ApplyDamage`).
  Calls inside a `HasAuthority(&ActivationInfo)` branch propagate separately as Server (Low) without merging server and predicted paths.
- `LocalOnly` and undetermined policies do not constrain side, so functions called from them remain Unknown with reasons shown.
- `ActivationMode` does not propagate across the call graph (known limitation).

### 9.4 Real-Project Verification

| Project | Result | Independent Verification (`grep`) |
|---|---|---|
| Private GAS Project | All 9 abilities had no C++ assignment → default `LocalPredicted` (Low). 4 `ActivateAbility` definitions. `TryActivateAbilityByClass` passed a variable (`WeaponSubAbilityClass`), so left unlinked. Request inside `HasAuthority(&CurrentActivationInfo)` classified as Server. | 0 `NetExecutionPolicy` assignments, 4 definitions matched, confirmed line 139 lies inside that branch. |
| Lyra | 8 policies: `ServerInitiated` (`GamePhase`, `Death`, `Reset`), `LocalPredicted` (`Base`, `Interact`, `Jump`, plus subclasses `FromEquipment`, `RangedWeapon`). 6 `ActivateAbility` definitions. Abstract classes Low; `Reset` and `RangedWeapon` Medium. | All 6 assignment lines/values matched. Comparisons on lines 453/454 not misread as assignments. Abstract flags matched. |

**Performance (Lyra, 707 files):**
- Call summary: 96 → 113 ms; graph: 36 → 45 ms; propagation: 38 → 51 ms.
- IDE edit-to-update latency: 391–508 ms (including 350 ms debounce), matching v0.2.0.
- Projects without GAS incur negligible overhead (empty policy index, single set lookup per call).

### 9.5 Limitations (v0.3.0)

- **Blueprint subclass overrides cannot be seen from C++ alone**, capping confidence at Medium/Low (addressed in v0.4.0 via Unreal Editor extraction, §10).
- ASC Owner/Avatar replication, ownership, and PlayerController presence are not analyzed (`typical` assumes standard setup).
- Ability trigger tags are not matched against GameplayEvent tags; handle-based activations are not linked.
- `AbilityTask` and Delegate callbacks remained Unknown in v0.3.0 (verified paths added in v0.4.0, §10).
- `InstancingPolicy`, `NetSecurityPolicy`, and `bServerRespectsRemoteAbilityCancellation` are not analyzed statically.
- IDE tests ran on headless IntelliJ IDEA 2025.3.1; **live Rider UI behavior (tooltips, popups, clicks) requires manual confirmation.**

---

## 10. v0.4.0: Blueprint Policy Extraction & AbilityTask / Delegate Callbacks

### 10.1 Phase 1 Research: How to Read Blueprint Policies

| Option | Pros | Cons | Decision |
|---|---|---|---|
| Add an Editor plugin to the game project | Full C++ API access | Modifies project, requires C++ build per project | Rejected (no project modification) |
| Custom C++ Commandlet | Fast | Same build/distribution burden | Rejected |
| **Python commandlet** (`UnrealEditor-Cmd -run=pythonscript`) | Built into engine, zero build, zero project edits | Editor startup time (8–40 s) | **Adopted** |
| Editor Utility Widget / Blueprint | Runs in Editor UI | Adds asset to project, requires user to open Editor | Rejected |
| Direct `.uasset` parsing | No Editor needed | Serialization format changes across engine versions; must reimplement CDO inheritance/delta resolution | Avoided as required |

Facts verified against UE 5.8 source:

| Fact | Source |
|---|---|
| `UPythonScriptCommandlet` runs `-Script=` either as a file path (if `.py`) or by module name on `sys.path` | `PythonScriptCommandlet.cpp`, `PythonScriptPlugin.cpp` (`RunFile`) |
| `-EnablePlugins=` activates plugins not enabled in `.uproject` without editing `.uproject` | `PluginManager.cpp:1546` |
| `UE_PYTHONPATH` directories are added to `sys.path` | `PythonScriptPlugin.cpp:1281` |
| `get_editor_property` reads `CPF_Edit` (including `EditDefaultsOnly`) properties; `NetExecutionPolicy`, `InstancingPolicy`, `NetSecurityPolicy`, and `ReplicationPolicy` are all `EditDefaultsOnly` | `PropertyAccessUtil.cpp:425`, `GameplayAbility.h:690-719` |
| `AssetRegistryHelpers.get_derived_class_asset_data` finds unloaded Blueprint subclasses; `get_derived_class_names` also finds native classes | `AssetRegistryHelpers.cpp:276`, `IAssetRegistry.h:664` |
| `-SCCProvider=None` disables source control integration without saving settings | `SourceControlSettings.cpp:58`, `SourceControlModule.cpp:237` |
| Flags preventing writes to the game project: `-nowrite` (no config writes), `-NoAssetRegistryCacheWrite`, Python restrictive mode (skips pip setup), `[LogFiles]` override (prevents old-log purging), `UE_SKIP_UBT_SDK_SETUP=1` (skips AutoSDKInfo) | `ConfigCacheIni.cpp:1321`, `AssetDataGatherer.cpp:206`, `PythonScriptPlugin.cpp:1328`, `FileHelper.cpp:1287`, `TargetPlatformManagerModule.cpp:54` |
| `ABSLOG=` must be quoted if the path contains spaces; invalid values fall back to writing logs in the executable directory | `Parse.cpp:242`, `GenericPlatformOutputDevices.cpp:76` |

### 10.2 Extraction Module (Decoupled from Rider Plugin)

- **Script:** `src/main/resources/uncv/uncv_extract_gas_policies.py` (read-only).
  - Loads generated classes of Blueprint `UGameplayAbility` subclasses and reads their CDO values.
  - Never saves or modifies any asset.
- **Invocation:** `Tools > Unreal Net Context > Extract Blueprint GAS Policies (Unreal Editor)`.
  - Runs as a cancelable background task (terminates the process tree) with a 20-minute timeout.
  - Engine resolution order:
    1. Path configured in plugin settings
    2. `.uproject`'s `EngineAssociation`: GUID via `HKCU\Software\Epic Games\Unreal Engine\Builds`, or version via `LauncherInstalled.dat` / `HKLM`
    3. An enclosing engine source tree
- **Storage:** `<IDE system dir>/unreal-net-context-visualizer/blueprint-policies/<project>-<hash>.json`.
  - One file per project, atomically replaced (`.tmp` → move).
  - Creates nothing inside the game project.
- **JSON schema (schema 1, `source = "editor-cdo-extraction"`):**
  - Per Blueprint: asset path, generated class, direct parent / native parent class, Blueprint parent chain
  - Four policies: Net Execution, Instancing, Net Security, Replication
  - Parent values and override flags
  - `.uasset` size and modification time
  - Native class CDO values, extraction timestamp, engine version, error list
- **Incremental updates:** Passes previous output via `UNCV_PREV`. Skips loading and reuses a Blueprint entry if both hold:
  - File size and mtime match for the Blueprint and all its Blueprint ancestors
  - Native parent CDO values match

  Measured: Private GAS Project reused all 8 Blueprints in 9.5 s (mostly editor startup).
- **Staleness detection (Rider, background):**
  - If a recorded `.uasset`'s size/mtime changes or the file is deleted, marks that Blueprint and its derived Blueprints stale.
  - Counts other `.uasset` files modified under `Content/` or `Plugins/` since extraction (possible new Blueprints), excluding external-actor level folders.
  - Flags data belonging to a different `.uproject`.
  - Re-checks immediately on VFS events, and otherwise at most once every 60 seconds.
  - Stale data lowers confidence to Low and displays `"outdated"`.
  - Auto re-extraction is configurable and off by default (since it launches the Editor process).
- **When data is absent or disabled:** Falls back identically to v0.3 C++ static analysis (verified by tests).
- **Project file impact (measured):** With all read-only options applied, mtimes of every file in `Content`, `Source`, `Saved`, `Intermediate`, and `DerivedDataCache` were compared before and after extraction:
  - Both Private GAS Project and Lyra showed **0 modified files**.
  - Before adding those flags, `Saved/Config` ini files, `CrashReportClient` folders, `Saved/Logs`, `Intermediate/PipInstall`, and `CachedAssetRegistryDiscovery.bin` were touched—which motivated each flag.
  - If the IDE system path contains spaces, logs are directed to `%TEMP%` or an 8.3 short path; if neither works, falls back to `Saved/Logs` with a user notification.
  - **Remaining external side effect (outside project & engine):** `%LOCALAPPDATA%\UnrealEngine\Editor\UInteractiveToolsPresetCollectionAsset_DefaultCollection.json`.
    - The engine's `ToolPresets` plugin (`ToolPresetAssetSubsystem.cpp:21`) re-saves the default collection with identical content on editor shutdown, updating its mtime.
    - Cannot be disabled (`-DisablePlugins=ToolPresets` is ignored due to dependent plugins, verified empirically).
  - **Development note (early v0.4.0 runs before read-only flags were added):** Earlier prototype runs generated temporary `Saved/Config`, `CrashReportClient`, `Saved/Logs`, `Intermediate/PipInstall`, asset registry cache, engine recent-project `LastOpenTime`, UBT `Trace*.uba`, and space-path logs in engine `Binaries/Win64`. Newly created folders/logs were cleaned up; no source or asset files were ever modified.

### 10.3 Policy Composition Rules

Code inside a C++ class `C`'s `ActivateAbility` can run on instances of:
- `C` itself (excluded if `UCLASS(Abstract)` and Blueprint subclasses were extracted)
- C++ subclasses of `C` (added in v0.4; v0.3 checked only `C`)
- Extracted Blueprint subclasses (including multi-level Blueprint inheritance)

The resulting policy semantics are combined by union (`possible` / `typical` / `ActivationMode`). Multiple policies display as `ServerOnly | LocalPredicted`; if any policy is `LocalOnly`, execution side is unconstrained (Unknown).

| Situation | Confidence Cap |
|---|---|
| No Blueprint data | Same as v0.3 (explicit Medium; default/Abstract Low; `"Blueprint may override"` under Not determined) |
| Fresh data + native CDO matches C++ analysis | Medium (upgrades default from Low → Medium because CDO confirms it) |
| Stale data / new content detected | Low |
| Native CDO ≠ C++ static analysis | Low; includes both values and notes likely causes (e.g., stale compiled binaries) |

Example: If a C++ `ServerOnly` ability is overridden to `LocalPredicted` in Blueprint, the result changes from Server (Medium) to Both, eliminating the false Server indicator (verified by tests).

### 10.4 AbilityTask Callbacks (6 Types Verified Against UE 5.8 Source)

Shared guarantees:
- Tasks are created via static factories (`NewAbilityTask`) and do nothing until `ReadyForActivation()` calls `Activate()` in the same process (`GameplayTask.cpp:56`).
- Their delegates broadcast only when `ShouldBroadcastAbilityTaskDelegates()` (ability active) holds (`AbilityTask.cpp:197`).
- None of the 6 types enable `bSimulatedTask`, so they do not replicate to another machine.

| Task (Factory) | Delegate | Broadcast Location | Execution Condition |
|---|---|---|---|
| `WaitGameplayEvent` (`WaitGameplayEvent`) | `EventReceived` | `AbilityTask_WaitGameplayEvent.cpp:58` | Target ASC receives the event in this process (local call) |
| `PlayMontageAndWait` (`CreatePlayMontageAndWaitProxy`) | `OnCompleted` / `OnBlendedIn` / `OnBlendOut` / `OnInterrupted` / `OnCancelled` | `…PlayMontageAndWait.cpp:45-193` | Montage played in this process finishes, blends, or is interrupted/cancelled |
| `WaitTargetData` (`WaitTargetData`, `WaitTargetDataUsingActor`) | `ValidData` / `Cancelled` | `…WaitTargetData.cpp:244-353` | Locally controlled instance: target actor produces data. Server instance: client data arrives. Some `Cancelled` paths skip active check |
| `WaitDelay` (`WaitDelay`) | `OnFinish` | `…WaitDelay.cpp:47` | Timer in this World |
| `WaitInputPress` / `WaitInputRelease` | `OnPress` / `OnRelease` | Respective `.cpp:43` | Local input, or server instance receiving replicated client input event |

Analysis rules:
- Tracks `T* Task = UAbilityTask_X::Factory(...)` (including `auto*` and member assignments) within the same function.
- `Task->Delegate.AddDynamic(this, &C::F)` → uses the **`Task->ReadyForActivation()` call site's context** as `F`'s caller, never the binding site.
- Examples:
  - Activated in `LocalPredicted` `ActivateAbility` → Both
  - Activated inside `if (HasAuthority(&ActivationInfo))` → Server
  - `ServerOnly` ability → Server
  - All are Low confidence with link quality `"verified"`.
- Remains Unknown with explicit reasons when:
  - `ReadyForActivation` is not found in the same function
  - Delegate name is not in the catalog
  - Task is outside the catalog (e.g., `WaitAttributeChange` or custom project tasks)
- `ActivationMode` can change by callback time (`Predicting` → `Confirmed` / `Rejected`), so it does not propagate into callbacks.

### 10.5 General Delegates / Timers / Lambdas

- **Binding APIs:** `AddDynamic`, `AddUniqueDynamic`, `BindDynamic`, `AddUObject`, `AddLambda`, `AddWeakLambda`, `AddSP(Lambda)`, `AddRaw`, `AddUFunction`, `AddStatic`, `Bind*`, plus value factories `Create*` and `Delegate.Add(FDelegate::Create…)`.
- **Invocation:** `Broadcast`, `Execute`, `ExecuteIfBound`.
- **Delegate identification:** Resolves receiver type in order, then locates the member declaration along its class hierarchy as **`DeclaringClass::Member`**:
  1. `this` / implicit receiver
  2. Local variable declarations (`T*`, `auto* = Cast<T>`, `NewObject<T>`)
  3. Function parameters
  4. Member variables of the current class (including `TObjectPtr<T>`)
- **Linking:** All `Broadcast`/`Execute` sites of the same delegate are unioned as callers of the callback.
  - Broadcasts with unknown receiver type are also included if the member name matches (conservative over-approximation, marked `"name-matched"`).
- **Remains Unknown when:**
  - Receiver object cannot be identified (function return value, untyped expression)
  - Engine or plugin delegate (e.g., `OnComponentBeginOverlap`)
  - `UPROPERTY(BlueprintCallable)` delegate (Blueprint may broadcast it)
  - No `Broadcast`/`Execute` found
  - Local delegate escapes to another function
- **Timers:** Function references, `FTimerDelegate::Create…`, lambdas, or local delegates passed to `SetTimer` / `SetTimerForNextTick`.
  - `FTimerManager` belongs to the calling World, so the **`SetTimer` call site's context** becomes the callback's context.
- **Local delegates:** `FSimpleDelegate D; D.BindUObject(...); D.ExecuteIfBound();` executed within the same function uses the execution site as caller.
- **Lambdas are separate graph nodes** (`lambda #n in Class::Fn`):
  - Never inherit their definition site's context.
  - Receive context only when passed to a Timer or traceable Delegate.
  - Otherwise Unknown (`AsyncTask`, STL algorithms, stored callbacks, etc.).
- **Object lifetime:** UObject bindings are skipped if the target is destroyed, while raw/lambda bindings do not check lifetime. Lifetime can prevent a callback from running, but cannot move it to another machine, so it does not change context and is noted under Limits.
- **Binding is registration only:** Reachability/triggering of the callback is not analyzed; results answer *"if called, where?"*.

### 10.6 Call Graph Integration

| Edge Kind | Handling | Evidence Shown |
|---|---|---|
| Direct Call | Unchanged | Call site |
| RPC | Boundary (implementation uses RPC rule) | — |
| GAS Activation | Boundary (`ActivateAbility` uses policy rule) | Activation paths |
| AbilityTask Callback | `ReadyForActivation` site → callback | Binding site, activation site, broadcast condition (`verified`) |
| Delegate Callback | `Broadcast`/`Execute` site → callback | Binding site, invocation site (`resolved` / `name-matched`) |
| Timer Callback | `SetTimer` site → callback | Binding site, reason (`resolved`) |
| Unknown Indirect | Forces callback to Unknown | Reason |

- All callback results have Low confidence, matching other inferred results.
- Core Server / Client / Both / Unknown world-set semantics remain unchanged; new edges simply add callers to the caller set.

### 10.7 UI

- **Hover tooltip (compact):** Context, confidence, Policy, policy source badge (`[C++]` / orange `[C++ + BP]` / `[C++ + BP, outdated]`), key condition, and `"Static analysis"`. Callbacks show `"Callback: …"` as the key condition.
- **Detail popup:**
  - `"NetExecutionPolicy — C++ static analysis"`
  - **Orange** `"Blueprint classes — Unreal Editor CDO extraction (not runtime)"`: Blueprint name, override flag, parent chain, asset path, stale status
  - Policy origin and Blueprint data status (fresh / OUTDATED, extraction timestamp, engine version)
  - `"Callback paths (AbilityTask / delegate / timer)"`: clickable binding and invocation site links
  - Not determined, Limits
- Default display filters (Server, Client, conditional Authority on; Both, Unknown off) and gutter placement are unchanged.

### 10.8 Tests

- **Engine: 47 tests (31 existing + 16 new):**
  - `BlueprintPolicyTest` (8): JSON parsing, Blueprint inheriting C++ default, Blueprint overriding `ServerOnly`, Abstract + multi-level Blueprint inheritance, multiple Blueprints deriving from one C++ class, missing data, modified Blueprint & child staleness propagation, other modified content, CDO mismatch
  - `IndirectCallTest` (8): `WaitGameplayEvent`, `PlayMontageAndWait` (multiple delegates), `WaitTargetData`, `WaitDelay` (member task), `ServerOnly` + `WaitInputPress`, task inside Authority branch, missing `ReadyForActivation`, uncataloged task & delegate, `AddDynamic` / `AddUObject` / `AddLambda` / `Broadcast` / `ExecuteIfBound`, 3 Timer variants, `BlueprintCallable`, missing Broadcast, unknown receiver, parameter receiver, ensuring binding site is not used
- **IDE: 29 tests (IntelliJ IDEA 2025.3.1 headless):**
  - 24 existing
  - `BlueprintIdeTest` (3): override removes Server bar, `.uasset` modification shows outdated + Low confidence, deleting data or disabling setting reverts to C++ analysis
  - `IndirectIdeTest` (1): Task and Timer callback bars and popup contents
  - 1 opt-in real-project test: end-to-end extraction with a real UE installation
  - Passed 3 consecutive full runs. Fixed an order-dependent race condition in `BlueprintPolicyService` where a reload triggered during a freshness check could be dropped.
- **3 existing regression test expectations were intentionally updated** for v0.4 semantics:
  - A `SetTimer` lambda inside a Server RPC is now Server (Low).
  - The Unknown reason message for engine delegate (`OnHit`) bindings changed.
  - The "hidden range does not bridge bars" test switched to an `AsyncTask` lambda (which remains Unknown).
  - "Stays Unknown" coverage was preserved by adding an `AsyncTask` lambda case.

### 10.9 Real-Project Verification

**Blueprint extraction (via plugin runner with real UE):**

| Project | Engine | Blueprint Abilities | Overrides Found | Duration |
|---|---|---|---|---|
| Private GAS Project | UE 5.8 source build (resolved via registry GUID) | 8 | `GA_Death`: `LocalPredicted` → `ServerInitiated` | 8.4–10 s |
| Lyra | Launcher UE 5.8 (resolved via `LauncherInstalled.dat`) | 43 (including GameFeature plugins) | `GA_Weapon_AutoReload` → `LocalOnly`, `GA_SpawnEffect` → `ServerInitiated`, 2 `GAB_ShowWidget_*` → `LocalOnly` | 18 s |

- **Static C++ policy analysis vs. extracted native CDO (`gradlew :engine:policycheck`):** Private GAS Project 12/12, Lyra 11/11 matched (including 3 engine classes each), validating v0.3's static C++ analysis against real CDOs.

**Comparison against v0.3.0 (`gradlew :engine:compare`):** Ran the v0.3.0 release jar and the current engine over identical source trees and compared every line:

| | Private GAS Project (93 files) | Lyra (707 files) |
|---|---|---|
| **Server ↔ Client inversions (potential false positives)** | **0** | **0** |
| Unknown → Server/Client (newly resolved) | 1 region | 8 regions |
| → Manually verified against source (semantic accuracy) | 1/1 correct (`SetTimer` inside `HasAuthority()`) | 8/8 correct (Delegates broadcast by GameMode, Timers in Authority branches, Timers set in GameMode) |
| Unknown → Both | 6 (Task callbacks in `LocalPredicted` abilities) | 1 (Timer) |
| Became more conservative | 0 | 2 (`ULyraGameplayAbility` → Unknown due to `LocalOnly` Blueprint subclass; Server context + `NM_Client` contradiction → Unknown) |
| Confidence changes | 7 (Both Low → Medium, confirmed by CDO) | 3 |
| Parser improvements | — | Newly parsed 6 inline functions in headers with `DECLARE_EVENT(...)` lacking a trailing semicolon (Unknown) |

**Parsing recall vs. semantic precision:**
- Binding/timer call sites found via `grep`: Private GAS Project 35, Lyra 173. Recorded binding facts: 36 and 180 (including `Create*` assigned to local delegates).
- Connected to execution contexts:
  - Private GAS Project: AbilityTask 13, Timer 15, Delegate 3
  - Lyra: Timer 22, Delegate 45
- Remaining entries stay Unknown with reasons:
  - Private GAS Project: unknown receiver 2, engine delegate 2, escaped local delegate 1
  - Lyra: unknown receiver 66, engine delegate 29, escaped local delegate 12, no Broadcast found 5
- Every newly resolved Server/Client judgment was checked directly against source (9/9 accurate). Sampled unresolved bindings (engine overlap delegates, UI buttons, returned delegates) were confirmed to be genuinely Unknown.

### 10.10 Performance

- **Full engine analysis:** Lyra (707 files) v0.3 403 ms → v0.4 454 ms; Private GAS Project 193 → 154 ms (within JIT variance), measured back-to-back in the same JVM.
- **IDE (IntelliJ IDEA headless, real projects):**
  - Lyra edit-to-update: 391–526 ms (including 350 ms debounce; v0.3 was 391–508 ms)
  - Private GAS Project re-analysis: 27–30 ms (measured without editing read-only files)
- **Blueprint data load + staleness check (including Content folder scan):** Lyra 63 ms, Private GAS Project 81–85 ms. Runs on a background thread, never on EDT.
- **Projects without Blueprint data:** Checks file existence only; zero policy-composition cost when GAS is absent.
- **Measurement discipline:** Game projects were never modified during benchmarks; edits occurred only in memory documents and were reverted on teardown. Read-only files were never edited.

### 10.11 Limitations

- **Blueprint values reflect Editor CDO defaults only.** The analyzer does not observe:
  - Runtime mutations
  - Blueprint graph logic (`K2_ActivateAbility`, Blueprint Task nodes)
  - Which ability classes DataAssets actually grant at runtime
- **Extraction requires Unreal Editor.** The project's C++ Editor binaries must be built, and each run takes 8–40 seconds.
  - If binaries are older than C++ source, CDO and static analysis may diverge; mismatches are flagged and lowered to Low confidence.
- **Staleness checks compare file timestamps and sizes.** Detecting newly added Blueprint abilities requires re-extraction; until then, data is marked `"outdated"` at Low confidence.
- **AbilityTask support covers the 6 verified tasks only.** Custom project tasks and other engine tasks remain Unknown.
  - Tasks activated in another function or stored/passed across members remain Unknown.
- **Delegate receiver types are resolved only from declarations, parameters, and class members.** Return values (`GetFoo()->OnX`) and interfaces stay Unknown.
  - Broadcasts on delegates passed by reference, reflection calls, and engine/plugin broadcasts are not tracked.
  - Broadcasts on untyped receivers with the same member name are conservatively unioned.
- **Callback reachability is not analyzed** (event emission, input, target data arrival, object lifetime).
- **`ActivationMode` is not propagated into callbacks.**
- **Manual verification in live Rider is still needed.** Headless tests ran on IntelliJ IDEA and did not visually exercise the following in Rider:
  - Notifications, progress indicator, and cancel button
  - Tooltips and the orange Blueprint section in the detail popup
