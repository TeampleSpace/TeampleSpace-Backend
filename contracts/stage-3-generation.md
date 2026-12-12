# 발표 구성 생성과 입력 고정

`POST /v1/projects/{projectId}/outline-jobs`는 활성 팀원의 [생성 요청](examples/outline-job-request.json)을 받아 작업을 등록하고 202와 공통 `Job`을 반환한다. 작업 조회, 목록, 취소는 기존 작업 API를 사용한다. `type`은 `outline_generation`, `targetType`은 `outline`, `targetId`는 프로젝트 ID다.

- 구성의 현재 버전을 `expectedVersion`으로 보낸다. 같은 프로젝트의 준비된 자료 ID를 1개 이상 20개 이하로 지정할 수 있다. 선택 지시는 최대 1000자다.
- `mode`는 `replace`(기본값) 또는 `extend`다. `replace`는 생성한 결과로 구성 전체를 바꾼다. `extend`는 저장된 구성이 있을 때만 쓸 수 있고, 기존 항목의 ID, 제목, 설명, 근거를 그대로 두고 고른 자료로 만든 새 항목을 알맞은 자리에 넣거나 기존 항목에 근거를 덧붙인다. 제공자에게 기존 항목의 제목과 설명도 보낸다. 새 항목은 10개까지이고 결과가 구성 항목 상한을 넘으면 저장하지 않는다
- 권한 확인 후 `Idempotency-Key`를 검사한다. 동일 요청은 기존 202와 작업 ID를 반환한다. 새 요청은 현재 구성 버전을 비교하며 이미 진행 중인 구성 작업이 있으면 409를 반환한다.
- [고정 입력](examples/outline-job-input.json)에 구성 버전, 자료와 원문 개정, 자료 노트 버전, 모델과 프롬프트 버전을 저장한다. 제공자에게 선택한 자료의 제목, 본문, 자료 노트와 선택 지시를 보낸다. 자료별로 본문은 최대 16000자, 노트는 최대 4000자를 사용한다. 여러 자료를 선택하면 본문 48000자, 노트 12000자를 균등하게 나눈다. 긴 자료는 처음과 중간, 마지막 구간을 발췌한다. 새 구성 항목에는 발표 내용과 자세한 설명을 저장한다. 미선택 자료, 계정 및 내부 식별자는 보내지 않는다.
- 일시적인 제공자 오류는 작업 정책에 따라 같은 작업에서 내부 재시도한다. 잘못된 결과는 저장하지 않는다. 새로 요청하려면 현재 구성과 자료를 확인하고 새 키를 사용한다.
- 발행 직전 구성 버전, 자료의 사용 가능 상태와 고정 개정, 요청자의 접근 권한을 다시 검사한다. 다른 사람이 저장했거나 자료가 변경되면 `JOB_INPUT_STALE`로 종료한다. 취소된 작업은 기존 구성을 보존한다.
- 성공 시 [결과 참조](examples/outline-job-result.json)의 새 버전을 반환한다. 구성 전체는 기존 조회 API에서 읽는다.
- `GET /v1/capabilities`의 `featureFlags.outlineGeneration`이 false인 환경의 신규 요청은 503을 반환한다.

## 첫 발표 자료 생성

`POST /v1/projects/{projectId}/presentation-jobs`는 활성 팀원의 [생성 요청](examples/presentation-generation-request.json)을 받아 작업을 등록하고 202와 공통 `Job`을 반환한다. `type`은 `presentation_generation`, `targetType`은 `presentation`, `targetId`는 프로젝트 ID다. 작업 조회, 목록, 취소는 기존 작업 API를 사용한다.

