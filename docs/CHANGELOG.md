# Changelog

## 0.4.0
- **Blueprint GAS 정책 추출** (Tools > Unreal Net Context > Extract Blueprint GAS Policies)
  - `UnrealEditor-Cmd`의 Python 커맨드릿으로 읽기 전용 스크립트를 실행한다. Blueprint `UGameplayAbility` 하위 클래스의 CDO에서 다음 값을 읽는다: NetExecutionPolicy, InstancingPolicy, NetSecurityPolicy, ReplicationPolicy.
  - 게임 프로젝트와 엔진은 수정하지 않는다. 실측 결과 프로젝트 파일 변경은 0건이었다.
  - 결과는 IDE 시스템 폴더의 JSON 하나(프로젝트당)에 저장한다.
  - 증분 추출: 바뀌지 않은 Blueprint는 다시 로드하지 않는다.
  - 오래됨 판정: `.uasset` 크기와 시각, 추출 이후 바뀐 콘텐츠를 본다. 오래된 데이터는 Low와 "outdated"로 표시한다. 자동 재추출은 선택 사항이다(기본 꺼짐).
  - 정책 합성: 클래스 자신, C++ 하위 클래스, Blueprint 하위 클래스(다단계 포함)의 합집합으로 계산한다.
  - 컴파일된 C++ CDO와 C++ 정적 분석이 다르면 표시한다.
- **AbilityTask 콜백** (UE 5.8로 검증한 6종: WaitGameplayEvent, PlayMontageAndWait, WaitTargetData, WaitDelay, WaitInputPress, WaitInputRelease)
  - 콜백의 컨텍스트는 Task의 `ReadyForActivation()` 호출 지점에서 가져온다.
- **Delegate / Timer / Lambda 콜백**
  - 바인딩과 실행(Broadcast/Execute)을 구분해 연결한다.
  - 람다는 별도 노드로 다룬다. Timer나 추적 가능한 Delegate에 넘겨졌을 때만 컨텍스트를 얻는다.
  - 추적할 수 없으면 이유와 함께 Unknown으로 남긴다.
- 호출 그래프에 연결 종류 3개를 추가했다: AbilityTask / Delegate / Timer callback. 각 연결에 근거와 링크 품질(verified / resolved / name-matched)을 남긴다.
- **UI**
  - 툴팁에 정책 출처 배지를 추가했다: `[C++]`, 주황색 `[C++ + BP]`
  - 상세 팝업에 섹션 2개를 추가했다: "Blueprint classes — Unreal Editor CDO extraction (not runtime)", "Callback paths"
  - 설정에 "Blueprint GAS Policies" 그룹을 추가했다.
- 파서: 클래스 멤버 변수와 함수 매개변수의 타입, 지역 변수 선언, `DECLARE_*DELEGATE*` / `DECLARE_EVENT*` 매크로를 인식한다.
- **테스트:** 엔진 47개(신규 16), IDE 29개(신규 5). 실제 프로젝트에서 v0.3.0과 비교한 결과 Server↔Client가 뒤집힌 줄은 0개였다.
- **기존 결과가 바뀌는 경우 (의도된 변경):**
  - Timer에 넘긴 람다는 SetTimer 지점의 컨텍스트를 가진다.
  - C++ 하위 클래스의 정책도 `ActivateAbility` 결과에 합쳐진다. 그래서 일부 결과가 Both나 Unknown으로 보수화될 수 있다.

## 0.3.0
- GAS NetExecutionPolicy 분석
  - 대상: LocalPredicted, LocalOnly, ServerInitiated, ServerOnly
  - 생성자 대입을 헤더와 cpp에 걸쳐, 상속 체인을 따라 찾는다
  - 엔진 기본값(LocalPredicted)과 엔진 어빌리티 클래스 값을 반영한다
  - 조건부 대입이나 런타임 대입이 있으면 판별 불가로 둔다
  - Abstract 클래스와 Blueprint override 가능성은 Low 신뢰도로 표시하고 "Not determined"에 남긴다
- ActivationMode를 별도 속성으로 추적한다
  - "GAS activation authority branch" / "Predicted activation path" / "Client confirmed activation" 표시
  - 정책과 모순되는 분기는 Unknown
  - PredictionKey는 측 판정에 쓰지 않는다
- GAS 활성화 API를 호출 그래프의 경계로 처리한다
  - 활성화 요청을 직접 / RPC 경유 / GameplayEvent로 분류하고, `StaticClass()` 인자로 대상 어빌리티에 연결한다
  - 정책별 엔진 동작을 설명한다
- `ActivateAbility`의 정책 규칙이 호출 그래프의 시작점이 된다
- 툴팁에 Policy를 추가했다. 상세 팝업에 NetExecutionPolicy / ActivationMode / Activation paths / From the call graph / Not determined 섹션을 추가했다
- 테스트: 엔진 31개(GAS 6개 추가), IDE 24개(GAS 2개 추가)

## 0.2.0
- GAS 활성화 권한과 Actor 권한을 분리했다
- 간결한 툴팁과 클릭으로 여는 상세 팝업을 추가했다
- 표시 필터: 컨텍스트, Authority 조건부, 신뢰도
- 호출 그래프 기반 컨텍스트 추론(Low 신뢰도)

## 0.1.0
- RPC / Authority / NetMode 분석, 거터 아이콘 열에 막대 표시
