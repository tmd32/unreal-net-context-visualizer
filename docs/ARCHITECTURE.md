# Unreal Net Context Visualizer — Phase 1 기술 검증 & 아키텍처

이 문서는 Phase 1(기술 검증) 결과, 선택한 아키텍처와 근거, 사용한 SDK API, 분석 모델, 현재 한계, 다음 단계를 정리한다.
모든 API 이름은 **설치된 Rider 2025.3.1(RD-253.29346.144)의 jar/dll에서 직접 존재와 시그니처를 확인**했고,
Unreal API 의미는 **로컬 UE 5.8 엔진 소스**에서 확인했다.

---

## 1. Phase 1 조사 결과

### 1.1 Plugin SDK / 빌드 도구

| 항목 | 사용 버전 | 근거 |
|---|---|---|
| 대상 IDE | Rider 2025.3.1 (`RD-253.29346.144`) | `product-info.json` |
| 빌드 플러그인 | IntelliJ Platform Gradle Plugin **2.19.0** | Gradle Plugin Portal 최신 릴리스 |
| Gradle | **9.8.1** (2.12.0부터 Gradle 9 필요) | services.gradle.org / 플러그인 CHANGELOG |
| JDK | Java 21 (Rider 번들 JBR 21.0.9 사용) | 253 빌드는 Java 21 요구 |
| Kotlin | 2.4.21 컴파일러, `apiVersion = 2.2` | Rider 2025.3 번들 stdlib 2.2.x에 맞춤 (`kotlin.stdlib.default.dependency=false`) |
| 플랫폼 의존 | `local("C:/Program Files/JetBrains/JetBrains Rider 2025.3.1")` | 설치본이 없으면 `rider(...) { useInstaller = false }` 로 대체 |

### 1.2 C++ 구문 정보에 접근할 수 있는가? (핵심 질문)

**Rider 프런트엔드(IntelliJ/Kotlin 쪽)에는 실질적인 C++ PSI가 없다.**

- `lib/modules/intellij.rider.cpp.core.languages.jar`에는 `CppLexer`, `CppParserDefinition`, `CppDummyBlock`,
  `CppDummyNode`만 있다. 즉 토큰과 중괄호 블록 수준의 "더미" 트리만 있다. 이 모듈은 `visibility="internal"`이라 서드파티가 쓰면 안 된다.
- 함수, if 문, 식 같은 의미 있는 C++ 트리는 **ReSharper C++ 백엔드(.NET)** 에만 있다.
  `lib/ReSharperHost/JetBrains.ReSharper.Cpp.dll`의 메타데이터를 직접 스캔해 다음 타입이 존재함을 확인했다.
  `JetBrains.ReSharper.Psi.Cpp.Tree.CppFile`, `IfStatement`, `CompoundStatement`, `ReturnStatement`,
  `BinaryExpression`, `UnaryExpression`.
- 하지만 이 어셈블리는 **`JetBrains.Rider.SDK` NuGet 패키지에 포함되지 않는다.** 별도 패키지
  `JetBrains.Psi.Features.Cpp.Src.Core`가 필요하다. JetBrains의 오픈소스 UnrealLink는
  `DotNetSdkForRdPlugins/Build/SubplatformReference.ReSharperCpp_RiderPlugin.Props`를 통해 이것을 참조한다.
  이 SDK 폴더는 Maven의 Rider SDK에만 있고, 설치본에는 없다.