- 저장된 구성과 디자인의 현재 버전, 선택한 자료 ID를 보낸다. 두 버전 중 하나라도 다르면 409와 두 현재 버전을 `currentVersions`에 담아 반환한다
- 이미 발표 자료가 있으면 `REGENERATION_NOT_ENABLED`(409)다. 다시 생성은 후속 범위다
- 구성 항목이 없거나 디자인을 정하지 않았으면 422다. 구성에 연결된 모든 근거는 선택한 자료에 포함되고 개정이 일치해야 한다. 일치하지 않으면 이전 원문을 최신 원문으로 자동 대체하지 않고 422로 거절해 사용자가 구성을 확인한 뒤 다시 요청하게 한다
- 권한 확인 후 `Idempotency-Key`를 검사한다. 같은 프로젝트에 진행 중인 생성 작업이 있으면 `REQUEST_IN_PROGRESS`다
- [고정 입력](examples/presentation-job-input.json)에 요청에서 확정한 [스냅샷](examples/presentation-generation-snapshot.json)과 모델, 프롬프트 개정을 저장한다. 제공자에게 구성 항목의 제목과 설명, 구성 생성과 같은 방식으로 발췌한 자료 본문과 노트, 디자인 지침 또는 참고 템플릿의 색상과 설명을 보낸다. 계정과 내부 식별자는 보내지 않는다
- 제공자는 발표 제목과 소개, 디자인 계열 하나, 구성 항목마다 한 장 이상의 제목과 핵심 문장, 핵심 수치, 키워드와 설명과 수치 1쌍에서 5쌍, 추천 배치(`cards`, `list`, `process`, `compare`, `statement`, `chart`, `array`, `stack`, `chain`), 마지막 정리 슬라이드의 글만 만든다. 수치는 자료에 근거한 값이 있을 때만 쓰고 없으면 빈 문자열이다. 좌표와 색은 서버가 정한다
- 서버는 여덟 가지 디자인 계열(`focus`, `editorial`, `pop`, `data`, `natural`, `swiss`, `bento`, `corporate`)마다 표지, 목차, 본문 배치, 정리 장을 따로 그린다. 미리보기는 템플릿 고유 계열을 쓴다. 생성할 때는 템플릿의 강조색, 보조색과 글꼴을 유지하고 자료에 맞춰 제공자가 고른 디자인 계열을 사용한다. 템플릿 없이 만들면 제공자가 고른 계열에 대표색과 글꼴을 쓰고, 대표색이 바탕과 거의 같으면 보이게 진하게 바꾼다. `pop` 계열은 기본 글꼴일 때 큰 제목에 `Gmarket Sans TTF`를 쓴다
- 구성 항목은 목차다. 제공자는 본문 슬라이드마다 속한 항목 번호를 적고, 내용이 많은 항목은 여러 장으로 나눈다. 본문은 30장까지이고 구성 항목이 더 많으면 항목 수까지다. 항목 번호가 없는 응답은 항목마다 한 장으로 본다
- 슬라이드는 표지, 구성 항목이 3개 이상이면 목차, 구성 항목 순서의 본문, 정리 순서다. 목차와 본문의 항목 번호는 구성 항목 기준이고 목차에는 항목마다 첫 슬라이드의 제목을 쓴다. 본문 아래에 해당 장에 실제로 사용한 자료의 제목을, 오른쪽 아래에 쪽 번호를 적는다. 구성 항목에 연결된 자료가 있으면 해당 자료만 인용할 수 있고, 연결된 자료가 없으면 선택한 자료에서 관련 근거를 고를 수 있다
- 본문 배치는 추천 배치를 먼저 쓰고, 항목 수가 맞지 않거나 글이 영역을 넘으면 카드나 목록으로 바꾼다. 카드와 목록이 이어지면 모양을 바꾸고, 배열의 인덱스, 스택, 연결된 노드는 주제의 구조를 보존해 편집 가능한 도형과 설명으로 그린다. 같은 단위의 수치 비교는 템플릿 전용 그래프나 공통 막대 그래프로 그린다. 슬라이드의 `layoutId`는 `title`, `agenda`, 본문 배치 이름, `summary` 중 하나다
- 글자 크기는 글 길이에 맞춰 줄이고 글상자 높이는 줄 수로 정한다. 제목류는 낱말 단위로 줄을 나눈 줄바꿈 문자를 넣어 저장한다
- 제목색이 배경과 3:1 대비가 안 되면 제목은 본문색을 쓴다. 강조색도 배경과 대비가 낮으면 제목색으로 바꾸고, 작은 글자는 4.5:1 대비를 지킨다. 직접 입력에서 프로젝트 글꼴을 고르면 텍스트의 `fontFamily`는 `ProjectFont-{fontAssetId}`이고, 화면은 그 글꼴 파일을 이 이름으로 등록해 그린다
- 항목 번호가 순서를 벗어나거나 빠진 항목이 있거나 본문 수가 상한을 넘거나 제목, 키워드, 설명이 글상자에 넘치는 길이면 저장하지 않고 남은 시도 횟수 안에서 다시 생성한다. 시도를 다 쓰면 `JOB_PRESENTATION_INVALID_RESULT`로 끝낸다. 핵심 문장과 수치는 비어 있어도 되므로 길이를 넘으면 비우고 계속한다. 일시적인 제공자 오류도 같은 방식으로 다시 시도한다
- 빈 스택에서 시작한 실습은 인용한 연산과 원소 순서를 확인해 단계별 상태를 편집 가능한 요소로 그린다. 이전 버전으로 대기 중인 작업은 등록할 때의 요청 형식으로 처리한다
- 발행 직전 요청자의 접근 권한, 구성과 디자인 버전, 자료의 고정 개정, 발표 자료가 아직 없는지를 다시 검사한다. 바뀌었으면 `JOB_INPUT_STALE`, 권한이 회수됐으면 `JOB_PRESENTATION_ACCESS_REVOKED`로 끝내고 아무것도 저장하지 않는다
- 성공하면 발표 자료와 슬라이드, 요소를 한 트랜잭션에서 만들고 `presentation.replaced` 이벤트를 보낸다. 이벤트의 `presentationVersion`과 `generation`은 1이다. [결과 참조](examples/presentation-job-result.json)의 발표 ID로 동기화 스냅샷을 다시 읽는다
- `GET /v1/capabilities`의 `featureFlags.presentationGeneration`이 false인 환경의 신규 요청은 503을 반환한다

## 발표 대본 키워드

