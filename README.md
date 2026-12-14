# Unreal Net Context Visualizer (Rider plugin)

Unreal Engine C++ 코드 옆에, 각 함수와 코드 블록이 어떤 **네트워크 실행 맥락**에서 동작하는지 색상 막대로 표시한다.

| 색 | 의미 |
|---|---|
| 파란색 | Server |
| 초록색 | Client |
| 보라색 | Both |
| 회색 (기본 숨김) | Unknown — 정적으로 판단할 수 없음 |

막대 모양은 신뢰도를 나타낸다. **실선**은 High, **점선**은 Medium(Unreal의 일반적 사용 패턴이나 Authority 검사에 의존), **외곽선**은 Low(호출 그래프로 추론한 결과 등)다.
막대에 **마우스를 올리면** 컨텍스트, 신뢰도, 핵심 조건만 짧게 보인다.
**클릭하거나** `Ctrl+Alt+Shift+N`을 누르면 상세 팝업이 열리고, 근거, 한계, Possible Worlds, 신뢰도 이유를 볼 수 있다. 팝업의 조건문과 선언 위치는 클릭하면 해당 코드로 이동한다.

기본 위치는 거터다. 순서는 **줄 번호·거터 아이콘 → 네트워크 막대 → 접기 열 → Git/Perforce 변경 마커 → 코드**다.
막대는 오른쪽 정렬 거터 아이콘으로 그리므로, IDE가 브레이크포인트와 다른 아이콘을 겹치지 않게 배치하고 기본 툴팁을 보여준다.
VCS 마커와 바로 붙이지 못하는 이유(접기 열, 내부 API 문제)는 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) 1.3.1에 정리했다.

<img src="docs/images/gutter-icons.png" height="420" alt="gutter"> &nbsp; ![demo](docs/images/strip-demo.png)

*(헤드리스 렌더링 테스트가 그린 이미지. 왼쪽: 기본 거터 배치(3배 확대, 오른쪽 초록 막대는 VCS 마커를 흉내 낸 것). 오른쪽: 텍스트 영역 배치 옵션)*

## 인식하는 것

- `UFUNCTION(Server | Client | NetMulticast | Remote)`의 `_Implementation`, `Server="CustomImpl"`, `_Validate`.
  `.h` 선언과 `.cpp` 구현을 연결하고, 상속 체인도 따라간다.
- `UPROPERTY(ReplicatedUsing = OnRep_X)` RepNotify 함수, GameMode 계열 클래스의 멤버
- `HasAuthority()`, `GetLocalRole()` / `GetRemoteRole()` / `GetOwnerRole()`와 `ROLE_*` 비교, `GetNetMode()` / `IsNetMode()`와 `NM_*` 비교,
  `UKismetSystemLibrary::IsServer` 등, `IsRunningDedicatedServer()`, `IsNetSimulating()`, GAS `HasAuthority(&ActivationInfo)`
- `!`, `&&`, `||`, `== true/false`, 중첩 if와 else if, 조기 반환·continue·break 가드, `const` 지역 별칭
- 람다 본문은 정의 위치의 맥락을 물려받지 않는다. Timer나 추적 가능한 Delegate에 넘겨진 경우에만 그 호출 지점의 맥락을 쓰고, 그 밖에는 Unknown이다.
- GAS 활성화 권한은 Actor Authority와 별도 규칙으로 다룬다. 대상: `HasAuthority(&ActivationInfo)`, `K2_HasAuthority`, `IsPredictingClient`, `IsForRemoteClient`, `ActivationMode` 비교(UE 5.8 소스로 검증).
- **GAS NetExecutionPolicy(v0.3.0):**
  - 어빌리티 클래스의 정책을 생성자 대입과 상속 체인에서 찾는다. 대입이 없으면 엔진 기본값 LocalPredicted로 본다.
  - `ActivateAbility`의 컨텍스트를 정책으로 정한다: LocalPredicted와 ServerInitiated는 Both, ServerOnly는 Server, LocalOnly는 Unknown.
  - `HasAuthority(&ActivationInfo)` 분기는 서버 권한 실행과 클라이언트 예측 실행으로 나눠 보여준다.
  - 활성화 요청을 직접 / RPC 경유 / GameplayEvent로 분류한다.
  - Blueprint에서 정책을 바꿀 수 있으므로 Medium 또는 Low로 표시하고, "Not determined"에 그 사실을 남긴다.
- **Blueprint 정책 추출(v0.4.0):**
  - **Tools → Unreal Net Context → Extract Blueprint GAS Policies**를 실행한다.
  - `UnrealEditor-Cmd`로 읽기 전용 Python 스크립트를 실행해 Blueprint 어빌리티의 CDO 값을 읽는다. 대상 값: NetExecutionPolicy, Instancing, NetSecurity, Replication.
  - 결과는 IDE 시스템 폴더에 저장한다. 게임 프로젝트와 엔진은 수정하지 않는다.
  - C++ 정책과 Blueprint 하위 클래스의 정책을 합쳐 판단한다. 팝업에서는 주황색 "Blueprint" 섹션으로 C++ 분석과 구분한다.
  - Blueprint가 바뀌면 "outdated"로 표시하고 신뢰도를 Low로 낮춘다.
- **콜백 추적(v0.4.0):**
  - AbilityTask 콜백: WaitGameplayEvent, PlayMontageAndWait, WaitTargetData, WaitDelay, WaitInputPress/Release. 컨텍스트는 `ReadyForActivation()` 호출 지점에서 가져온다.
  - Delegate 콜백: `AddDynamic`, `AddUObject`, `AddLambda`, `Bind*` 등으로 바인딩한 함수. 컨텍스트는 Broadcast/Execute 지점에서 가져온다.
  - Timer 콜백: 컨텍스트는 `SetTimer` 지점에서 가져온다.
  - 바인딩 위치의 컨텍스트는 쓰지 않는다. 추적할 수 없는 경로는 이유와 함께 Unknown으로 둔다.