- 백엔드 플러그인을 만들려면 다음이 모두 필요하다.
  - .NET 플러그인
  - rd 프로토콜 모델(Kotlin DSL에서 C#/Kotlin 코드 생성)
  - Rider 릴리스마다 다시 빌드(SDK가 `Wave [253.0.0.0]`에 고정됨)
  - 문서화되지 않은 C++ PSI API

### 1.3 에디터 확장 API 비교 (모두 Rider 2025.3.1 jar에서 확인)

| 방식 | API | 평가 |
|---|---|---|
| **거터 아이콘 열 오른쪽 끝 (현재 기본값)** | `GutterIconRenderer` + `Alignment.RIGHT`, 줄 단위 | 1.3.1 참조 |
| 텍스트 영역 오른쪽 독립 막대 (옵션) | `RangeHighlighter.setCustomRenderer(CustomHighlighterRenderer)`, `CustomHighlighterRenderer.paint(Editor, RangeHighlighter, Graphics)` | 에디터 텍스트 영역 안에서 원하는 위치에 그릴 수 있다. 에디터 전용 markup model에 붙으므로 Error Stripe, VCS 마커, 브레이크포인트와 공간을 공유하지 않는다. **구현했고 렌더링으로 검증했다.** |
| 거터 마커 (대안, 구현) | `RangeHighlighter.setLineMarkerRenderer(LineMarkerRendererEx)` + `Position.LEFT` | VCS 변경 마커는 `getLineMarkerFreePaintersAreaOffset()` 영역에 그린다(`LineStatusMarkerDrawUtil` 바이트코드에서 확인). `LEFT`는 줄 번호와 아이콘 영역 사이라 겹치지 않음을 테스트로 확인했다. |
| Code Vision | C++ Code Vision은 백엔드(`ICodeInsightsProvider`)가 구동 | 프런트엔드 단독으로는 C++ 파일에 붙이기 어렵다. 백엔드 플러그인 단계로 미룬다. |
| Inlay Hint | 프런트엔드 `InlayHintsProvider`는 PSI가 필요 | 같은 이유로 보류. `Editor.inlayModel`을 직접 쓰는 방법은 가능하지만 막대 방식이 요구사항에 더 맞다. |
| Error Stripe 재사용 | — | 요구사항대로 사용하지 않는다. 테스트에서 `errorStripeMarkColor == null`을 확인한다. |

### 1.3.1 거터 배치 조사: "형상관리 마커 바로 왼쪽" (2025.3 소스와 실측)

플랫폼 소스(`intellij-community` 태그 `idea/253.29346.138`의 `EditorGutterLayout`, `EditorGutterComponentImpl`, `LineStatusMarkerDrawUtil`)를
확인했다. New UI(2025.3 기본값)에서 거터 영역은 왼쪽부터 다음 순서로 배치된다.

```
annotations → line numbers → LEFT free painters → ICONS → gap → RIGHT free painters → FOLDING → EXTRA(=VCS 마커) → 1px → 코드
```

- VCS 변경 마커는 `EXTRA` 영역에 그려진다(`getGutterArea`: `getExtraLineMarkerFreePaintersAreaOffset() + 1 + 2`).
  **그 바로 왼쪽은 접기(fold) 열**이고, 폭은 접기 아이콘 폭과 같다(100% 배율에서 18px). 따라서 VCS 마커와 2~3px 간격으로
  붙이려면 접기 열 안에 그려야 하고, 그러면 접기 아이콘을 가린다. 요구사항 "접기 아이콘을 가리지 않는다"와 양립할 수 없다.
- 거터 폭을 예약하는 API인 `reserveRight/LeftFreePaintersAreaWidth`, `setRight/LeftFreePaintersAreaState`,
  `getExtraLineMarkerFreePaintersAreaOffset`는 모두 `@ApiStatus.Internal`이다. 게다가 이 API를 써도 공간은 접기 열의 **왼쪽**에 생긴다.
- `LineMarkerRendererEx.Position.RIGHT`의 폭은 New UI에서 `max(0, 내부 예약 폭)`이다. 즉 내부 API 없이 쓰면 **0px**이다.
- `Position.CUSTOM`은 거터 전체에 그릴 수 있지만 공간을 확보해 주지 않는다. 그래서 다른 요소와 겹치지 않는다는 보장이 없다.

**채택안 (공개 API만 사용):** 각 줄에 `GutterIconRenderer`를 붙이고 `Alignment.RIGHT`로 지정한 뒤, 아이콘이 막대를 직접 그린다.
- 플랫폼은 RIGHT 정렬 아이콘을 아이콘 열의 오른쪽 끝, 즉 접기 열 바로 앞에 놓는다(`processIconsRowForY`).
- 같은 줄의 다른 아이콘(브레이크포인트 등)과 겹치지 않도록 줄마다 배치를 계산해 준다.
- 스크롤, 접기, 줄 번호 표시 여부, 폰트 크기가 바뀌어도 정렬이 유지된다.
- 툴팁(`getTooltipText`)과 접근성 이름을 플랫폼이 기본으로 처리한다.
- 결과 순서: **줄 번호·거터 아이콘 → 네트워크 막대 → 접기 열 → VCS 마커 → 코드**

헤드리스 실측(New UI, 100%, `GutterIconPlacementTest`):

| | 브레이크포인트 | 네트워크 막대 | 접기 열 시작 | VCS 마커 |
|---|---|---|---|---|
| 줄 번호 표시 | 29–45 | **48–52** (4px) | 52 | 73–77 |
| 줄 번호 숨김 | 6–22 | **25–29** | 29 | 50–54 |

제약:
- 막대와 VCS 마커 사이에는 항상 접기 열(약 18px + 3px)이 있다. New UI에서 접기 화살표는 마우스를 올렸을 때만 보이므로 보통은 빈 열로 보인다.
- 아이콘은 줄 단위라서 soft wrap의 연속 줄이나 블록 인레이(예: Code Vision 줄)에서는 막대가 끊긴다.
- "Show gutter icons"를 끄면 아이콘 열과 함께 막대도 사라진다. 이 경우 설정에서 텍스트 영역 위치를 쓰면 된다.
- 막대가 처음 생길 때 아이콘 열의 폭이 생기면서 거터가 한 번 넓어질 수 있다.
- 다른 플러그인의 RIGHT 정렬 아이콘이 같은 줄에 있으면 서로 순서가 바뀔 수 있다. 겹치지는 않는다.

추가로 사용한 API: `GutterIconRenderer`(`Alignment.RIGHT`, `getTooltipText`, `getAccessibleName`, `DumbAware`), `EditorEx.PROP_FONT_SIZE`, `Editor.offsetToVisualLine(int, boolean)`, `Editor.visualLineToY(int)`, `ScrollingModel.addVisibleAreaListener`,
`Editor.addEditorMouseMotionListener`, `JBPopupFactory.createHtmlTextBalloonBuilder(String, Icon, Color, HyperlinkListener)`,
`EditorFactoryListener`(EP `com.intellij.editorFactoryListener`), `SimplePersistentStateComponent`, `BoundConfigurable` + Kotlin UI DSL,
`AppExecutorUtil.createBoundedApplicationPoolExecutor`, `VirtualFileManager.VFS_CHANGES`.

### 1.4 성능 측정 (엔진 단독, 이 PC)

| 대상 | 결과 |
|---|---|
| UE 5.8 `Runtime/Engine` + GAS 플러그인 | 헤더 2,580개 인덱싱 1.7초. `.cpp` 1,767개(38 MB)와 함수 46,337개 분석 1.9초. 최악 파일 27 ms. **파싱 실패 0** |
| Lyra + Blaster + ActionRoguelike | 파일 800개, 함수 2,923개, 0.35초. **실패 0** |

IDE 쪽 캐싱 전략:
- 입력 후 350 ms 디바운스를 둔다.
- EDT에서 문서의 불변 스냅샷(`immutableCharSequence`)을 떠서 백그라운드에서 분석한다. 끝났을 때 `modificationStamp`가 같을 때만 적용한다.
- 헤더는 (mtime, size)로 캐시한다. 반사 매크로가 없는 헤더는 파싱하지 않는다.
- 저장하지 않은 헤더 편집 내용은 overlay로 반영한다.
- VFS 이벤트가 오면 해당 헤더만 다시 스캔한다.
- 스캔 범위는 `.uproject`의 `Source/`와 `Plugins/`로 제한한다. 엔진 소스는 해당 모듈만 스캔하고, 루트당 최대 30,000개 파일까지만 본다.

---

## 2. 아키텍처 결정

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

**선택: 프런트엔드 플러그인과 자체 C++ 구조 파서 (MVP)**

1. 프런트엔드에는 쓸 수 있는 C++ PSI가 없다(1.2 참조).
2. 백엔드 PSI는 존재하지만 비용이 크다. 비공개 패키지가 필요하고, rd 모델을 만들어야 하고, Rider 버전마다 다시 빌드해야 한다.
   MVP를 안정적으로 배포하는 데 이 위험은 맞지 않는다.
3. 자체 파서는 정규식이 아니다. 렉서(주석, 문자열, raw string, 전처리기 처리)와 오류에 관대한 재귀 구조 파서,
   그리고 우선순위 기반 식 파서로 이루어진다.
4. 엔진은 IDE에 의존하지 않는다. 그래서 JUnit으로 빠르게 테스트할 수 있고, 대규모 실제 코드로 회귀 검증할 수 있다.
   나중에 `ParsedFile`이나 `UnrealSymbolIndex`를 백엔드 PSI 기반 구현으로 바꿀 수 있는 경계가 된다.
5. 플러그인은 `com.intellij.modules.platform`에만 의존한다. 그래서 Plugin Verifier에서 **Compatible**이 나오고,
   재시작 없이 켜고 끌 수 있다(Dynamic Plugin Eligibility 통과).

---

## 3. 분석 모델

### 3.1 실행 세계(World) 집합

코드가 실행될 수 있는 경우를 (프로세스 Net Mode × 이 액터의 Local Role) 6가지로 모델링한다.

| 기호 | 의미 |
|---|---|
| SA | Standalone (권한 보유) |
| DS | Dedicated Server (권한) |
| LS | Listen Server (권한) |
| CA | Client 프로세스인데 이 액터에 권한이 있음 (클라이언트가 스폰했거나 복제되지 않은 액터) |
| CAP | Client, Autonomous Proxy |
| CSP | Client, Simulated Proxy |

조건식 하나는 (참일 때 가능한 집합 T, 거짓일 때 가능한 집합 F)로 해석한다. 둘 다 **안전한 과대근사**다.
- `!`는 T와 F를 맞바꾼다.
- `&&`의 T는 T₁∩T₂, F는 F₁∪F₂다.
- `||`의 T는 T₁∪T₂, F는 F₁∩F₂다.
- 해석할 수 없는 항은 (전체, 전체)라서 아무것도 좁히지 않는다.

| 인식 대상 | T / F | 확인한 근거 (UE 5.8) |
|---|---|---|
| `HasAuthority()` | {SA,DS,LS,CA} / {CAP,CSP} | `Actor.h`: `GetLocalRole() == ROLE_Authority` |
| `GetLocalRole()`, `GetOwnerRole()`와 `ROLE_*` 비교(==, !=, <, <=, >, >=) | 역할별 집합의 합 | `ROLE_None` 비교는 일시적 상태라 해석하지 않음 |
| `GetRemoteRole()`와 `ROLE_*` 비교 | Remote가 Authority면 프록시, 그 외는 권한 측 | |
| `GetNetMode()`, `IsNetMode()`와 `NM_*` 비교 | 넷 모드별 집합 (`NM_Standalone < NM_DedicatedServer < NM_ListenServer < NM_Client`) | |
| `UKismetSystemLibrary::IsServer` / `IsDedicatedServer` / `IsStandalone` | T만 좁히고 F는 전체 | World가 없으면 false를 반환함 (`KismetSystemLibrary.cpp`) |
| `IsRunningDedicatedServer()` | {DS} / 전체 | 단일 프로세스 PIE에서는 false를 반환함 (`CoreMisc.h` 주석) |
| `IsNetSimulating()` | {CAP,CSP} / 전체 | `ActorComponent.h`: `GetIsReplicated() && GetOwnerRole() != ROLE_Authority` |
| GAS `HasAuthority(&ActivationInfo)`, `K2_HasAuthority()`, `ActivationMode == Authority` | {SA,DS,LS,CA} (typical: 서버) / 클라이언트 프로세스 | 별도 규칙. 8.1 참조 |
| GAS `IsPredictingClient()` / `IsForRemoteClient()` / `HasAuthorityOrPredictionKey()` | 8.1 참조 | `GameplayAbility.cpp:1943,1961,1999`, `AbilitySystemComponent.cpp:1977` |
| `IsOwnerActorAuthoritative()` | 권한 / 프록시 (ASC가 복제된다고 가정하며, 툴팁에 명시) | `AbilitySystemComponent.cpp`: `!bCachedIsNetSimulated` |
| `IsLocallyControlled()` 등 | **해석하지 않음** | Local Control은 Authority와 다른 개념이기 때문 |
| 프로젝트 고유 헬퍼(예: `IsServer()`) | **해석하지 않음** | 추측하지 않는다 |

**다른 객체의 역할**(`Other->HasAuthority()`)은 이 액터의 역할이 아니라 프로세스 정보로만 투영한다.
`!Other->HasAuthority()`는 클라이언트 프로세스를 뜻하고, `Other->HasAuthority()`에서는 아무 정보도 얻지 못한다.
단, `GetOwner()`, `GetOwningActor()`, `GetAvatarActorFromActorInfo()`는 같은 액터로 취급한다(컴포넌트와 어빌리티에서 흔한 패턴).

### 3.2 진입 규칙 (possible = 확실한 집합, typical = 의도·일반적 경우)

| 함수 | possible | typical | 최대 신뢰도 |
|---|---|---|---|
| Server RPC의 구현(`X_Implementation`, 또는 `Server="Name"` 값) | {SA,DS,LS} | 동일 | High |
| Server RPC의 `X_Validate` | {SA,DS,LS} | 동일 | High |
| Client RPC 구현 | 전체 | 클라이언트 | Medium (리슨 서버 호스트·소유자 없음·클라이언트 호출 예외를 툴팁에 표시) |
| NetMulticast 구현 | 전체 | 서버 + 프록시 | Medium ("모든 클라이언트에서 실행"이라고 가정하지 않음) |
| Remote RPC (UE 5.8 UHT `RemoteSpecifier` 확인) | 전체 | 전체 | Low |
| `ReplicatedUsing=OnRep_X`의 함수 | 전체 | 프록시 | Medium |
| `AGameModeBase`/`AGameMode`/`AGameSession` 파생 클래스의 멤버(인덱싱된 상속 체인 기준) | {SA,DS,LS} | 동일 | Medium |

RPC는 (클래스, 구현 이름)으로 찾는다. 인덱싱된 헤더의 상속 체인을 따라가므로 파생 클래스의 override도 찾는다.
그래도 못 찾으면 이름만으로 매칭하되, 신뢰도를 한 단계 낮추고 툴팁에 그 사실을 표시한다.

### 3.3 흐름 처리

- **if / else / else if, 중첩**: 분기마다 현재 상태에 T 또는 F를 교집합한다.
- **조기 탈출**: then 분기가 항상 빠져나가는 경우(`return`/`throw`/`break`/`continue`/`goto`)
  같은 블록의 나머지 문장을 F로 좁힌다(AFTER_GUARD 영역). else 분기만 빠져나가면 T로 좁힌다.
- **`case` / 레이블**: 점프로 가드를 건너뛸 수 있으므로 블록 진입 상태로 되돌린다.
- **람다**: 언제 실행될지 호출자가 정하므로 Unknown에서 다시 시작한다. 바깥 색상은 가린다.
- **`const` 지역 별칭**(`const bool bIsServer = HasAuthority();`)만 추적한다. 재할당될 수 있는 변수는 추적하지 않는다.
- **모순**(예: Server RPC 안의 `!HasAuthority()`)은 Unknown으로 표시하고 "이 맥락에서는 실행되지 않아야 함"이라고 알린다.

### 3.4 분류와 신뢰도

1. possible 집합이 한쪽(Server 또는 Client)으로 정해지면 그 쪽으로 분류한다.
   - Authority 사례만 남은 경우({…, CA})는 Server로 분류하되 **Medium**으로 낮추고 경고를 붙인다.
2. possible이 양쪽에 걸쳐 있으면, typical이 한쪽이면 그쪽으로 **Medium**, 아니면 Both로 분류한다.
3. possible과 typical이 서로 반대 쪽을 가리키면 Unknown으로 분류하고 "근거가 충돌함"이라고 표시한다.
   예: Client RPC 안의 `HasAuthority()` 분기.
4. 아무 근거도 없으면 Unknown("호출자에 따라 다름")이다. 기본 설정에서는 표시하지 않는다.

막대 모양으로 신뢰도를 나타낸다. 실선은 High, 점선은 Medium, 외곽선만 그린 것은 Low다.
툴팁에는 근거, 원본 위치(`MyActor.h:42`), 한계, 가능 세계 집합, 그리고 **"정적 분석이며 런타임 관측이 아님"** 을 표시한다.

---

## 4. 테스트

| 요구된 케이스 | 테스트 (`engine/src/test/.../NetContextAnalysisTest.kt`) |
|---|---|
| Server RPC | `server RPC implementation and validation` |
| Client RPC | `client RPC is client with medium confidence` |
| NetMulticast RPC | `multicast is both and splits by authority` |
| HasAuthority() true/false | `authority branches in a plain function` |
| GetNetMode() | `net mode and role conditions` |
| 중첩 조건문 | `nested conditions and else-if chains` |
| 조기 반환 | `early return guards`, `switch labels reset guards` |
| 일반 C++ 함수 / 양쪽에서 호출되는 공통 함수 | Unknown 유지 (`authority branches…`의 `Prepare()`, `After()`) |
| Local Predicted Gameplay Ability | `local predicted gameplay ability is not collapsed` |
| False positive 방지 | 다른 액터 권한, 비-const 별칭, `IsLocallyControlled`, 프로젝트 헬퍼, PIE의 `IsRunningDedicatedServer`, BlueprintNativeEvent의 `_Implementation`, 모순 분기 |

v0.2에서 추가한 테스트:
- `NetContextAnalysisTest`: GAS 규칙 2개
- `CallGraphTest`(6개): 서버/클라이언트 전용 함수에서의 직접 호출, 공통 함수, 여러 경로 병합, 재귀와 순환,
  오버로딩과 기본 인자, 가상 함수, Delegate·타이머·RPC 경계, 람다·Blueprint·깊이 제한 같은 분석 불가 경로, 다른 파일의 구현
- IDE 테스트: `DisplayFilterTest`(6개), `CallGraphIdeTest`(2개), `RealProjectBenchmarkTest`(직접 켜야 실행됨)

IDE 통합 테스트(`src/test/.../StripRenderingTest.kt`, `gradlew test -PtestPlatform=IC`)는 다음을 확인한다.
- 실제 EditorFactoryListener, 컨트롤러, 백그라운드 분석, 하이라이터로 이어지는 흐름
- 에디터를 이미지로 렌더링했을 때 오른쪽 가장자리의 픽셀 색상
- Error Stripe와 문서 markup model을 쓰지 않음
- 편집 후 재분석
- 거터 모드에서 아이콘·VCS 영역과 겹치지 않음
- 디스크에 있는 `.uproject`를 이용한 헤더↔cpp 교차 파일 RPC 해석

> 헤드리스 Rider는 .NET 솔루션 없이 시작할 수 없다(`RiderDefaultBackend`: "solution can't be null").
> 그래서 에디터 테스트는 **같은 2025.3.1 플랫폼의 IntelliJ IDEA**에서 실행한다. 에디터와 markup 구현은 플랫폼 공통 코드다.
> Rider 호환성은 Plugin Verifier(RD-253.29346.144: Compatible)로 확인했다.
> **실제 Rider GUI에서 수동으로 확인하는 일은 아직 하지 않았다.** 아래 체크리스트를 참고한다.

### Rider 수동 확인 체크리스트
1. `.cpp`를 열면 오른쪽 가장자리에 막대가 나오는지 확인한다. 이때 Rider 백엔드의 하이라이팅과 겹치지 않아야 한다.
2. Git 변경 마커, 브레이크포인트, 오류 스트라이프와 시각적으로 충돌하지 않는지 확인한다.
3. 가로 스크롤, 접기(folding), soft wrap, 파일 전환 후에도 위치가 맞는지 확인한다.
4. 막대 위에 마우스를 올리면 툴팁이 뜨는지, `Ctrl+Alt+Shift+N`(Explain Net Context at Caret)이 동작하는지 확인한다.
5. 설정(Tools → Unreal Net Context Visualizer)에서 위치를 바꿨을 때 거터 모드가 Rider의 거터 레이아웃에서 제자리에 그려지는지 확인한다.

---

## 5. 지원하지 않는 Unreal 실행 규칙 (현재)

- 호출 그래프는 v0.2에서 추가했다(8.3 참조). 결과는 항상 Low 신뢰도다. 엔진·Blueprint·리플렉션 호출자는 보지 못한다.
- `#if UE_SERVER`, `WITH_SERVER_CODE`, `UE_BUILD_SHIPPING` 같은 전처리 맥락을 해석하지 않는다. `#if/#else`는 첫 분기만 파싱한다(`#if 0`은 예외).
- `check(HasAuthority())`, `ensure()`, `checkf()`를 가드로 보지 않는다. Shipping 빌드에서는 제거되기 때문이다.
- `BeginPlay`, `PossessedBy`, `OnRep_Controller`, `PostLogin`, `ClientRestart` 같은 엔진 콜백별 맥락은 모델링하지 않는다.
  예외는 인덱싱된 헤더의 RepNotify와 GameMode 계열이다.
- `BlueprintAuthorityOnly`와 `BlueprintCosmetic`은 Blueprint 호출에만 영향을 주므로 무시한다.
- GAS: `NetExecutionPolicy`, Prediction Key, `AbilityTask`, `GameplayEvent`를 분석하지 않는다. 활성화 권한 계열 API만 인식한다(8.1).
- Delegate, 타이머, 함수 포인터, Blueprint 호출로 간접 실행되는 경우는 Unknown이다. 람다는 명시적으로 Unknown으로 리셋한다.
- 멤버 변수 캐시(`bIsServer` 멤버), 재할당 가능한 지역 변수, 함수 반환값을 통한 간접 조건은 추적하지 않는다.
- Relevancy, Dormancy, Replication Graph, Iris 등 "어떤 클라이언트가 받는가"는 모델링하지 않는다.
- 엔진 헤더는 프로젝트를 열었을 때 인덱싱하지 않는다. 그래서 엔진 RPC(`ServerMove` 등)의 override는 이름 매칭에 기대거나 Unknown이 된다.

## 6. 정적 분석의 한계

- 매크로를 전개하지 않는다. `if`나 `return`을 숨긴 사용자 매크로는 보이지 않는다.
- 타입과 이름을 해석하지 않는다. `HasAuthority`라는 이름은 엔진 API로 간주한다. 같은 이름의 무관한 함수가 있으면 오판할 수 있다.
  백엔드 PSI로 옮기면 해결된다.
- 템플릿 인스턴스화와 오버로드 해석을 하지 않는다.
- 한 PIE 프로세스 안의 여러 World에 대해, 다른 World 객체의 `GetNetMode()`를 구분하지 않는다.
- 결과는 "가능한 실행 세계의 근사"다. **실행이 관측되지 않았다고 실행 불가로 판단하지 않고, 확인할 수 없으면 Unknown으로 둔다.**

## 7. 다음 단계

**Phase 3 — 분석 고도화**
- 호출 그래프: 호출 지점마다 맥락을 수집해 "서버 경로 N곳, 클라이언트 경로 M곳에서 호출됨"을 *별도 근거*로 보여준다.
  함수 자체를 확정하지는 않는다. 가상 함수, Delegate, Blueprint는 "간접 호출: 분석 범위 밖"으로 명시한다.
- `UE_SERVER` / `WITH_SERVER_CODE` 영역, `check()`를 Low 신뢰도 근거로 추가한다. 멤버 별칭 추적도 추가한다.
- 백엔드 PoC: ReSharper C++ PSI(`JetBrains.ReSharper.Psi.Cpp.Tree`)와 rd 모델로 심볼을 해석한 결과를
  `ParsedFile` / `UnrealSymbolIndex` 구현으로 공급한다. 이름 기반 오판을 없애고 엔진 헤더 RPC를 해석하는 것이 목표다.

**Phase 4 — Unreal 고급**
- GAS: 어빌리티 생성자의 `NetExecutionPolicy = EGameplayAbilityNetExecutionPolicy::LocalPredicted` 같은 대입을 파싱한다.
  ServerOnly, LocalOnly, LocalPredicted, ServerInitiated를 구분한다. LocalPredicted는 "클라이언트 예측 실행과 서버 실행"을 두 개의 근거로 표시하고 하나로 합치지 않는다.
- PIE 런타임 연동: UE 에디터 플러그인이 `(파일, 함수, NetMode, World/Client 번호)`를 기록하고, Rider가 이를 읽어
  **별도의 얇은 "Observed" 막대**로 보여준다. 정적 결과를 덮어쓰지 않는다.

---

## 8. v0.2 변경 사항

### 8.1 GAS Authority 분석 (UE 5.8 소스로 검증)

| 소스 위치 | 내용 |
|---|---|
| `AbilitySystemComponent_Abilities.cpp:1869` | 활성화할 때 `ActivationInfo = FGameplayAbilityActivationInfo(ActorInfo->OwnerActor.Get())` |
| `GameplayAbilityTypes.cpp:158` | 생성자: **OwnerActor**의 `GetLocalRole() == ROLE_Authority`이면 `Authority`, 아니면 `NonAuthority` |
| `GameplayAbilitySpec.h:119` | 기본 생성자는 `Authority` |
| `AbilitySystemComponent_Abilities.cpp:1932` | 클라이언트의 LocalPredicted 활성화는 `SetPredicting`이므로 `Predicting` |
| `AbilitySystemComponent_Abilities.cpp:2409` | 서버 확인 뒤 클라이언트는 `SetActivationConfirmed`이므로 `Confirmed` |
| `GameplayAbility.cpp:1991` | `HasAuthority(&Info) == (Info->ActivationMode == Authority)` |

**결론.** GAS true 분기의 Possible Worlds에 `Client(Authority)`가 나오는 것은 실제로 도달 가능한 경우다.
다만 원인은 Actor Authority의 예외(클라이언트가 스폰한 액터)와 다르다. 다음 두 경우에만 해당한다.
- ASC의 OwnerActor가 그 클라이언트에서 권한을 갖는 경우
- ActivationInfo가 기본 생성되어 아직 활성화되지 않은 경우

그래서 다음과 같이 바꿨다.
- Actor Authority(`AuthorityKind.ACTOR`)와 GAS 활성화 권한(`AuthorityKind.GAS_ACTIVATION`)을 별도 규칙으로 분리했다. 툴팁의 한계 설명과 신뢰도 사유도 각각 따로 나온다.
- GAS true 분기는 possible = {SA,DS,LS,CA}, **typical = 서버**다. 결과는 Server(Medium)이고, 사유는 "GAS activation authority"다.
- GAS false 분기는 클라이언트 프로세스다. 결과는 Client(High)다.
- 인자가 하나인 `HasAuthority(x)`는 인자에 `ActivationInfo`가 있거나 클래스가 `UGameplayAbility` 파생일 때만 GAS 규칙을 쓴다. 나머지는 Unknown이다.
- 다른 어빌리티의 `Ability->HasAuthority(&Info)`는 프로세스 정보로만 투영한다. true는 정보가 없고, false는 클라이언트다.
- `IsPredictingClient()`가 true면 클라이언트다(OwnerActor가 프록시이고 로컬 제어). `IsForRemoteClient()`가 true면 권한 측이고 typical은 서버다.
  `HasAuthorityOrPredictionKey()`는 false일 때만 클라이언트로 좁힌다.

### 8.2 툴팁, 상세 팝업, 표시 필터

- **호버:** 컨텍스트, 신뢰도, 핵심 조건, "Static analysis"만 보여준다.
- **클릭(거터 아이콘의 `getClickAction`, 다른 위치에서는 마우스 클릭, 또는 `Ctrl+Alt+Shift+N`):** 상세 팝업을 연다.
  - Evidence 전체, Limits, Possible/Typical worlds, 신뢰도와 그 이유를 보여준다.
  - 조건문 줄, 헤더 선언, 호출 지점은 링크다. 같은 파일이면 캐럿을 이동하고, 다른 파일이면 `OpenFileDescriptor`로 연다.
- **필터(전역 설정):** Server/Client는 기본 켜짐, Both/Unknown은 기본 꺼짐, Authority/Non-Authority 조건부 표시와 High/Medium/Low는 기본 켜짐이다.
  - 필터는 **렌더링 단계에서만** 적용한다. `NcvSettings.isVisible(region)`이 판단하고, 분석 결과(세그먼트)는 바뀌지 않는다(테스트로 확인).
  - 숨긴 구간은 비워 둔다. 각 줄의 아이콘이 원래 세그먼트의 시작·끝 정보를 갖고 있어서, 앞뒤 막대가 이어 붙지 않는다.
  - Authority 필터는 추가 조건이다. "컨텍스트 필터, 신뢰도 필터, 그리고 (Authority/역할/GAS 조건에서 나온 구간이면) Authority 필터"를 모두 통과해야 표시한다.
    Net Mode 조건과 RPC/RepNotify 규칙은 이 필터의 영향을 받지 않는다.
  - 프로젝트별 설정: 검토한 결과, 현재 옵션은 모두 표시 취향이라 전역으로 충분하다고 보고 구현하지 않았다.
    필요하면 프로젝트 서비스에 `@State`를 하나 추가해 덮어쓰는 구조로 확장할 수 있다.

### 8.3 함수 호출 관계 기반 컨텍스트 분석

**수집(파일 단위, `FileAnalyzer.summary()`):**
- 함수 정의: (소유 클래스, 이름, 매개변수 수)를 키로 쓴다.
- 호출 지점: 수신자 종류(implicit/this/Super/Class::/다른 객체), 인자 수, **그 지점까지의 조건만으로 만든 세계 집합**, 람다 안인지 여부.
- 함수 참조: `&AClass::Fn`, `GET_FUNCTION_NAME_CHECKED`, `BindUFunction("Fn")`.
- 헤더의 메서드 선언: virtual/override/static 여부, 최소·최대 매개변수(기본 인자), UFUNCTION 지정자.

**해석(`CallGraph`):**
- implicit, `this->`, `Super::`, `Class::` 호출은 인덱싱된 상속 체인에서 이름 은닉 규칙을 따라 찾는다.
  오버로드는 인자 수와 기본 인자로 고르고, 여전히 모호하면 모든 후보에 귀속시킨다(과대근사).
- 다른 객체의 호출(`Obj->Fn()`)은 타입 정보가 없다. 그래서 같은 이름과 호환되는 인자 수를 가진 모든 프로젝트 함수에 귀속시키고, 결과에 그 사실을 표시한다.
- RPC 래퍼 호출은 **네트워크 경계**다. 호출자의 컨텍스트를 전파하지 않고, `_Implementation`은 자기 RPC 규칙을 유지한다.
- 자기 자신을 부르는 재귀 호출은 새 정보를 주지 않으므로 건너뛴다.

**전파:**
- 진입 규칙(RPC, RepNotify, GameMode)이 있는 함수에서 출발하고, 호출 깊이를 최대 `maxDepth`(기본 4, 설정 범위 1~5)까지 따라간다.
- 함수의 결과는 **알려진 모든 호출 지점 컨텍스트의 합집합**이다.
- 다음 경우는 Unknown으로 두고 이유를 남긴다.
  - 진입 맥락을 알 수 없는 호출자 (단, 호출 지점 조건이 범위를 좁히면 그 조건을 그대로 쓴다)
  - 람다 안의 호출
  - Blueprint/콘솔에 노출된 함수
  - 가상 함수 override
  - Delegate, 타이머, 함수 포인터로 바인딩된 함수
  - 생성자와 소멸자
  - 깊이 제한을 넘는 경우
  - 진입점 없는 순환
- 추론된 결과는 항상 **Low** 신뢰도다. 호출 지점 목록(링크)과 "다른 모듈·엔진·Blueprint 호출자는 분석 범위 밖"이라는 경고를 함께 표시한다.
- **호출 지점의 컨텍스트**는 그 줄의 영역이 보여준다. **함수 자체의 컨텍스트**는 함수 영역의 "Inferred from N known call site(s)"가 보여준다.

**캐싱과 증분 처리:**
- 파일별 요약은 (mtime, size)로 캐시한다. 스캔은 두 번 돈다: 먼저 헤더 사실을 모두 모아 클래스 계층을 완성하고, 그다음 호출 요약을 만든다.
- 편집 중인 파일은 overlay로 반영한다. 다른 에디터에는 **호출 구조가 바뀔 때만** 알린다(줄 이동만으로는 알리지 않음).
- 전파 결과는 (인덱스 세대, 현재 파일 요약, 깊이)로 캐시한다.
- 모든 작업은 백그라운드에서 하고, 입력 후 350 ms 디바운스를 둔다. 설정에서 끄거나 깊이를 줄일 수 있다.

**실측(이 PC):**

| 프로젝트 | 파일 / 함수 / 호출 지점 | 시간 | 추론 결과 |
|---|---|---|---|
| Lyra (Source+Plugins) | 707 / 3,264 / 13,247 | 파싱 198 ms, 요약 96 ms, 그래프 36 ms, 전파 38 ms | Known 25 (Server 20, Both 4, Client 1), Unknown(이유 있음) 2,914 |
| Blaster | 29 / 82 / 363 | 합계 100 ms 미만 | Known 6 |
| ActionRoguelike | 63 / 107 / 464 | 합계 100 ms 미만 | Known 0 (대부분 override, Delegate, Blueprint 경로) |
| IDE 파이프라인, Lyra `LyraCharacter.cpp` | 707 파일 | 열기에서 전체 인덱스 반영까지 2.2 s, 편집에서 결과까지 390–500 ms(디바운스 350 ms 포함) | |

**정확도 점검:** 추론된 함수 10개(Lyra 7, Blaster 3)를 골라 `grep`으로 독립적으로 호출 지점을 찾았다.
10개 모두 호출자 집합이 그래프 결과와 정확히 같았다. 결과 컨텍스트도 코드의 실제 설계와 맞았다.
- Blaster `UCombatComponent::EquipWeapon`은 Server다. `HasAuthority()` 분기와 Server RPC에서만 호출된다.
- Lyra `StartExperienceLoad`는 Both다. 서버 경로와 `OnRep_CurrentExperience`에서 호출된다.

표본이 작으므로 정밀도가 높다는 근거일 뿐, 전체를 증명한 것은 아니다.
추론 범위(재현율)는 의도적으로 낮다. 대부분의 함수가 엔진 override(`BeginPlay`/`Tick`)나 Delegate를 거쳐 도달하기 때문이다.

**한계:**
- 타입을 해석하지 않으므로, 다른 객체 호출은 이름으로 귀속하는 과대근사다.
- 같은 매개변수 수의 오버로드는 하나로 합쳐진다.
- 템플릿, 매크로가 만든 호출, 함수 반환값을 통한 간접 호출은 보지 못한다.
- 프로젝트 밖(엔진·다른 프로젝트)의 호출자는 볼 수 없다.
- 다른 에디터에 표시되는 호출 지점 줄 번호는 호출 구조가 바뀔 때까지 갱신되지 않을 수 있다.

---

## 9. v0.3.0: GAS 실행 정책 분석

### 9.1 UE 5.8 소스로 검증한 내용

| 사실 | 소스 |
|---|---|
| 정책 enum 값: LocalPredicted=0, LocalOnly, ServerInitiated, ServerOnly | `GameplayAbilityTypes.h:59-76` |
| `NetExecutionPolicy`는 `UPROPERTY(EditDefaultsOnly)`이다. 그래서 Blueprint 서브클래스가 바꿀 수 있다 | `GameplayAbility.h:713-715` |
| `UGameplayAbility` 생성자는 이 값을 대입하지 않는다. UObject 메모리는 0으로 초기화되므로 **실제 C++ 기본값은 LocalPredicted**다 | `GameplayAbility.cpp` 생성자 |
| 엔진 클래스의 값: `UGameplayAbility_Montage`는 ServerInitiated, `UGameplayAbility_CharacterJump`는 LocalPredicted | `GameplayAbility_Montage.cpp:19`, `GameplayAbility_CharacterJump.cpp:17` |
| 로컬 제어가 아닌데 LocalOnly/LocalPredicted이면 `ClientTryActivateAbility`를 호출한다. 비권한 측에서 ServerOnly/ServerInitiated이면 `CallServerTryActivateAbility`를 호출한다 | `UAbilitySystemComponent::TryActivateAbility` |
| 실행 측 검사(NetMode = PlayerController 역할, 없으면 Avatar 역할)와 `ActivationInfo(OwnerActor)` 설정 | `InternalTryActivateAbility` (`...Abilities.cpp:1735-1870`) |
| LocalPredicted로 클라이언트가 실행하면 `SetPredicting`, 서버가 확인하면 예측 인스턴스에 `ConfirmActivateSucceed`가 호출되어 Confirmed가 된다 | `...Abilities.cpp:1932`, `:2411-2430`, `GameplayAbility.cpp:1033` |
| ServerInitiated는 서버가 실행한 뒤, 클라이언트에서 `ClientActivateAbilitySucceed`를 통해 예측 없이 Confirmed로 실행된다 | `...Abilities.cpp:2405-2440` |
| GameplayEvent 경로: `HandleGameplayEvent` → `TriggerAbilityFromGameplayEvent` → `InternalTryActivateAbility`. 같은 정책 검사를 거친다 | `...Abilities.cpp` |
| `ActivateAbilityFromEvent`는 Blueprint 전용(`K2_ActivateAbilityFromEvent`)이다. C++은 `ActivateAbility`를 override한다 | `GameplayAbility.h:567` |

### 9.2 모델 확장 (기존 엔진을 확장, 재작성 아님)

- **세계 집합(프로세스 × Actor 역할)** 과 별도로 **ActivationMode 집합**(`ModeSet`: Authority / NonAuthority / Predicting / Confirmed / Rejected)을 추적한다.
  - GAS 조건이 *이 어빌리티의 현재 활성화*(`&ActivationInfo`, `CurrentActivationInfo`, `K2_HasAuthority`, `GetCurrentActivationInfo()`)를 가리킬 때만 이 집합을 좁힌다.
  - 집합이 비면 모순으로 보고 Unknown으로 표시한다. 예: ServerOnly인데 `!HasAuthority(&ActivationInfo)`.
- **Actor Authority, GAS Activation Authority, 로컬 제어, 예측 여부**는 서로 다른 속성으로 남긴다. Server/Client/Both는 사용자에게 보여줄 때만 쓰는 요약이다.
- **PredictionKey**는 측 판정에 쓰지 않는다. 서버도 클라이언트의 키를 갖고 있기 때문이다. 그래서 `GetActivationPredictionKey().IsValidKey()` 같은 조건은 해석하지 않는다(테스트로 확인).

| 정책 | possible | typical | ActivationMode | 함수 결과 (`ActivateAbility`) |
|---|---|---|---|---|
| LocalPredicted | 전체 | 서버 + 클라이언트 프록시 | Authority, Predicting, Confirmed, Rejected | **Both** (Medium; 기본값이거나 Abstract면 Low) |
| ServerInitiated | 전체 | 서버 + 클라이언트 프록시 | Authority, Confirmed, Rejected | **Both** |
| ServerOnly | 서버 + (PlayerController 없이 Avatar가 클라이언트 권한인 예외) | 서버 | Authority | **Server** (Medium) |
| LocalOnly | 측을 정하지 않음 | — | Authority, NonAuthority | **Unknown** (로컬 제어 주체에 따라 다름. 근거는 표시함) |

- 정책 출처는 클래스 체인을 따라 찾는다. 생성자 최상위 대입이면 그 값을 쓴다. 대입이 없으면 엔진 기본값이다.
  - 조건문 안의 대입, 생성자 밖의 대입(런타임 변경), 서로 다른 값의 대입이 있으면 **판별 불가(Unknown)** 로 둔다.
- 신뢰도 상한: C++ 생성자에서 명시했으면 Medium이다. 기본값, `UCLASS(Abstract)`, 또는 Blueprint override 가능성이 있으면 Low다. Blueprint override 가능성은 항상 "Not determined"에 표시한다.
- 분기 제목: `GAS activation authority branch`, `Predicted activation path`(LocalPredicted의 false 분기), `Client confirmed activation`(ServerInitiated의 false 분기).

### 9.3 활성화 경로와 호출 그래프

- 다음 호출은 **GAS 활성화 경계**로 기록한다. 일반 호출처럼 전파하지 않으며, 프로젝트의 `ActivateAbility` override에 이름으로 연결하지도 않는다.
  - 직접: `TryActivateAbility`, `TryActivateAbilityByClass`, `TryActivateAbilitiesByTag`, `InternalTryActivateAbility`, `GiveAbilityAndActivateOnce`, `ActivateAbility`, `CallActivateAbility`
  - 이벤트: `SendGameplayEventToActor`, `HandleGameplayEvent`, `TriggerAbilityFromGameplayEvent`
- 요청은 세 종류로 나눈다: 직접 / RPC 구현 안에서 호출(VIA_RPC) / GameplayEvent.
  - 요청자의 컨텍스트는 호출 그래프와 호출 지점 조건으로 계산한다.
  - `X::StaticClass()` 인자가 있으면 해당 어빌리티와 그 하위 클래스의 상세 팝업에 "Activation paths"로 표시한다.
  - 정책별로 엔진이 실제로 하는 일(서버로 전달, `ClientTryActivateAbility`, 예측 실행 등)을 함께 설명한다.
  - 핸들이나 태그로 하는 요청, 이벤트 요청은 연결하지 않고 개수만 "Not determined"에 표시한다.
- `ActivateAbility`의 정책 규칙은 호출 그래프의 시작점(규칙)이 된다. 예: `LocalPredicted ActivateAbility → FireWeapon(Both, Low) → ApplyDamage`.
  `HasAuthority(&ActivationInfo)` 분기 안에서 호출된 함수는 Server(Low)로 따로 전파된다. 서버 경로와 예측 경로를 합치지 않는다.
- LocalOnly와 판별 불가 정책은 측을 제약하지 않는다. 그래서 그 안에서 호출된 함수는 Unknown이고, 이유가 표시된다.
- 활성화 모드는 호출 그래프를 따라 전파하지 않는다(한계).

### 9.4 실제 프로젝트 검증

| 프로젝트 | 결과 | 독립 대조(grep) |
|---|---|---|
| 비공개 GAS 프로젝트 | 어빌리티 9개 모두 C++ 대입 없음 → 기본 LocalPredicted(Low). `ActivateAbility` 정의 4개. `TryActivateAbilityByClass`의 인자가 변수(`WeaponSubAbilityClass`)라 연결하지 않음. `HasAuthority(&CurrentActivationInfo)` 안의 요청은 Server로 분류됨 | `NetExecutionPolicy` 대입 0건, 정의 4개 일치, 139행이 해당 분기 안에 있음 확인 |
| Lyra | 정책 8개: ServerInitiated(GamePhase, Death, Reset), LocalPredicted(Base, Interact, Jump, 그리고 상속하는 FromEquipment, RangedWeapon). `ActivateAbility` 정의 6개. Abstract 클래스는 Low, Reset과 RangedWeapon은 Medium | 대입 6건의 줄 번호·값 일치. 453/454행 비교식은 대입으로 오인하지 않음. Abstract 플래그 일치 |

**성능(Lyra 707 파일):**
- 호출 요약 96 → 113 ms, 그래프 36 → 45 ms, 전파 38 → 51 ms.
- IDE에서 편집 후 결과까지 391–508 ms(디바운스 350 ms 포함). v0.2.0과 같은 수준이다.
- GAS가 없는 프로젝트는 비용이 거의 늘지 않는다. 정책 인덱스는 비어 있고, 호출마다 이름 집합 조회만 한 번 추가된다.

### 9.5 한계

- **Blueprint 서브클래스에서 바꾼 정책은 볼 수 없다.** 그래서 결과를 확정하지 않고 Medium 또는 Low로 표시한다. (v0.4.0: Unreal Editor 추출로 보완, 10장)
- ASC Owner/Avatar의 복제 여부, 소유권, PlayerController 존재 여부는 분석하지 않는다. typical은 표준 구성을 가정한다.
- 어빌리티 트리거 태그와 GameplayEvent 태그를 맞춰 보지 않는다. 핸들로 하는 활성화도 연결하지 않는다.
- AbilityTask와 Delegate 콜백은 기존과 같이 Unknown이다. 같은 인스턴스에서 실행된다는 사실도 근거로 쓰지 않는다. (v0.4.0에서 검증된 경로만 추적, 10장)
- `InstancingPolicy`, `NetSecurityPolicy`, `bServerRespectsRemoteAbilityCancellation`은 분석하지 않는다.
- IDE 테스트는 IntelliJ IDEA 2025.3.1 헤드리스에서 실행했다. **실제 Rider에서의 동작(툴팁, 팝업, 클릭)은 수동 확인이 필요하다.**

---

## 10. v0.4.0: Blueprint 정책 추출과 AbilityTask / Delegate 콜백 분석

### 10.1 Phase 1 조사: Blueprint 정책을 어떻게 읽을 것인가

| 방법 | 장점 | 문제 | 결정 |
|---|---|---|---|
| 게임 프로젝트에 Editor 플러그인 추가 | 모든 C++ API 사용 가능 | 프로젝트에 파일 추가, 프로젝트마다 C++ 빌드 필요 | 사용 안 함 (프로젝트 수정 금지) |
| 직접 만든 C++ Commandlet | 빠름 | 위와 같이 빌드·배포 필요 | 사용 안 함 |
| **Python 커맨드릿** (`UnrealEditor-Cmd -run=pythonscript`) | 엔진에 이미 있음, 빌드 불필요, 프로젝트 수정 없음 | 에디터 기동 시간(8–40초) | **채택** |
| Editor Utility Widget / Blueprint | 에디터 UI에서 실행 | 프로젝트에 에셋 추가, 사용자가 에디터를 열어야 함 | 사용 안 함 |
| `.uasset` 직접 파싱 | 에디터 불필요 | 직렬화 형식이 버전마다 바뀌고 CDO 기본값 계산(상속·델타)을 다시 구현해야 함 | 요구대로 회피 |

UE 5.8 소스로 확인한 사실:

| 사실 | 소스 |
|---|---|
| `UPythonScriptCommandlet`은 `-Script=` 값을 실행한다. 경로에 `.py`가 있으면 파일로, `sys.path`에서 이름으로도 찾는다 | `PythonScriptCommandlet.cpp`, `PythonScriptPlugin.cpp` (RunFile) |
| `-EnablePlugins=`로 프로젝트에 켜져 있지 않은 플러그인을 켤 수 있다 (`.uproject`를 고치지 않음) | `PluginManager.cpp:1546` |
| `UE_PYTHONPATH` 환경 변수의 폴더를 `sys.path`에 추가한다 | `PythonScriptPlugin.cpp:1281` |
| `get_editor_property`는 `CPF_Edit`(EditDefaultsOnly 포함) 속성을 읽을 수 있다. `NetExecutionPolicy`, `InstancingPolicy`, `NetSecurityPolicy`, `ReplicationPolicy`는 모두 `EditDefaultsOnly`다 | `PropertyAccessUtil.cpp:425`, `GameplayAbility.h:690-719` |
| `AssetRegistryHelpers.get_derived_class_asset_data`는 로드하지 않은 Blueprint 하위 클래스까지 찾는다. `get_derived_class_names`는 네이티브 클래스도 찾는다 | `AssetRegistryHelpers.cpp:276`, `IAssetRegistry.h:664` |
| `-SCCProvider=None`은 저장하지 않고 형상관리 연결만 끈다 | `SourceControlSettings.cpp:58`, `SourceControlModule.cpp:237` |
| 프로젝트 파일을 쓰지 않게 하는 옵션: `-nowrite`(설정 저장 금지), `-NoAssetRegistryCacheWrite`, Python restrictive 모드(pip 설정 생략), `[LogFiles]` 덮어쓰기(오래된 로그 삭제 금지), `UE_SKIP_UBT_SDK_SETUP=1`(AutoSDKInfo 생략) | `ConfigCacheIni.cpp:1321`, `AssetDataGatherer.cpp:206`, `PythonScriptPlugin.cpp:1328`, `FileHelper.cpp:1287`, `TargetPlatformManagerModule.cpp:54` |
| `ABSLOG=` 값은 따옴표로 둘러싸야 공백을 포함할 수 있다. 값이 잘못되면 로그가 실행 파일 폴더에 쓰인다 | `Parse.cpp:242`, `GenericPlatformOutputDevices.cpp:76` |

### 10.2 추출 모듈 (Rider 플러그인과 별도로 동작)

- **스크립트:** `src/main/resources/uncv/uncv_extract_gas_policies.py` (읽기 전용).
  - Blueprint `UGameplayAbility` 하위 클래스의 생성 클래스를 로드하고 CDO 값을 읽는다.
  - 에셋을 저장하거나 수정하지 않는다.
- **실행:** `Tools > Unreal Net Context > Extract Blueprint GAS Policies (Unreal Editor)`.
  - 백그라운드 작업으로 실행되며 취소할 수 있다(프로세스 트리 종료). 시간 제한은 20분이다.
  - 엔진 위치는 다음 순서로 찾는다:
    1. 설정에 지정한 경로
    2. `.uproject`의 `EngineAssociation` 값: GUID면 `HKCU\Software\Epic Games\Unreal Engine\Builds`, 버전이면 `LauncherInstalled.dat` 또는 `HKLM`
    3. 프로젝트를 포함하는 엔진 트리
- **저장 위치:** IDE 시스템 폴더의 `unreal-net-context-visualizer/blueprint-policies/<프로젝트>-<해시>.json`.
  - 프로젝트당 파일 하나이며 매번 덮어쓴다. 쓰기는 원자적이다(`.tmp` → replace).
  - 게임 프로젝트 안에는 아무것도 만들지 않는다.
- **JSON 내용 (schema 1, `source = "editor-cdo-extraction"`):**
  - Blueprint마다: 에셋 경로, 생성 클래스, 부모 / 네이티브 부모 클래스, Blueprint 부모 체인
  - 정책 4종: Net Execution, Instancing, Net Security, Replication
  - 부모 값과 재정의 여부
  - `.uasset` 크기·수정 시각
  - 네이티브 클래스의 CDO 값, 추출 시각, 엔진 버전, 오류 목록
- **증분 갱신:** 이전 결과(`UNCV_PREV`)를 넘긴다. 다음 두 조건이 모두 같으면 로드하지 않고 재사용한다.
  - 자신과 Blueprint 부모들의 파일 크기·수정 시각
  - 네이티브 부모의 CDO 값

  실측: 비공개 GAS 프로젝트 8개 모두 재사용, 9.5초(에디터 기동 시간이 대부분).
- **오래됨(stale) 판정 (Rider, 백그라운드):**
  - 기록된 `.uasset`의 크기·시각이 다르거나 파일이 삭제되면 해당 Blueprint와 그 자식 Blueprint를 stale로 표시한다.
  - `Content/`와 `Plugins/` 아래에서 추출 이후 바뀐 다른 `.uasset`도 센다(새 Blueprint 가능성). 레벨 외부 액터 폴더는 제외한다.
  - 다른 `.uproject`용 데이터면 문제로 표시한다.
  - VFS 이벤트로 바로 다시 검사하고, 그 밖에는 최대 60초마다 검사한다.
  - stale이면 신뢰도를 Low로 낮추고 "outdated"로 표시한다.
  - 자동 재추출은 설정에서 켤 수 있고 기본값은 꺼짐이다. 에디터 프로세스를 띄우기 때문이다.
- **데이터가 없거나 설정이 꺼져 있으면** v0.3과 같은 C++ 정적 분석만 쓴다(테스트로 확인).
- **프로젝트 파일 영향 (실측):** 위 옵션을 모두 적용하고, 실행 전후 프로젝트의 모든 파일(Content, Source, Saved, Intermediate, DerivedDataCache)의 수정 시각을 비교했다.
  - 비공개 GAS 프로젝트와 Lyra 모두 **변경 0건**이다.
  - 옵션을 넣기 전에는 다음이 생기거나 바뀌었다: `Saved/Config`의 ini와 CrashReportClient 폴더, `Saved/Logs`, `Intermediate/PipInstall`, `CachedAssetRegistryDiscovery.bin`. 그래서 옵션을 추가했다.
  - IDE 시스템 폴더 경로에 공백이 있으면 로그를 `%TEMP%` 또는 8.3 짧은 경로에 쓴다. 둘 다 안 되면 프로젝트 `Saved/Logs`에 쓰이며, 알림으로 안내한다.
  - **남는 영향 (프로젝트·엔진 밖):** `%LOCALAPPDATA%\UnrealEngine\Editor\UInteractiveToolsPresetCollectionAsset_DefaultCollection.json`.
    - 엔진 ToolPresets 플러그인(`ToolPresetAssetSubsystem.cpp:21`)이 에디터를 종료할 때 기본 컬렉션을 같은 내용으로 다시 저장한다. 그래서 수정 시각만 바뀐다.
    - 끌 방법이 없다. `-DisablePlugins=ToolPresets`는 다른 플러그인이 의존하고 있어 무시된다(실측).
  - **개발 중 기록 (v0.4.0 작업 초기, 옵션을 넣기 전 실행):** 아래 파일이 생기거나 바뀌었다.
    - 프로젝트:
      - `Saved/Config` ini, CrashReportClient 폴더
      - `Saved/Logs` (로그와 AutoSDKInfo 백업 회전)
      - `Intermediate/PipInstall`, 에셋 레지스트리 캐시
    - 엔진: 최근 프로젝트 목록의 `LastOpenTime`, UBT `Trace*.uba`
    - 공백 경로 로그 처리 문제로 엔진 `Binaries/Win64`에 생긴 로그 파일

    이 실행이 새로 만든 파일은 삭제했다: CrashReportClient 폴더 7개, UBT Trace 6개, 엔진 `Binaries` 로그 5개. 기존 파일을 다시 쓴 것은 되돌릴 수 없다(백업 없음). 모두 에디터가 생성하는 설정, 로그, 캐시이며 소스나 에셋은 바뀌지 않았다.

### 10.3 정책 합성 규칙

`ActivateAbility`를 정의한 C++ 클래스 C의 코드는 아래 클래스들의 인스턴스에서 실행될 수 있다. 상속하거나 `Super::ActivateAbility`로 호출되기 때문이다.

- C 자신 (`UCLASS(Abstract)`이고 Blueprint 하위 클래스가 추출되었으면 제외)
- C의 C++ 하위 클래스 (v0.4에서 추가한 부분이며 기존에는 C만 보았다)
- 추출된 Blueprint 하위 클래스 (여러 단계의 Blueprint 상속 포함)

결과 정책 집합의 의미를 합집합으로 합친다(possible / typical / ActivationMode). 정책이 여럿이면 표시는 `ServerOnly | LocalPredicted`처럼 하고, LocalOnly가 하나라도 있으면 측을 정하지 않는다(Unknown).

| 상황 | 신뢰도 상한 |
|---|---|
| Blueprint 데이터 없음 | v0.3과 같음 (명시 Medium, 기본값·Abstract는 Low, "Blueprint가 바꿀 수 있음"을 Not determined에 표시) |
| 데이터 최신 + 네이티브 CDO가 C++ 분석과 일치 | Medium (기본값이어도 CDO로 확인되었으므로 Low → Medium) |
| 데이터가 오래됨 / 새 콘텐츠가 있음 | Low |
| 네이티브 CDO 값 ≠ C++ 분석 값 | Low, 두 값을 모두 포함하고 원인 후보(빌드가 소스보다 오래됨 등)를 표시 |

예: C++ `ServerOnly` 어빌리티의 Blueprint가 `LocalPredicted`로 바꿨다면 결과는 Server(Medium)에서 Both로 바뀐다. 즉 잘못된 Server 표시가 사라진다(테스트로 확인).

### 10.4 AbilityTask 콜백 (UE 5.8 소스로 검증한 6종)

공통 사실:
- Task는 정적 팩토리(`NewAbilityTask`)로 만들어지고, `ReadyForActivation()`이 그 프로세스에서 `Activate()`를 호출할 때까지 아무것도 하지 않는다(`GameplayTask.cpp:56`).
- 아래 Delegate는 그 Task 객체가 `ShouldBroadcastAbilityTaskDelegates()`(어빌리티가 활성 상태)일 때만 Broadcast한다(`AbilityTask.cpp:197`).
- 6종 모두 `bSimulatedTask`를 켜지 않으므로 다른 머신으로 복제되지 않는다.

| Task (팩토리) | Delegate | Broadcast 위치 | 실행 조건 (콜백이 실행되는 경우) |
|---|---|---|---|
| WaitGameplayEvent (`WaitGameplayEvent`) | EventReceived | `AbilityTask_WaitGameplayEvent.cpp:58` | 대상 ASC가 이 프로세스에서 이벤트를 받을 때 (이벤트 전송은 로컬 호출) |
| PlayMontageAndWait (`CreatePlayMontageAndWaitProxy`) | OnCompleted / OnBlendedIn / OnBlendOut / OnInterrupted / OnCancelled | `…PlayMontageAndWait.cpp:45-193` | 이 프로세스에서 재생한 몽타주가 끝나거나, 블렌드되거나, 중단·취소될 때 |
| WaitTargetData (`WaitTargetData`, `WaitTargetDataUsingActor`) | ValidData / Cancelled | `…WaitTargetData.cpp:244-353` | 로컬 제어 인스턴스: 타깃 액터가 데이터를 만들 때. 서버 인스턴스: 클라이언트 데이터가 도착할 때. Cancelled 일부는 활성 검사 없음 |
| WaitDelay (`WaitDelay`) | OnFinish | `…WaitDelay.cpp:47` | 이 월드의 타이머 |
| WaitInputPress / WaitInputRelease | OnPress / OnRelease | 각 `.cpp:43` | 로컬 입력이 있을 때, 또는 서버 인스턴스에서 클라이언트의 복제 이벤트를 받을 때 |

분석 규칙:
- 같은 함수 안의 `T* Task = UAbilityTask_X::Factory(...)` (또는 `auto*`, 멤버 변수 대입)를 추적한다.
- `Task->Delegate.AddDynamic(this, &C::F)` → **`Task->ReadyForActivation()` 호출 지점의 컨텍스트**를 F의 호출자로 쓴다. 바인딩 위치는 쓰지 않는다.
- 예:
  - LocalPredicted `ActivateAbility`에서 활성화 → Both
  - `if (HasAuthority(&ActivationInfo))` 안에서 활성화 → Server
  - ServerOnly 어빌리티 → Server
  - 모두 Low이며, 링크 품질은 "verified"다.
- 다음 경우는 Unknown이고 이유를 표시한다:
  - `ReadyForActivation`을 같은 함수에서 찾지 못함
  - 카탈로그에 없는 Delegate 이름
  - 카탈로그 밖의 Task (예: `WaitAttributeChange`, 프로젝트 커스텀 Task)
- ActivationMode는 콜백 시점에 바뀔 수 있다(Predicting → Confirmed / Rejected). 그래서 콜백으로 전파하지 않는다.

### 10.5 일반 Delegate / Timer / Lambda

- **바인딩 API:** `AddDynamic`, `AddUniqueDynamic`, `BindDynamic`, `AddUObject`, `AddLambda`, `AddWeakLambda`, `AddSP(Lambda)`, `AddRaw`, `AddUFunction`, `AddStatic`, `Bind*`. 값 생성 `Create*`와 `Delegate.Add(FDelegate::Create…)`도 포함한다.
- **호출:** `Broadcast`, `Execute`, `ExecuteIfBound`.
- **Delegate 식별:** 수신 객체의 타입을 다음 순서로 찾는다. 그다음 그 클래스 체인에서 멤버 선언을 찾아 **선언 클래스::멤버**로 식별한다.
  1. `this` / 암시적 수신
  2. 지역 변수 선언 (`T*`, `auto* = Cast<T>`, `NewObject<T>`)
  3. 함수 매개변수
  4. 현재 클래스의 멤버 변수 (`TObjectPtr<T>` 포함)
- **연결:** 같은 Delegate의 모든 Broadcast/Execute 지점이 콜백의 호출자다(합집합).
  - 수신 객체 타입을 모르는 Broadcast도 멤버 이름이 같으면 포함한다. 과대 근사이며 "name-matched"로 표시한다.
- **Unknown으로 두는 경우:**
  - 수신 객체를 식별하지 못함 (함수 반환값, 타입을 모르는 변수)
  - 엔진이나 플러그인의 Delegate (예: `OnComponentBeginOverlap`)
  - `UPROPERTY(BlueprintCallable)` Delegate (Blueprint가 Broadcast할 수 있음)
  - Broadcast를 찾지 못함
  - 지역 Delegate를 다른 곳으로 넘김
- **Timer:** `SetTimer` / `SetTimerForNextTick`에 넘긴 함수 참조, `FTimerDelegate::Create…`, 람다, 지역 Delegate.
  - FTimerManager는 호출한 월드의 것이다. 그래서 **SetTimer 호출 지점의 컨텍스트**가 콜백 컨텍스트다.
- **지역 Delegate:** `FSimpleDelegate D; D.BindUObject(...); D.ExecuteIfBound();`처럼 같은 함수 안에서 실행되면 그 실행 지점을 호출자로 쓴다.
- **Lambda는 별도 노드다** (`lambda #n in Class::Fn`).
  - 정의 위치의 컨텍스트를 물려받지 않는다.
  - Timer나 추적 가능한 Delegate에 넘겨졌을 때만 그 호출 지점의 컨텍스트를 쓴다.
  - 그 밖에는 Unknown이다 (`AsyncTask`, 알고리즘 인자, 저장 후 나중에 호출 등).
- **수명:** UObject 바인딩은 대상 객체가 파괴되면 건너뛰고, raw / lambda 바인딩은 수명을 검사하지 않는다. 수명은 콜백을 막을 수는 있어도 다른 머신으로 옮기지는 않으므로 컨텍스트를 바꾸지 않는다. 대신 Limits에 표시한다.
- **바인딩은 등록일 뿐이다.** 콜백이 실제로 호출되는지는 분석하지 않는다. 결과는 "호출된다면 어디서"이다.

### 10.6 호출 그래프 통합

| 연결 종류 | 처리 | 근거 표시 |
|---|---|---|
| Direct Call | 기존과 같음 | 호출 지점 |
| RPC | 경계 (구현은 RPC 규칙) | — |
| GAS Activation | 경계 (`ActivateAbility`는 정책 규칙) | Activation paths |
| AbilityTask Callback | ReadyForActivation 지점 → 콜백 | 바인딩 지점, 활성화 지점, Broadcast 조건 (verified) |
| Delegate Callback | Broadcast/Execute 지점 → 콜백 | 바인딩 지점, 호출 지점 (resolved / name-matched) |
| Timer Callback | SetTimer 지점 → 콜백 | 바인딩 지점, 이유 (resolved) |
| Unknown Indirect | 콜백을 Unknown으로 만든다 | 이유 |

- 콜백 결과는 다른 추론과 같이 항상 Low다.
- 기존 Server / Client / Both / Unknown 모델과 world 집합의 의미는 바꾸지 않았다. 새 간선은 호출자 집합을 추가할 뿐이다.

### 10.7 UI

- **호버 툴팁 (간결):** 컨텍스트, 신뢰도, Policy, 정책 출처 배지(`[C++]` / 주황색 `[C++ + BP]` / `[C++ + BP, outdated]`), 핵심 조건, Static analysis 표시. 콜백이면 핵심 조건이 "Callback: …"으로 표시된다.
- **상세 팝업:**
  - "NetExecutionPolicy — C++ static analysis"
  - **주황색** "Blueprint classes — Unreal Editor CDO extraction (not runtime)": Blueprint 이름, 재정의 여부, 부모 체인, 에셋 경로, stale 표시
  - 정책 출처와 Blueprint 데이터 상태 (최신 / OUTDATED, 추출 시각, 엔진 버전)
  - "Callback paths (AbilityTask / delegate / timer)": 바인딩 지점과 호출 지점 링크
  - Not determined, Limits
- 표시 필터 기본값(Server, Client, Authority 조건부 켜짐 / Both, Unknown 꺼짐)과 거터 배치는 바꾸지 않았다.

### 10.8 테스트

- **엔진 47개 (기존 31 + 신규 16):**
  - `BlueprintPolicyTest` 8개: JSON 파싱, C++ 기본값을 상속하는 Blueprint, ServerOnly를 재정의한 Blueprint, Abstract와 다단계 Blueprint 상속, 같은 C++ 클래스의 서로 다른 Blueprint, 데이터 누락, 변경된 Blueprint와 부모 변경 전파, 기타 콘텐츠 변경, CDO 불일치
  - `IndirectCallTest` 8개: WaitGameplayEvent, PlayMontageAndWait(여러 Delegate), WaitTargetData, WaitDelay(멤버 Task), ServerOnly + WaitInputPress, Authority 분기 안의 Task, ReadyForActivation 누락, 카탈로그 밖 Task와 Delegate, AddDynamic / AddUObject / AddLambda / Broadcast / ExecuteIfBound, Timer 3종, BlueprintCallable, Broadcast 없음, 수신 객체 불명, 매개변수 수신 객체, 바인딩 지점을 쓰지 않음
- **IDE 29개 (IntelliJ IDEA 2025.3.1 헤드리스):**
  - 기존 24개
  - `BlueprintIdeTest` 3개: 재정의로 Server 막대가 사라짐, `.uasset` 변경 시 outdated 표시와 Low 신뢰도, 데이터 삭제·설정 끔 시 C++ 분석으로 복귀
  - `IndirectIdeTest` 1개: Task와 Timer 콜백 막대, 팝업 내용
  - 실제 프로젝트용 선택형 테스트 1개: 실제 UE로 추출을 끝까지 실행
  - 전체를 3회 연속 실행해 모두 통과했다. 실행 순서에 따라 간헐적으로 실패하던 Blueprint 서비스의 경쟁 조건(검사 중 들어온 reload를 버리던 문제)은 수정했다.
- **기존 회귀 테스트 3곳의 기대값을 바꿨다.** v0.4의 의도된 의미 변경 때문이다.
  - Server RPC 안의 `SetTimer` 람다가 이제 Server(Low)다.
  - 엔진 Delegate(`OnHit`) 바인딩의 Unknown 이유 문구가 바뀌었다.
  - "숨긴 범위를 잇지 않음" 테스트는 여전히 Unknown인 `AsyncTask` 람다로 바꿨다.
  - "Unknown 유지" 커버리지는 `AsyncTask` 람다 사례를 추가해 유지했다.

### 10.9 실제 프로젝트 검증

**Blueprint 추출 (플러그인 실행기로 실제 UE 실행):**

| 프로젝트 | 엔진 | Blueprint 어빌리티 | 재정의 | 시간 |
|---|---|---|---|---|
| 비공개 GAS 프로젝트 | UE 5.8 소스 빌드 (레지스트리 GUID로 찾음) | 8 | `GA_Death`: LocalPredicted → ServerInitiated | 8.4–10 s |
| Lyra | 런처 UE 5.8 (`LauncherInstalled.dat`로 찾음) | 43 (GameFeature 플러그인 포함) | `GA_Weapon_AutoReload` → LocalOnly, `GA_SpawnEffect` → ServerInitiated, `GAB_ShowWidget_*` 2개 → LocalOnly | 18 s |

- **C++ 정적 정책 분석과 추출한 네이티브 CDO 비교 (`gradlew :engine:policycheck`):** 비공개 GAS 프로젝트 12/12, Lyra 11/11 일치(각각 엔진 클래스 3개 포함). v0.3의 C++ 분석을 실제 CDO로 확인한 결과다.

**v0.3.0과 비교 (`gradlew :engine:compare`):** v0.3.0 ZIP의 엔진 jar와 현재 엔진을 같은 소스에 돌려 모든 줄의 컨텍스트를 비교했다.

| | 비공개 GAS 프로젝트 (93 파일) | Lyra (707 파일) |
|---|---|---|
| **Server ↔ Client 뒤집힘 (잠재 오탐)** | **0** | **0** |
| Unknown → Server/Client (새 판정) | 1 구간 | 8 구간 |
| → 코드로 직접 검증 (의미 정확도) | 1/1 맞음 (`HasAuthority()` 안의 SetTimer) | 8/8 맞음 (GameMode가 Broadcast하는 Delegate, Authority 분기 안의 Timer, GameMode에서 설정한 Timer) |
| Unknown → Both | 6 (LocalPredicted 어빌리티의 Task 콜백) | 1 (Timer) |
| 더 보수적으로 바뀜 | 0 | 2 (`ULyraGameplayAbility`: LocalOnly Blueprint 하위 클래스 때문에 Unknown. Server 문맥 + `NM_Client` 조건 모순으로 Unknown) |
| 신뢰도 변화 | 7 (Both Low → Medium, CDO로 확인) | 3 |
| 파싱 개선 | — | `DECLARE_EVENT(...)` 뒤에 세미콜론이 없는 헤더의 인라인 함수 6개를 새로 인식 (Unknown) |

**인식(파싱) 수준과 의미 수준 구분:**
- grep으로 찾은 바인딩·타이머 호출 지점: 비공개 GAS 프로젝트 35, Lyra 173. 기록된 바인딩 사실: 36, 180(로컬 Delegate에 대입하는 `Create*` 포함).
- 이 중 컨텍스트까지 연결된 것:
  - 비공개 GAS 프로젝트: AbilityTask 13, Timer 15, Delegate 3
  - Lyra: Timer 22, Delegate 45
- 나머지는 이유와 함께 Unknown이다.
  - 비공개 GAS 프로젝트: 수신 객체 불명 2, 엔진 Delegate 2, 넘겨진 로컬 Delegate 1
  - Lyra: 수신 객체 불명 66, 엔진 Delegate 29, 넘겨진 로컬 Delegate 12, Broadcast 없음 5
- 의미 정확도는 새로 확정된 판정을 모두 코드로 대조해서 확인했다(9/9). 연결되지 않은 바인딩 중 표본(엔진 overlap Delegate, UI 버튼, 함수 반환 Delegate)은 Unknown이 맞았다.

### 10.10 성능

- **엔진 전체 분석:** Lyra 707 파일 v0.3 403 ms → v0.4 454 ms, 비공개 GAS 프로젝트 193 → 154 ms(JIT 편차 범위). 같은 JVM에서 이전 엔진과 연달아 측정했다.
- **IDE (IntelliJ IDEA 헤드리스, 실제 프로젝트):**
  - Lyra 편집 후 결과 391–526 ms (디바운스 350 ms 포함, v0.3 391–508 ms)
  - 비공개 GAS 프로젝트 재분석 27–30 ms (읽기 전용 파일이라 편집 없이 측정)
- **Blueprint 데이터 적재 + 신선도 검사(콘텐츠 폴더 순회 포함):** Lyra 63 ms, 비공개 GAS 프로젝트 81–85 ms. 백그라운드 스레드에서 실행하며 UI 스레드에서는 하지 않는다.
- **Blueprint 데이터가 없는 프로젝트:** 데이터 파일 존재 확인만 한다. GAS가 없으면 정책 합성 비용은 0이다.
- **측정 원칙:** 측정 중 게임 프로젝트는 수정하지 않았다. 벤치마크의 편집은 메모리 문서에만 하고 끝나면 디스크 내용으로 되돌린다. 읽기 전용 파일은 편집하지 않는다.

### 10.11 한계

- **Blueprint 값은 에디터 CDO 기본값이다.** 다음은 보지 않는다:
  - 런타임에 바꾸는 경우
  - Blueprint 그래프의 로직 (K2 `ActivateAbility`, Blueprint Task 노드)
  - 데이터 에셋이 실제로 어떤 클래스를 부여하는지
- **추출에는 Unreal Editor가 필요하다.** 프로젝트 C++ 모듈의 에디터 바이너리가 빌드되어 있어야 하고, 실행마다 8–40초가 걸린다.
  - 바이너리가 소스보다 오래되면 CDO와 C++ 분석이 다를 수 있다. 다르면 표시하고 Low로 낮춘다.
- **stale 판정은 파일 시각과 크기 비교다.** 새 Blueprint 어빌리티인지는 다시 추출해야 안다. 그동안은 "outdated"와 Low로 표시한다.
- **AbilityTask는 검증한 6종만 지원한다.** 프로젝트 커스텀 Task와 엔진의 다른 Task는 Unknown이다.
  - Task를 다른 함수에서 활성화하거나 멤버로 넘기면 Unknown이다.
- **Delegate 수신 객체의 타입은 선언, 매개변수, 멤버로만 안다.** 함수 반환값(`GetFoo()->OnX`)과 인터페이스는 Unknown이다.
  - 참조로 넘긴 Delegate의 Broadcast, 리플렉션 호출, 플러그인과 엔진의 Broadcast는 보지 못한다.
  - 이름이 같은 다른 클래스 Delegate의 Broadcast는 타입을 모르면 합집합으로 포함한다(보수적).
- **콜백이 실제로 실행되는지는 분석하지 않는다.** 이벤트 발생, 입력, 타깃 데이터 전송, 객체 수명이 그 조건이다.
- **ActivationMode는 콜백으로 전파하지 않는다.**
- **실제 Rider 수동 확인이 필요하다.** IDE 테스트는 IntelliJ IDEA 헤드리스에서 실행했다. 다음은 실제 Rider에서 확인하지 않았다:
  - 알림, 진행 표시줄, 취소 버튼
  - 툴팁, 팝업의 주황색 섹션