| 요청 | 본문 | 성공 응답 |
| --- | --- | --- |
| POST /v1/presentations/{presentationId}/script-jobs | 없음 | 202 Job |
| GET /v1/presentations/{presentationId}/script | 없음 | 200 PresentationScript |

- 활성 팀원만 요청하고 조회한다. 팀원이 아니면 `NOT_FOUND`다. 생성 요청은 `Idempotency-Key`가 필수다
- 작업의 `type`은 `presentation_script`, `targetType`은 `presentation`, `targetId`는 발표 자료 ID다. 같은 발표 자료에 진행 중인 대본 작업이 있으면 새로 만들지 않고 그 작업을 돌려준다. 새 작업은 사용자마다 한 시간에 10번까지다
- 발표 전체를 한 번에 만든다. 슬라이드마다 글상자의 글을 보내고 키워드 3개에서 6개와 다음 슬라이드로 넘어가는 한 줄을 받는다. 마지막 슬라이드의 한 줄은 마무리다. 글이 없는 슬라이드는 묻지 않고 빈 키워드와 null 전환 멘트로 저장한다. 슬라이드 하나만 다시 만드는 요청은 없다
- 키워드 수가 범위를 벗어나거나 키워드가 40자, 전환 멘트가 200자를 넘거나 여러 줄이면 `JOB_SCRIPT_INVALID_RESULT`로 끝낸다. 일시적인 제공자 오류는 남은 시도 횟수 안에서 다시 시도하고 다 쓰면 `JOB_SCRIPT_PROVIDER_UNAVAILABLE`이다. 요청자의 접근이 회수되면 `JOB_SCRIPT_ACCESS_REVOKED`, 그 사이 발표 자료를 다시 만들었으면 `JOB_INPUT_STALE`이다
- 실패하면 이전 대본을 그대로 둔다. 성공하면 슬라이드별 대본을 덮어쓰고 [결과 참조](schemas/api.schema.json)의 `PresentationScriptResult`를 담는다. 그 사이 지운 슬라이드는 건너뛴다
- 조회의 `slides`는 지금 슬라이드 순서대로 모두 담는다. 대본이 없는 슬라이드는 `keywords: []`, `transition: null`, `stale: true`다. 대본을 만들 때 본 글과 지금 글상자의 글이 다르면 `stale: true`다. 대본을 만든 적이 없으면 `generation`은 null이다. `job`은 가장 최근 대본 작업이고 없으면 null이다
- `featureFlags.presentationScript`가 false인 환경의 생성 요청은 `SERVICE_UNAVAILABLE`이고 조회는 동작한다. 구독이 켜져 있으면 자료 AI 한도에서 1회 차감한다

## 승인 요청

| 요청 | 본문 | 성공 응답 |
| --- | --- | --- |
| POST /v1/projects/{projectId}/requests | ChangeRequestCreate | 201 ChangeRequest |
| GET /v1/projects/{projectId}/requests | 없음 | ChangeRequestList |
| POST /v1/requests/{requestId}/approve | 없음 | ChangeRequest |
| POST /v1/requests/{requestId}/reject | 없음 | ChangeRequest |
| POST /v1/requests/{requestId}/cancel | 없음 | ChangeRequest |

- AI 구성 만들기(`outline_generation`), PPT 만들기(`presentation_generation`), 디자인 변경(`design_change`)을 바로 실행하지 않고 팀원에게 승인을 요청한다. `payload`는 각 작업의 기존 요청 본문이다
- 요청은 `Idempotency-Key`가 필수다. 같은 프로젝트에 같은 종류의 요청이 기다리고 있으면 `REQUEST_IN_PROGRESS`다
- 요청자가 아닌 활성 팀원 한 명이 승인하면 요청자의 이름으로 기존 작업 등록이나 디자인 저장을 실행한다. 이때 기존 검사를 그대로 다시 하고, 요청 뒤에 구성이나 디자인이 바뀌었거나 다른 검사에 걸리면 요청은 `failed`가 되며 `error`에 이유를 남긴다. 성공하면 `approved`이고 `result`에 작업 `jobId`나 `designVersion`을 담는다
- 요청자는 자기 요청을 승인하거나 거절할 수 없고 취소만 할 수 있다. 다른 팀원은 취소하지 못한다. 어기면 `FORBIDDEN`이다
- 이미 처리된 요청이나 다른 사람이 승인하는 중인 요청을 다시 처리하면 `REQUEST_NOT_PENDING`이다. 승인하던 서버가 멈춰 2분 넘게 끝나지 않은 요청은 다시 승인할 수 있고, 같은 요청으로 실행해 두 번 실행되지 않는다. 20시간 넘게 멈춘 요청은 이미 실행됐는지 알 수 없어 다시 승인하면 `failed`로 닫는다
- 기존 작업 등록과 디자인 저장 경로는 그대로 열려 있다. 팀원이 혼자인 프로젝트는 화면이 기존 경로로 바로 실행한다
- 요청을 만들면 `request.created`, 처리하면 `request.updated` 이벤트를 보낸다. payload는 requestId, type, state이고 받은 화면은 요청 목록을 다시 읽는다