- **호출 그래프:** 서버나 클라이언트 경로에서 호출되는 함수의 컨텍스트를 호출 지점에서 추론한다(Low 신뢰도, 기본 깊이 4).
  가상 함수 override, Blueprint 노출 함수, 추적할 수 없는 Delegate 바인딩, 람다, 맥락을 모르는 호출자가 있으면 Unknown으로 두고 그 이유를 보여준다.

`IsLocallyControlled()`와 프로젝트 고유 헬퍼(예: 직접 만든 `IsServer()`)는 **일부러 해석하지 않는다.**
자세한 모델, 근거, 한계는 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)에 있다.

## 설치

1. 빌드한다(아래 참고). 결과물은 `build/distributions/unreal-net-context-visualizer-0.4.0.zip`이다. 배포본은 `releases/`에 버전마다 하나씩 보관한다(0.2.0, 0.3.0, 0.4.0).
2. Rider → **Settings → Plugins → ⚙ → Install Plugin from Disk…** 에서 위 zip을 선택한다.
3. 설치하기 전에 이미 열려 있던 에디터는 탭을 다시 열어야 막대가 붙는다.

설정은 **Settings → Tools → Unreal Net Context Visualizer**에 있다.
- 전체 활성화, Server / Client / Both / Unknown 표시 여부(기본값: Server와 Client만 켜짐)
- Authority / Non-Authority 조건부 표시, High / Medium / Low 신뢰도 필터. 필터는 그리는 단계에서만 적용되며 분석 결과는 바뀌지 않는다.
- 호출 그래프 사용 여부와 최대 깊이(1~5)
- 위치: 거터 아이콘 열의 오른쪽 끝(기본, 3~5px), 줄 번호 오른쪽 거터, 텍스트 영역 오른쪽 가장자리, 오른쪽 여백 가이드
- 막대 두께, 프로젝트 헤더 인덱싱 여부
- Blueprint GAS 정책:
  - 추출 데이터를 쓸지 여부
  - Unreal Engine 폴더 (비우면 `.uproject`의 EngineAssociation으로 찾는다)
  - 자동 재추출 (기본 꺼짐)

메뉴는 **Tools → Unreal Net Context**에 있다(토글, 캐럿 위치 설명, 헤더 재스캔, Blueprint GAS 정책 추출).

## 빌드와 테스트

JDK 21이 필요하다. 여기서는 Rider에 번들된 JBR을 사용했다.

```powershell
$env:JAVA_HOME = "C:\Program Files\JetBrains\JetBrains Rider 2025.3.1\jbr"
.\gradlew.bat buildPlugin                 # 플러그인 zip
.\gradlew.bat :engine:test                # 분석 엔진 단위 테스트 (47개: 기본 19, 호출 그래프 6, GAS 6, Blueprint 정책 8, 콜백 8)
.\gradlew.bat :test -PtestPlatform=IC     # 헤드리스 에디터 통합/렌더링 테스트 (29개, IntelliJ IDEA 2025.3.1 다운로드)
.\gradlew.bat :test -PtestPlatform=IC --tests "*testIndexAndEditLatency" "-PrealProject=C:\path\Lyra" "-PrealFile=Source/LyraGame/Character/LyraCharacter.cpp" "-PrealBp=policies.json"
.\gradlew.bat :test -PtestPlatform=IC --tests "*testRealBlueprintExtraction" "-PrealProject=C:\path\Project" -PrealExtract=true   # 실제 UE로 추출 (선택)
.\gradlew.bat :engine:compare "-Pprevious=releases\unreal-net-context-visualizer-0.3.0.zip" "-Pbp=policies.json" "-Proots=C:\path\Project\Source"  # 이전 릴리스와 줄 단위 비교
.\gradlew.bat :engine:policycheck "-Pbp=policies.json" "-Proots=C:\path\Project\Source"   # C++ 정책 분석 vs 추출한 CDO
.\gradlew.bat :engine:callgraph "-Proots=C:\path\Project\Source" -Psamples=20   # 실제 프로젝트 호출 그래프 통계 + 표본
.\gradlew.bat :engine:gas "-Proots=C:\path\Project\Source"                        # GAS 정책 / ActivateAbility / 활성화 요청 리포트
.\gradlew.bat verifyPlugin                # JetBrains Plugin Verifier (설치된 Rider 대상)
.\gradlew.bat :engine:bulk "-Proots=C:\path\to\Project\Source"           # 대량 파싱 / 성능 점검
.\gradlew.bat :engine:analyze "-Pfile=C:\path\MyActor.cpp" "-Proot=C:\path\Source" "-Pbp=policies.json"  # 한 파일 분석 덤프 (프로젝트 전체 파이프라인)
```

`gradle.properties`의 `riderLocalPath`가 가리키는 Rider 설치본을 플랫폼으로 사용한다. 경로에 Rider가 없으면 `platformVersion`의 Rider를 내려받는다.

## 구조

- `engine/` — IDE에 의존하지 않는 순수 Kotlin 분석 엔진: 렉서, 구조 파서, 조건 해석기, 분석기, 헤더 인덱스
- `src/main/kotlin/com/uncv/ide/` — Rider 프런트엔드 통합: 에디터 컨트롤러, 렌더러, 헤더 인덱스 서비스, 설정, 액션
