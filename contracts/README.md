# 공통 계약

프론트엔드와 백엔드가 함께 쓰는 요청, 응답, 문서 형식의 기준이다.
프론트엔드는 이 폴더를 복사해 쓰고 형식이나 오류 코드를 따로 만들지 않는다.

이 문서의 기준은 설계서와 지금의 구현으로 백엔드가 정리한 것이다.
프론트엔드가 반영해 확인한 내용은 프론트엔드 저장소의 계약 기록에 남긴다.
실제 API는 각 기능을 개발하는 단계에서 구현하며 어디까지 구현했는지는 아래 구현 상태에 적는다.

## 구성

| 경로 | 내용 |
| --- | --- |
| `schemas/document.schema.json` | 발표 문서, 슬라이드, 요소, 출처 연결 형식. schemaVersion 1 |
| `schemas/api.schema.json` | 오류, 요소 수정 요청과 응답, 이벤트, 작업, 기능 지원 정보, 세션 초기 정보, 동기화 스냅샷 |
| `schemas/stage-1.schema.json`, `stage-1.md` | 인증, 계정, 프로젝트, 팀원, 초대 |
| `schemas/stage-2.schema.json`, `stage-2.md` | 자료, 업로드, 원문, 팀 메모와 작업의 경로, 권한, 상태 전이 |
| `schemas/billing.schema.json`, `billing.md` | 요금제, 내 구독과 사용량, 결제와 카드 등록 |
| `error-codes.json` | 오류 코드와 HTTP 상태, 근거 |
| `examples/` | 형식별 예제 |
| `examples/invalid/` | 스키마가 거절해야 하는 예제 |
| `examples/manifest.json` | 예제와 스키마의 짝, 통과 여부 기대값 |
| `examples/assets/` | 예제 문서가 참조하는 이미지. 파일 이름이 fileObjectId다 |
| `CHANGELOG.md` | 계약이 바뀐 내용과 프론트엔드가 다시 복사할 때 볼 것 |

`examples/presentation.json`이 편집기 실험과 파일 출력 실험이 함께 쓰는 문서 예제다.
한글, 긴 문장, 줄바꿈, 도형, 이미지, 회전, 출처 연결이 들어 있다.

## 프론트에서 쓰는 방법

`contracts` 폴더를 그대로 복사해 사용한다. 복사한 커밋을 기록해 두고 계약이 바뀌면 `CHANGELOG.md`를 보고 다시 복사한다.

검증은 ajv 8의 2020 판으로 확인했다.

```ts
import Ajv2020 from "ajv/dist/2020";
import documentSchema from "./contracts/schemas/document.schema.json";
import apiSchema from "./contracts/schemas/api.schema.json";

const ajv = new Ajv2020({ schemas: [documentSchema, apiSchema] });

const validatePresentation = ajv.getSchema("document.schema.json");
const validateError = ajv.getSchema("api.schema.json#/$defs/ErrorResponse");
```

`manifest.json`의 각 항목을 돌며 `schema`로 검증한 결과가 `valid`와 같은지 확인하면 백엔드 테스트와 같은 검사가 된다.
예제 파일은 화면 테스트 데이터로 그대로 쓸 수 있다.

## 공통 규칙

- 공개 경로는 `/v1`로 시작한다
- 식별자는 소문자 UUID 문자열, 시간은 UTC ISO 8601, 좌표는 캔버스 단위다
- 버전은 1부터 시작하는 정수이고 JavaScript 안전 정수 범위 안에 있다
- 이벤트 식별자와 이벤트 커서는 문자열로 주고받는다. 클라이언트는 같은지 비교하고 그대로 돌려줄 뿐 크기를 비교하거나 계산하지 않는다

### 버전 범위

서로 다른 범위의 버전은 비교하지 않는다.

| 이름 | 범위 | 증가 조건 |
| --- | --- | --- |
| `userVersion` | 프로필, 계정 연결 상태 | 프로필, 로그인 수단 변경 |
| `projectVersion` | 이름, 주제, 소유권, 삭제 상태 | 해당 정보 변경 |
| `membershipVersion` | 한 사용자와 프로젝트의 관계 | 참여, 퇴장, 소유권 변경 |
| `materialVersion` | 자료 정보와 처리 상태 | 제목, 설명, 현재 원문, 분석 상태 변경 |
| `sourceVersion` | 자료 안의 원문 개정 번호 | 마크다운 본문 변경, 분석 성공으로 새 개정이 생길 때 |
| `noteVersion` | 자료 팀 메모 | 팀 메모 저장. 아직 쓰지 않은 메모는 0 |
| `outlineVersion` | 발표 구성 전체 | 항목, 순서, 근거 변경 |
| `designVersion` | 디자인 설정 | 디자인 저장 |
| `generation` | 전체 생성 세대 | 전체 생성 결과 게시 |
| `presentationVersion` | 문서 내용 전체 | 요소, 슬라이드, 순서 변경. 한 번 바뀔 때 1씩 오른다. 승인, 댓글, 묶음 닫기는 올리지 않는다 |
| `orderVersion` | 슬라이드 목록과 순서 | 추가, 삭제, 순서 변경 |
| `slideVersion` | 슬라이드 내용 | 그 안의 요소 변경 포함 |
| `elementVersion` | 요소 하나 | 요소 수정, 삭제 |

### 헤더

| 헤더 | 방향 | 용도 |
| --- | --- | --- |
| `Idempotency-Key` | 요청 | 문서를 바꾸는 모든 요청에 필수. 재시도할 때 같은 값을 다시 보낸다 |
| `X-CSRF-Token` | 요청 | GET이 아닌 모든 요청에 세션 초기 정보의 `csrfToken`을 싣는다 |
| `Last-Event-ID` | 요청 | 이벤트 구독을 다시 연결할 때 마지막으로 받은 `eventId`를 보낸다 |
| `X-Request-Id` | 응답 | 모든 응답에 서버가 만든 요청 식별자가 온다. 오류 본문의 `requestId`와 같은 값이다. 클라이언트가 보낸 값은 쓰지 않는다 |
| `Retry-After` | 응답 | 429, 다시 시도할 수 있는 503, `REQUEST_IN_PROGRESS` 응답에 초 단위로 온다. 그 전에는 같은 요청을 다시 보내지 않는다 |

## 문서 형식

편집기, 최초 생성 결과, 파일 출력이 같은 형식을 쓴다.

- 발표 문서는 `slideIds`로 순서를, `slides`로 내용을 가진다. 슬라이드도 `elementIds`와 `elements`를 가진다
- 슬라이드의 선택 항목 `background`는 단색 `{ type: color, color }`, 그라디언트 `{ type: gradient, startColor, endColor, angle }`, 이미지 `{ type: image, fileObjectId, url, fit }` 가운데 하나다. 그라디언트는 도형의 `gradient`와 같은 뜻이다. 이미지의 `url`은 서버가 정하고 `fit`은 `cover` 또는 `contain`이며 없으면 `cover`로 본다. 배경은 모든 요소 아래에 그린다. 정하지 않은 슬라이드에는 항목이 없다
- 요소 종류는 `text`, `shape`, `image`이고 종류에 따라 `content`와 `style`이 정해진다
- 도형의 선택 항목 `style.gradient`는 시작 색 `startColor`, 끝 색 `endColor`, 각도 `angle`로 선형 그라디언트를 지정한다. 각도는 CSS와 같이 위쪽이 0도, 오른쪽이 90도이며 0에서 360까지 허용한다. 이 항목이 있으면 `fill`보다 우선하고 생략하면 기존 단색 또는 채우기 없음을 사용한다
- 박스의 `style.cornerRadius`는 캔버스 픽셀 단위다. 화면에서 보이는 반경은 짧은 변의 절반까지다. 모든 도형에 받지만 그릴 때는 사각형과 말풍선만 쓴다
- 도형 `content.shape`는 `rect`, `ellipse`, `line`, `triangle`, `star`, `polygon`, `bubble`이다. `line`은 상자의 왼쪽 가운데에서 오른쪽 가운데로 긋고 방향은 `rotation`이며 상자 높이는 그리는 데 쓰지 않는다. `fill`은 쓰지 않지만 다른 도형처럼 키는 있어야 하고 null이어도 된다. `triangle`은 꼭짓점이 위인 이등변 삼각형, `bubble`은 꼬리가 아래 왼쪽인 둥근 사각형 말풍선이다
- `star`는 `content.points`(4에서 12 정수, 없으면 5)와 `content.innerRatio`(0.2에서 0.8, 없으면 0.5), `polygon`은 `content.sides`(5에서 12 정수, 없으면 6)를 둘 수 있다. 다른 도형에 오면 거절하고 서버는 없는 값을 채우지 않는다
- 모든 도형의 `style.strokeDash`는 `solid`, `dash`, `dot`이고 없으면 `solid`다. 선의 `style.lineStart`, `style.lineEnd`는 `none` 또는 `arrow`이고 없으면 `none`이다. 화살표는 `line`에 `lineEnd: arrow`다
- 선 끝 모양은 `line`에만, `gradient`는 `line`이 아닌 도형에만 둔다. 수정에서 `content`나 `style` 한쪽만 보내도 저장된 다른 쪽과 맞춰 보고 맞지 않으면 `VALIDATION_FAILED`다. 예를 들어 `lineEnd`가 있는 선을 `content`만 바꿔 사각형으로 만들 수 없고 `style`에서 선 끝 모양을 함께 빼서 보내야 한다. 예제는 [element-shape-line-arrow.json](examples/element-shape-line-arrow.json)과 [element-shape-star.json](examples/element-shape-star.json)이다
- 요소 종류에 `table`(표)이 있다. 프론트는 모르는 종류를 자리만 표시한다. 표 `content.cells`는 행 배열이고 각 행은 셀 배열이다. 행은 1에서 20개, 열은 1에서 10개이고 모든 행의 셀 수가 같다. 셀은 `{ text, fill?, color?, bold?, align? }`이고 `text`는 500자(글자 수)까지, `fill`은 색 또는 null이다. 병합 셀은 없다. 선택 값 `columnWidths`는 열 수만큼, `rowHeights`는 행 수만큼의 양수 상대 비율이고 없으면 균등이다. `headerRow`가 true이면 첫 행에 `style.headerFill`과 `style.headerColor`를 쓴다. 예제는 [element-table.json](examples/element-table.json)이다
- 표 `style`의 필수 항목은 `fontFamily`, `fontSize`, `color`, `borderColor`(색 또는 null), `borderWidth`(0 이상)이고 선택 항목은 `fill`(색 또는 null), `headerFill`, `headerColor`, `align`, `verticalAlign`, `lineHeight`와 공통 항목이다. 글꼴 이름과 글자 크기의 상한은 글상자와 같다
- 표는 셀 하나를 고쳐도 `content`를 통째로 보낸다. 같은 표를 두 사람이 동시에 고치면 나중 저장이 `VERSION_CONFLICT`다. `content`의 64KB 상한은 표에도 같아서 가장 큰 표에 긴 글을 채우면 `VALIDATION_FAILED`다. AI 슬라이드 수정과 발표 대본 생성은 글상자만 읽고 표의 글은 읽지 않는다
- 요소 종류에 `chart`(차트)가 있다. 차트 `content`는 `kind`(`bar`, `line`, `pie`), `categories`(1자에서 50자 글 1개에서 20개), `series`(1개에서 6개의 `{ name, values }`)와 선택 값 `title`(100자)이다. `name`은 50자까지이고 `values`는 수 배열이며 길이가 `categories`와 같다. 값은 유한한 수이고 절댓값이 1조 미만이다. 글 길이는 글자 수로 센다. 예제는 [element-chart.json](examples/element-chart.json)이다
- `pie`는 첫 계열만 그린다. 계열이 여러 개 와도 받아 저장하지만 그리지 않는다. 첫 계열의 값은 0 이상이어야 하고 모두 0이면 받은 뒤 화면이 빈 원으로 그린다. `kind`만 바꾸는 수정도 `content`를 통째로 보내므로 이 조건은 보낸 `content` 안에서 판정한다
- 차트 `style`의 필수 항목은 `fontFamily`, `fontSize`, `color`, `palette`(색 1개에서 12개)이고 선택 항목은 `showLegend`(없으면 true), `showValues`(없으면 false)와 공통 항목이다. `palette`는 계열 순서대로 쓰고 모자라면 처음부터 다시 쓰며 `pie`는 항목 순서대로 쓴다. 발표 생성이 그리는 차트는 지금처럼 도형과 글상자다. AI 슬라이드 수정과 발표 대본 생성은 차트의 글을 읽지 않는다
- 글상자 `content.ranges`는 서식 구간 배열이고 200개까지다. 구간은 `start`, `end`와 서식 `bold`, `italic`, `underline`, `strike`(boolean), `color`(`#RRGGBB`)를 담고 서식이 하나 이상 있어야 한다. 위치는 `text`의 UTF-16 코드 단위(JS 문자열 인덱스)이고 줄바꿈은 한 단위다. 글 길이 2000자는 글자 수로 세지만 구간 위치는 UTF-16으로 세므로 이모지 하나는 두 단위다. `start`는 0 이상이고 `end`보다 작으며 `end`는 글의 UTF-16 길이 이하다. `start` 순으로 정렬하고 겹치지 않아야 하며 맞닿는 것은 된다. 대리 쌍 가운데를 자르지 않는 것은 보내는 쪽이 지킨다. 맞지 않으면 추가와 수정 모두 `VALIDATION_FAILED`다. 예제는 [element-text-ranges.json](examples/element-text-ranges.json)이다
- `content`는 통째로 바뀌므로 `text`를 바꾸는 수정은 `ranges`도 같이 보낸다. `ranges` 없이 `text`만 보내면 구간이 사라진다. AI 슬라이드 수정을 적용하면 글 전체에 걸린 구간은 새 글 전체로 늘리고, 일부에 걸린 구간은 덮던 글이 새 글에 그대로 있으면 원래 시작에 가장 가까운 자리로 옮기며 없으면 지운다. 옮긴 구간이 앞 구간과 겹치면 뒤의 것을 지운다. 변경 기록의 전 상태에는 구간까지 남아 그 `content`를 다시 보내면 구간이 돌아온다
- 글상자 `style`의 선택 항목 `italic`, `underline`, `strike`(boolean, 구간 값과 둘 중 하나라도 true이면 적용), `list`(`none`, `bullet`, `number`, 줄 하나가 항목 하나), `verticalAlign`(`top`, `middle`, `bottom`), `letterSpacing`(글자 크기에 대한 배수, -0.2에서 2)을 넣을 수 있다. 구간의 `bold`가 true이면 700으로 그리고 글상자 `fontWeight`가 700 이상이면 그대로다
- 모든 요소의 `style`에 공통 선택 항목 `opacity`(0에서 1), `shadow`, `locked`, `groupId`(UUID), `flipX`, `flipY`(boolean)를 넣을 수 있다. 이미지의 `style`은 이 항목만 받는다. `shadow`는 `color`, `blur`(0에서 100), `offsetX`와 `offsetY`(각각 -100에서 100, 캔버스 단위), `opacity`(0에서 1)를 모두 담는다. 예제는 [element-shape-common-style.json](examples/element-shape-common-style.json)이다
- 서버는 공통 항목을 저장만 한다. 잠긴 요소의 수정을 거절하지 않고 같은 `groupId`의 짝을 보지 않는다. 같은 슬라이드에서 `groupId`가 같은 요소가 한 묶음이다. 없는 항목은 응답에도 없다
- 이미지는 `fileObjectId`로만 참조한다. 임의 외부 URL은 넣을 수 없다
- 이미지 응답의 `content`에는 받기 주소 `url`과 근거 자료 `materialId`가 늘 담긴다. 둘 다 서버가 정하고 요청에 넣어도 저장한 값을 쓴다. 직접 넣은 이미지의 `materialId`는 null이다
- 출처 연결은 자료, 개정, 개정 번호를 고정한다. 자료가 지워지면 `sourceDeleted`로 표시한다

스키마로 표현하지 못하는 조건은 서버가 따로 검사한다.

- `slideIds`와 `slides`, `elementIds`와 `elements`의 식별자와 순서가 같다
- 슬라이드의 `presentationId`, `generation`이 문서와 같고 요소의 `slideId`가 슬라이드와 같다
- 좌표와 크기는 소수 넷째 자리까지 저장한다

## 요소 수정과 재시도

요청은 `ElementPatchRequest`, 성공 응답은 `MutationResponse`다.
`patch`에 보낸 `geometry`, `content`, `style`은 항목마다 통째로 교체된다. 보내지 않은 항목은 그대로다.

서버는 아래 순서로 처리한다.

1. 인증과 프로젝트 참여 여부를 확인한다
2. 같은 멱등키의 기존 결과를 버전 검사보다 먼저 찾는다. 같은 키와 같은 본문이면 처음과 같은 상태 코드와 응답을 돌려준다. 충돌 같은 거절 결과도 그대로 돌려준다
3. 같은 키인데 본문이 다르면 `IDEMPOTENCY_KEY_REUSED`, 같은 키를 처리하는 중이면 `REQUEST_IN_PROGRESS`와 `Retry-After`를 돌려준다
4. 새 요청일 때만 `generation`과 `baseVersion`을 검사하고 문서 변경, 변경 이력, 이벤트, 멱등 결과를 한 트랜잭션으로 저장한다

클라이언트 규칙은 다음과 같다.

- 응답을 받지 못했으면 멱등키, `clientMutationId`, 본문 전체를 그대로 다시 보낸다
- 다음 편집부터 새 멱등키와 새 `clientMutationId`를 만든다
- `clientMutationId`는 응답과 이벤트를 자기 요청과 잇는 값이다. 멱등키를 대신하지 않는다
- `VERSION_CONFLICT`는 자동으로 다시 보내 덮어쓰지 않는다. 응답의 `currentVersions`에는 현재 버전만 있으므로 최신 내용은 이미 받은 이벤트나 동기화 스냅샷에서 얻는다
- 멱등 결과 보관 기간이 지나면 다시 보내지 않고 동기화 스냅샷을 읽어 비교한다

### 편집 묶음

저장할 때마다 검토 이력이 생기지 않도록 연속 저장을 `editGroupId`로 묶는다.

- 같은 작성자, 편집 세션, 세대, 요소의 연속 수정이 하나의 변경이 된다. 묶음 식별자는 처음 만든 작성자, 편집 세션, 요소에만 쓸 수 있고 다르게 쓰면 `VALIDATION_FAILED`다
- 묶음이 열릴 때 `change.created`, 닫힐 때 `change.finalized` 이벤트가 한 번씩 나간다. 그 사이의 내용은 `element.updated`로 전달된다
- 열린 묶음은 승인할 수 없다. 닫힌 묶음의 처음 이전 내용과 마지막 이후 내용은 바뀌지 않는다

묶음은 아래 경우에 닫힌다.

| 경우 | 누가 판단하나 | 방법 |
| --- | --- | --- |
| 2초 동안 저장이 없음 | 서버 | 서버가 요청을 받은 시각으로 판단한다. 같은 프로젝트의 다음 쓰기나 변경 조회 때 닫는다 |
| 묶음을 연 지 30초가 지남 | 서버 | 위와 같다 |
| 다른 작성자가 같은 요소를 수정 | 서버 | 그 수정을 저장할 때 닫는다 |
| 같은 편집 세션이 다른 요소를 저장 | 서버 | 그 저장을 처리할 때 이전 요소의 묶음을 닫는다 |
| 입력란을 벗어남, 다른 요소나 슬라이드로 이동, 편집 종료, 발표나 내보내기 전 저장 밀어내기 | 클라이언트 | `finalizeGroup`이 true인 요청을 보낸다 |

- 시간 기준은 서버가 판단하므로 클라이언트는 시간 때문에 닫는 요청을 보내지 않아도 된다. 보내더라도 문제는 없다
- `finalizeGroup`이 true인 요청은 `patch`와 함께 보내 마지막 저장과 닫기를 한 번에 할 수 있다
- `patch` 없이 보내면 묶음만 닫는다. 내용 버전은 오르지 않고 멱등키와 `clientMutationId`는 새로 만든다. 이때는 세대만 확인하고 `baseVersion`은 확인하지 않는다
- 닫힌 묶음의 `editGroupId`로 저장하거나 닫는 요청을 보내면 `EDIT_GROUP_CLOSED`가 온다. 저장이었다면 최신 상태를 확인한 뒤 새 묶음으로 다시 보내고, 닫는 요청이었다면 이미 닫힌 것으로 본다
- 브라우저가 닫는 요청을 보내지 못해도 서버가 시간 기준으로 닫는다

## 오류

모든 오류는 `ErrorResponse` 형식이다. 코드와 상태는 `error-codes.json`에 있다.

- 충돌이면 `currentVersions`, 입력 내용 오류면 `fieldErrors`가 함께 온다. `VERSION_CONFLICT`에는 그 요청이 비교한 범위의 현재 버전이 늘 담긴다
- `RATE_LIMITED`와 `REQUEST_IN_PROGRESS`에는 늘 `Retry-After`가 온다. 같은 종류의 변경 요청이 이미 기다리고 있을 때의 `REQUEST_IN_PROGRESS`도 같다
- 여러 요청이 같은 데이터를 동시에 잠가 DB 교착이나 잠금 대기 초과가 나면 아무것도 저장하지 않고 503 `SERVICE_UNAVAILABLE`과 `Retry-After`로 응답한다. 같은 멱등키로 다시 보내면 된다
- `1e400`처럼 서버가 수로 다룰 수 없는 값은 422 `VALIDATION_FAILED`다
- 잘못된 JSON, 허용하지 않는 메서드, 지원하지 않는 본문 형식처럼 프레임워크가 거절한 요청도 같은 형식이다. HTTP 상태와 `Allow` 같은 헤더는 원래대로 온다
- 응답의 `message`는 코드마다 정해 둔 문구다. 파서 메시지, 예외 이름, 요청 내용은 들어가지 않는다
- 예상하지 못한 오류는 `INTERNAL_ERROR`와 500으로 오고 원인은 같은 요청 식별자로 서버 로그에서 찾는다
- 클라이언트는 상태 코드가 아니라 `code`로 처리 방법을 고른다. 모르는 코드는 상태 코드에 따라 처리한다

주소 자체를 해석할 수 없는 요청은 서블릿 컨테이너가 먼저 거절해 이 형식이 아닌 400이 온다. 요청 식별자도 붙지 않는다.

## 슬라이드와 요소의 추가, 삭제, 순서 변경

다섯 명령 모두 `Idempotency-Key`가 필수이고 요소 수정과 같은 순서로 처리한다. 성공 응답은 `MutationResponse`다.

| 명령 | 비교하는 버전 | 응답에 싣는 것 |
| --- | --- | --- |
| 슬라이드 추가와 복제 | `generation`, `orderVersion` | 새 슬라이드 `resource`, 바뀐 뒤의 `slideIds` |
| 슬라이드 삭제 | `generation`, `orderVersion` | 슬라이드 `tombstone`, 바뀐 뒤의 `slideIds` |
| 슬라이드 순서 변경 | `generation`, `orderVersion` | 바뀐 뒤의 `slideIds` |
| 요소 추가 | `generation` | 새 요소 `resource` |
| 요소 삭제 | `generation`, 요소의 `baseVersion` | 요소 `tombstone` |

- 새 슬라이드와 새 요소의 식별자는 클라이언트가 만든다. 이미 쓰인 식별자는 `VALIDATION_FAILED`다
- 슬라이드 추가는 `afterSlideId` 바로 뒤에 넣는다. null이거나 없으면 맨 앞이다
- 슬라이드 추가에 `sourceSlideId`를 보내면 그 슬라이드를 복제한다. 원본의 `layoutId`, `background`, 지우지 않은 요소를 복사하고 `resource`에 복사된 요소가 모두 담긴다. 원본은 이 발표의 지금 세대에 남은 슬라이드여야 하고 아니면 `VALIDATION_FAILED`와 `fieldErrors`의 `sourceSlideId`다. 다른 프로젝트의 슬라이드도 같은 오류다. `layoutId`를 함께 보내면 `VALIDATION_FAILED`다
- 복사한 요소는 서버가 새 식별자를 만들고 버전 1에서 시작한다. 위치와 크기, 회전, 쌓임 순서(같은 `z` 안의 순서 포함), 내용, 스타일, `sourceRefs`, 이미지의 `fileObjectId`, `url`, `materialId`는 그대로다. `style.groupId`는 원본 묶음마다 새 값 하나로 바뀌어 복사본 안에서는 묶음이 이어지고 원본과는 끊긴다. 복제는 변경 이력에 남지 않는다
- 슬라이드 순서 변경은 지금 있는 슬라이드를 빠짐없이 한 번씩 담은 전체 순서를 보낸다. 빠지거나 겹치면 `VALIDATION_FAILED`다
- 슬라이드 목록을 바꾸는 명령은 `orderVersion`이 다르면 덮어쓰지 않고 `VERSION_CONFLICT`와 `currentVersions`를 돌려준다. 받은 쪽은 이벤트나 동기화 스냅샷으로 최신 순서를 얻은 뒤 사용자가 다시 시도한다
- 슬라이드 목록이 바뀌면 `presentationVersion`과 `orderVersion`이 함께 1씩 오른다. 요소가 생기거나 지워지면 그 슬라이드의 `slideVersion`과 `presentationVersion`이 1씩 오른다
- 삭제는 표시만 남긴다. 지운 슬라이드와 요소는 스냅샷에 나오지 않고 `tombstone`의 `version`은 지울 때 올린 버전이다. 지운 슬라이드에 있던 요소와 지운 요소의 수정은 `VERSION_CONFLICT`다
- 마지막 남은 슬라이드는 지울 수 없고 `VALIDATION_FAILED`다
- 슬라이드 수정 `PATCH /v1/slides/{slideId}`는 `SlideUpdateRequest`로 `patch.background`만 바꾼다. null이면 배경을 지운다. `generation`만 비교하고 슬라이드 버전은 비교하지 않아 마지막 저장이 이긴다. 저장하면 `slideVersion`과 `presentationVersion`이 1씩 오르고 같은 값을 다시 저장해도 오른다. 응답에는 바뀐 뒤의 `background`(지웠으면 null)와 `slideVersion`, `presentationVersion`, `generation`이 담긴다. 이미지 배경은 요소 이미지와 같이 그 프로젝트의 PNG, JPEG, WebP 파일만 되고 `url`을 보내면 `VALIDATION_FAILED`다. 변경 이력에는 남지 않는다
- 요소 추가는 내용과 스타일을 요소 종류에 맞게 검증한다. 글상자 글은 2000자, 글꼴 이름은 100자, 글자 크기는 400, 이미지 설명은 255자까지다. `content`와 `style`은 각각 JSON으로 64KB까지다. 넘으면 추가와 수정 모두 `VALIDATION_FAILED`다. 슬라이드 하나에 요소는 200개까지이고 넘는 추가는 `VALIDATION_FAILED`와 `fieldErrors`의 `element`, `LIMIT_EXCEEDED`다. 이미지는 그 프로젝트에 올린 PNG, JPEG, WebP 파일만 놓을 수 있고 GIF와 다른 프로젝트 파일은 `VALIDATION_FAILED`다. 올리기와 받기는 메모 이미지와 같은 주소를 쓴다
- 발표 생성은 슬라이드의 근거 자료 중 첫 이미지 파일 자료를 그 슬라이드에 놓고 `materialId`를 담는다. 이 슬라이드는 글과 도형의 가로 폭을 줄여 오른쪽에 4:3 칸(x 896, y 240, 320x240)을 비우고 이미지는 칸 가운데에 비율을 지켜 놓인다. 글이 길어 줄인 폭에 들어가지 않으면 원래 폭으로 만들고 빈 자리를 찾는다. 캔버스를 덮는 배경 말고는 글상자, 도형과 겹치지 않으며 자리가 없거나 놓지 못하면 이미지 없이 만들고 생성은 실패하지 않는다
- 지워지는 요소의 열린 편집 묶음은 닫는다

## 이벤트

- SSE의 `id`는 `eventId`, `event`는 `type`, `data`는 `Event` 형식의 JSON이다
- 구독은 동기화 스냅샷의 `eventCursor` 다음부터 시작한다
- 같은 `eventId`를 다시 받으면 버린다
- 요소 변경 이벤트의 `payload`는 요소 수정 응답과 같은 항목을 쓴다. 응답과 이벤트 중 어느 쪽이 먼저 와도 같은 `clientMutationId`와 버전으로 한 번만 반영한다. 이미 가진 것보다 오래된 요소 버전은 버린다
- 문서 버전을 올리는 이벤트는 `presentationVersion`과 `generation`을 싣는다. 받은 `presentationVersion`이 알고 있는 값보다 2 이상 크면 중간 변경을 놓친 것이므로 동기화 스냅샷을 다시 읽는다
- 요소 추가도 `element.updated`로 전달한다. 모르는 요소면 `resource`의 `slideId`가 가리키는 슬라이드에 더한다. 요소 삭제는 `element.deleted`와 `tombstone`이다
- `slide.updated`는 슬라이드 수정 응답과 같은 항목을 `payload`에 싣고 `resourceId`가 슬라이드, `resourceVersion`이 새 슬라이드 버전이다. 받는 쪽은 그 슬라이드의 배경을 `payload.background`로 바꾸고 null이면 지운다
- `slide.created`, `slide.deleted`, `slide.order.updated`의 `payload`는 해당 응답과 같은 항목을 쓰고 바뀐 뒤의 전체 순서 `slideIds`를 싣는다. 받는 쪽은 자기 목록을 이 순서로 맞춘다
- 변경 묶음 이벤트의 `payload`는 `changeId`와 `groupState`다
- `presence.updated`는 일시적인 커서 표시라 SSE `id` 없이 오고 다시 받을 수 있다고 보장하지 않는다. `data`는 `PresenceUpdated` 형식으로 나를 뺀 팀원의 현재 커서 전체 목록이며, 목록이 바뀔 때만 온다. 목록에 없는 팀원의 커서는 지운다
- `viewers.updated`는 팀원이 지금 보는 탭 표시라 SSE `id` 없이 온다. `data`는 `ViewersUpdated` 형식으로 나를 뺀 팀원의 탭 전체 목록이며, 목록이 바뀔 때만 온다. 다시 연결하면 빈 목록에서 시작한다. 목록에 없는 팀원은 프로젝트 화면을 떠난 것이다
- `memo.reset`은 기존 메모에 조사가 반영되면 materialId와 새 epoch를 보낸다. 클라이언트는 원문과 새 epoch의 조각으로 공유 문서를 다시 연다
- `memo.updated`는 메모 공유 편집의 변경 조각이라 SSE `id` 없이 바로 넘긴다. `data`는 `MemoUpdated` 형식이다. 조각은 순서와 중복에 상관없이 적용해도 같은 결과이고, 받은 `seq`가 아는 순번보다 2 이상 크거나 다시 연결했으면 조각 목록 경로로 놓친 조각을 읽는다
- `memo.awareness`는 메모 편집기의 커서와 선택 영역 상태라 SSE `id` 없이 바로 넘기고 다시 받을 수 있다고 보장하지 않는다. `data`는 `MemoAwareness` 형식이다. 받는 쪽은 처음 보는 팀원의 상태를 받으면 자기 상태를 한 번 다시 보내 새로 들어온 팀원도 커서를 보게 한다

### 다시 연결할 때

| 상황 | 순서 |
| --- | --- |
| 연결만 끊겼고 보낼 입력이 없음 | `Last-Event-ID`로 다시 구독해 그 뒤의 이벤트를 이어 받는다 |
| 보내지 못한 입력이 있음 | 프로젝트 참여 여부 확인, 동기화 스냅샷 읽기, 내 입력과 비교, 같은 멱등키로 다시 보내기 순서로 한다 |
| `snapshot_required` 신호를 받음 | 동기화 스냅샷을 다시 읽고 그 `eventCursor`부터 구독한다 |

`snapshot_required`는 커서가 보관 범위를 벗어났거나 올바르지 않을 때 온다. 아직 없는 이벤트를 가리키는 커서도 여기에 든다.

## 작업 상태

`queued`, `running`, `succeeded`, `failed`, `canceled` 다섯 가지다.
끝난 상태는 바뀌지 않는다. 내부 재시도는 같은 작업의 `attempt`가 오르고 사용자가 다시 시도하면 새 작업이 만들어진다.

## 형식을 정한 경로와 구현 상태

형식은 0단계에서 정했고 HTTP 경로는 각 기능 단계에서 연다. 인증과 프로젝트 경로는 `stage-1.md`, 자료와 작업 경로는 `stage-2.md`에 있다.

| 기능 | 경로 | 형식 | 구현 상태 | HTTP 경로를 여는 단계 |
| --- | --- | --- | --- | --- |
| 요소 수정 | `PATCH /v1/slides/{slideId}/elements/{elementId}` | `ElementPatchRequest`, `MutationResponse` | 구현. 버전 충돌과 닫힌 묶음은 `currentVersions`를 담은 409로 응답하고 같은 멱등키에는 같은 응답을 돌려준다. 요소 종류에 맞지 않는 내용과 스타일은 `VALIDATION_FAILED`다 | 4단계 |
| 요소 추가 | `POST /v1/slides/{slideId}/elements` | `ElementCreateRequest`, `MutationResponse` | 구현. 텍스트, 도형, 이미지를 받는다 | 4단계 |
| 요소 삭제 | `DELETE /v1/slides/{slideId}/elements/{elementId}` | `ElementDeleteRequest`, `MutationResponse` | 구현 | 4단계 |
| 슬라이드 추가 | `POST /v1/presentations/{presentationId}/slides` | `SlideCreateRequest`, `MutationResponse` | 구현. `sourceSlideId`를 보내면 복제한다 | 4단계 |
| 슬라이드 삭제 | `DELETE /v1/slides/{slideId}` | `SlideDeleteRequest`, `MutationResponse` | 구현. 마지막 슬라이드는 지울 수 없다 | 4단계 |
| 슬라이드 순서 변경 | `PUT /v1/presentations/{presentationId}/slide-order` | `SlideOrderRequest`, `MutationResponse` | 구현 | 4단계 |
| 슬라이드 수정 | `PATCH /v1/slides/{slideId}` | `SlideUpdateRequest`, `MutationResponse` | 구현. 배경만 바꾼다. 세대만 비교하고 마지막 저장이 이긴다 | 4단계 |
| AI 수정 제안 | `POST /v1/slides/{slideId}/ai-revision-jobs` | `SlideRevisionRequest`, `Job`, `SlideRevisionResult` | 구현. 슬라이드의 텍스트 요소 글만 고친 제안을 작업 결과에 담는다. 적용 전에는 문서를 바꾸지 않는다. 같은 슬라이드에 진행 중인 수정이 있으면 `REQUEST_IN_PROGRESS`다. 새 작업은 사용자마다 한 시간에 20번까지이고 넘으면 `RATE_LIMITED`와 `Retry-After`다. 제공자가 꺼져 있으면 `SERVICE_UNAVAILABLE`이고 `featureFlags.aiRevision`이 false다 | 4단계 |
| AI 수정 적용 | `POST /v1/ai-proposals/{proposalId}/apply` | `SlideRevisionApplied` | 구현. 제안 식별자는 작업 식별자다. 요청자만 적용한다. 모든 대상이 기준 버전 그대로일 때만 요소 수정 경로로 한 번에 반영하고, 하나라도 바뀌었으면 아무것도 바꾸지 않고 `VERSION_CONFLICT`다. 글상자의 서식 구간은 바뀐 글에 맞춰 남긴다 | 4단계 |
| 발표 대본 생성 | `POST /v1/presentations/{presentationId}/script-jobs` | `Job`, `PresentationScriptResult` | 구현. 본문 없음. 발표 전체의 슬라이드별 키워드 3개에서 6개와 전환 멘트 한 줄을 만든다. 진행 중인 작업이 있으면 그 작업을 돌려준다. 제공자가 꺼져 있으면 `SERVICE_UNAVAILABLE`이고 `featureFlags.presentationScript`가 false다 | 4단계 |
| 발표 대본 조회 | `GET /v1/presentations/{presentationId}/script` | `PresentationScript` | 구현. 지금 슬라이드 순서대로 대본과 오래됨 여부, 가장 최근 작업을 담는다 | 4단계 |
| 발표 내보내기 | `GET /v1/presentations/{presentationId}/export?format=pptx`, `format=pdf` | 파일 바이트 | 구현. 요청한 때 저장된 발표 전체를 PowerPoint 파일(`pptx`)이나 쪽 모양이 고정된 PDF 파일(`pdf`, `application/pdf`)로 만든 뒤 한 번에 보낸다. `Content-Disposition`은 프로젝트 이름으로 만든 첨부 파일 이름(`filename*=UTF-8''`, 파일 이름에 못 쓰는 글자는 `_`, 비면 `presentation`), `Cache-Control`은 `no-store`다. 활성 팀원만 받고 팀원이 아니거나 다른 프로젝트 발표면 `NOT_FOUND`, 팀에서 빠졌으면 `ACCESS_DENIED`다. `format`이 없거나 `formats`에 없는 값이면 `VALIDATION_FAILED`다. 요소와 슬라이드 배경의 이미지 파일 크기 합이 100MB를 넘거나, 파일에 넣을 이미지를 WebP는 투명한 부분이 없으면 JPEG, 있으면 PNG로 바꾼 크기로 센 합이 100MB를 넘으면 파일을 만들기 전에 `fieldErrors`의 `images`, `TOO_LARGE`를 담은 `VALIDATION_FAILED`다. 슬라이드와 발표자 노트, 요소의 수와 종류, 그림자와 그라데이션, 글의 줄과 글자, 서식 구간, 표의 칸과 칸 글자의 양, 차트의 값 수로 잰 무게가 상한을 넘으면 `fieldErrors`의 `presentation`, `TOO_LARGE`를 담은 `VALIDATION_FAILED`다. 서버가 동시에 만드는 파일이 많으면 `RATE_LIMITED`(429)와 `Retry-After`다. PPTX는 표와 차트를 PowerPoint에서 고칠 수 있는 표와 차트로 만들고, 지운 파일과 읽지 못한 이미지는 "이미지를 불러오지 못했어요" 자리 표시로 둔다. PDF는 표와 차트도 프론트 화면과 같은 규칙으로 그리고 투명도와 그림자는 다 그린 표나 차트 전체에 한 겹으로 건다. 도형과 표의 테두리는 굵기 전체가 요소 상자 안쪽에 보이게 그린다. WebP를 푸는 시간이 길면 남은 WebP는 자리 표시가 된다. PPTX는 글상자의 서식 구간, 목록, 세로 정렬, 자간과 도형 일곱 종류, 선 모양, 화살표, 그라디언트, 요소의 투명도, 그림자, 뒤집기, 슬라이드 배경을 옮기고 읽지 못한 배경 이미지는 배경 없이 둔다. 발표 대본이 있는 슬라이드는 키워드와 전환 멘트를 발표자 노트에 넣는다. 묶음은 낱개 요소로 두고 잠금은 옮기지 않는다. PDF도 서식 구간, 목록, 세로 정렬, 자간과 도형 일곱 종류, 선 모양, 화살표, 그라디언트, 요소의 투명도, 뒤집기, 슬라이드 배경을 그리고 그림자는 번짐 없이 같은 모양을 옮겨 그린다. 투명도는 그림자까지 묶은 요소 전체에 한 겹으로 걸린다. PDF는 한 쪽이 슬라이드 하나이고 캔버스 1px을 0.75pt로 옮기며 슬라이드가 없으면 빈 쪽 하나다. 글상자는 글자로 넣어 선택과 검색이 되고 줄바꿈은 편집 화면과 같은 규칙이다. 글꼴은 Pretendard와 이 프로젝트에 올린 프로젝트 글꼴(`ProjectFont-` 뒤에 글꼴 식별자가 붙은 글꼴 이름)을 쓴다. PDF는 글상자, 표, 차트가 가리키는 프로젝트 글꼴 파일을 담고 글꼴 파일의 크기 합이 30MB를 넘으면 문서에 먼저 나온 글꼴부터 담고 나머지는 Pretendard로 그린다. CFF 모양의 OTF와 깨진 글꼴 파일, 다른 프로젝트나 지운 글꼴, 그 밖의 글꼴 이름은 Pretendard의 가장 가까운 굵기로 그린다. 프로젝트 글꼴에 없는 글자는 Pretendard로 그리고 Pretendard에도 없는 글자(이모지, 한자 등)는 건너뛴다. 프로젝트 글꼴은 굵기 파일이 하나라 굵은 글자는 테두리를 더해 굵게 그린다. PPTX는 글꼴 파일을 담지 않고 글꼴 이름만 적는다. 프로젝트 글꼴은 파일 안의 글꼴 이름을 적고 찾을 수 없는 글꼴은 Pretendard로 적는다. WebP는 PPTX와 같이 JPEG나 PNG로 바뀌어 오고, JPEG는 그대로 담고 PNG는 긴 변 2560px로 줄여 담으며, PNG가 4천만 픽셀을 넘거나 한 번에 푸는 픽셀 합이 4억을 넘으면 그 이미지는 자리 표시가 된다 | 7단계 |
| 이벤트 구독 | `GET /v1/projects/{projectId}/events` | `Event`, `SnapshotRequired` | 구현. `Last-Event-ID`가 없으면 연결한 뒤의 이벤트만 보낸다. 참여 권한을 잃거나 로그아웃 등으로 로그인 세션이 끝나면 다음 조회에서 연결을 끝낸다. 한 사용자는 프로젝트와 관계없이 구독을 10개까지 열고 넘으면 `RATE_LIMITED`(429)와 `Retry-After`가 온다 | 4단계 |
| 커서 위치 | `POST /v1/projects/{projectId}/presence` | `PresenceUpdateRequest` | 구현. 204로 응답하고 서버 메모리에만 둔다. 10초 동안 새 위치가 없거나 `slideId`가 null이면 목록에서 빠진다. 같은 사람의 여러 탭은 마지막 위치 하나다. `slideId`가 이 프로젝트의 현재 슬라이드가 아니면 `NOT_FOUND`(404)다 | 4단계 |
| 보는 탭 | `PUT /v1/projects/{projectId}/viewing` | `ViewingRequest` | 구현. 204로 응답하고 서버 메모리에만 둔다. 슬라이드 탭에서는 현재 페이지의 `slideId`를 함께 보내며 다른 팀원의 `viewers.updated` 목록에 전달된다. 20초 동안 새 알림이 없거나 `tab`이 null이면 목록에서 빠진다. 같은 사람은 열린 창 가운데 마지막으로 알린 탭으로 보인다. `viewId`를 실으면 떠남은 그 창만 지우고 같은 사람의 다른 창은 남으며, `seq`를 실으면 같은 창에서 늦게 도착한 이전 알림은 버린다 | 4단계 |
| 메모 조각 목록 | `GET /v1/materials/{materialId}/memo-updates?after=` | `MemoUpdateList` | 구현. 메모 자료만 쓰고 한 번에 500개까지 돌려준다 | 4단계 |
| 메모 조각 추가 | `POST /v1/materials/{materialId}/memo-updates` | `MemoUpdateRequest`, `MemoUpdateCreated` | 구현. 201로 응답하고 같은 프로젝트 구독에 `memo.updated`를 보낸다. 조각은 512KB까지다. `initial`이 true인데 조각이 이미 있으면 `MATERIAL_STATE_CONFLICT`이고 목록부터 다시 읽는다 | 4단계 |
| 메모 조각 압축 | `POST /v1/materials/{materialId}/memo-updates/compaction` | `MemoCompactRequest` | 구현. 204로 응답한다. 덩어리는 8MB까지다 | 4단계 |
| 메모 커서 상태 | `POST /v1/materials/{materialId}/memo-awareness` | `MemoAwarenessRequest` | 구현. 204로 응답하고 같은 프로젝트 구독에 `memo.awareness`를 보낸다. 저장하지 않고 16KB까지 받는다 | 4단계 |
| 동기화 스냅샷 | `GET /v1/projects/{projectId}/sync-snapshot` | `SyncSnapshot` | `scope=editor`만 구현. 그 밖의 값은 `VALIDATION_FAILED`다. 요소가 자료를 참조하기 전이라 `materials`는 비어 있다 | 4단계 |
| 요금제 조회 | `GET /v1/billing/plans` | `BillingPlans` | 구현. 설정에서 구독이 꺼져 있으면 `SERVICE_UNAVAILABLE`이고 `featureFlags.billing`이 false다, [구독 계약](billing.md) | 구독 1단계 |
| 내 구독 조회 | `GET /v1/me/subscription` | `Subscription` | 구현. 구독이 없으면 free와 한국 시간 달력 월, 구독 중이면 그 요금제와 구독 기간의 사용량과 한도를 돌려준다 | 구독 2단계 |
| 결제 시작 | `POST /v1/billing/checkouts` | `CheckoutStart` | 구현. 구독 시작만 받고 카드 등록, 빌링키 저장, 첫 결제 승인 뒤 구독을 시작한다 | 구독 2단계 |
| 카드 등록 확인 | `POST /v1/billing/checkouts/{checkoutId}/confirm` | `CheckoutStatus` | 구현. 202로 바로 돌아오고 빌링키 발급과 결제 승인은 서버가 따로 한다 | 구독 2단계 |
| 결제 상태 조회 | `GET /v1/billing/checkouts/{checkoutId}` | `CheckoutStatus` | 구현 | 구독 2단계 |
| 결제 내역 조회 | `GET /v1/billing/transactions` | `BillingTransactionList` | 구현. 내 결제, 실패, 취소 기록을 최근 순으로 커서로 나눠 준다 | 구독 2단계 |
| 기능 지원 정보 | `GET /v1/capabilities` | `Capabilities` | 제공자와 약관 설정을 반영한 HTTP 응답 구현 | 1단계 |
| 세션 초기 정보 | `GET /v1/auth/bootstrap` | `AuthBootstrap` | 쿠키 기반 익명 및 인증 세션과 CSRF 토큰 발급 구현 | 1단계 |
| 발표 템플릿 목록 | `GET /v1/templates` | `TemplateCatalog` | 공개 개정과 옵션 조회 | 3단계 |
| 발표 템플릿 미리보기 | `GET /v1/templates/{templateId}/preview` | `TemplatePreview` | 발표 생성과 같은 규칙으로 그린 예시 슬라이드 | 3단계 |
| 디자인 설정 조회 | `GET /v1/projects/{projectId}/design-settings` | `DesignSettings` | 저장한 선택과 개정 조회 | 3단계 |
| 디자인 설정 저장 | `PUT /v1/projects/{projectId}/design-settings` | `DesignSettingsPutRequest`, `DesignSettings` | 버전 비교와 멱등 저장, [디자인 계약](stage-3-design.md) | 3단계 |
| 발표 구성 조회 | `GET /v1/projects/{projectId}/outline` | `Outline` | 현재 구성과 고정된 자료 개정 조회 | 3단계 |
| 발표 구성 저장 | `PUT /v1/projects/{projectId}/outline` | `OutlinePutRequest`, `Outline` | 버전 비교와 멱등 저장, [발표 구성 계약](stage-3.md) | 3단계 |
| 발표 항목 근거 교체 | `PUT /v1/outline-items/{itemId}/sources` | `OutlineSourcesPutRequest`, `Outline` | 한 항목의 자료 근거를 버전 비교로 교체 | 3단계 |
| 발표 구성 생성 | `POST /v1/projects/{projectId}/outline-jobs` | `OutlineJobRequest`, `Job` | 입력 고정과 생성 결과 발행, [생성 계약](stage-3-generation.md) | 3단계 |
| 최초 PPT 생성 입력 | 생성용 요청과 고정 스냅샷 | `PresentationGenerationRequest`, `PresentationGenerationSnapshot` | 입력 형식만 | 5단계 |
| 프로젝트 작업 목록 | `GET /v1/projects/{projectId}/jobs` | `JobList` | 필터와 커서 페이지, 프로젝트 권한 확인 구현 | 2단계 |
| 작업 조회 | `GET /v1/jobs/{jobId}` | `Job` | 구현. 임대 선점과 내부 재시도, 시험이 있다 | 2단계 |
| 작업 취소 | `POST /v1/jobs/{jobId}/cancel` | `Job` | 구현. 요청자와 소유자만 취소하고 완료와의 경합 시험이 있다 | 2단계 |
| AI 자료 조사 | `POST /v1/projects/{projectId}/research-jobs` | `MaterialResearchJobRequest`, `Job`, `MaterialResearchResult` | 구현. 웹 검색으로 정리한 글과 확인한 출처를 작업 결과에 담는다. 새 결과를 한 번만 저장하거나 지정한 자료에 자동 반영한다. 제공자가 꺼져 있으면 `SERVICE_UNAVAILABLE`이고 `featureFlags.materialResearch`가 false다 | 2단계 |
| 팀원 확인 표시 | `PUT /v1/materials/{materialId}/verification` | `MaterialVerificationRequest`, `MaterialVerificationResponse` | 구현. 조사로 만든 메모의 현재 개정에 확인한 팀원과 시각을 남기고 본문이 바뀌면 확인 전으로 돌아간다 | 2단계 |
| 출처 대조 | `POST /v1/materials/{materialId}/verification-jobs` | `MaterialVerificationJobRequest`, `Job`, `MaterialVerificationResult` | 구현. 인용 문장을 출처 페이지와 대조해 문장별 판단을 작업 결과에 담는다. 내부 주소는 요청하지 않는다. 제공자가 꺼져 있으면 `SERVICE_UNAVAILABLE`이고 `featureFlags.materialVerification`이 false다 | 2단계 |
| 자료 목록 | `GET /v1/projects/{projectId}/materials` | `MaterialList` | 검색, 필터, 유형별 개수, 커서 페이지 구현. `kind=research`는 AI 자료 조사로 저장한 메모만 돌려준다 | 2단계 |
| 자료 상세 | `GET /v1/materials/{materialId}` | `Material` | 구현 | 2단계 |
| 자료 이름과 본문 변경 | `PATCH /v1/materials/{materialId}` | `MaterialPatchRequest`, `Material` | 버전 비교 저장과 마크다운 개정 추가 구현 | 2단계 |
| 자료 삭제 | `DELETE /v1/materials/{materialId}` | `MaterialDeleteRequest`, `MaterialDeleted` | 소유자와 작성자만 삭제, 개정 보존 구현 | 2단계 |
| 마크다운 자료 등록 | `POST /v1/projects/{projectId}/materials/memo` | `MemoMaterialRequest`, `MaterialCreated` | 멱등 등록 구현 | 2단계 |
| 팀 메모 조회 | `GET /v1/materials/{materialId}/note` | `MaterialNote` | 구현 | 2단계 |
| 팀 메모 저장 | `PUT /v1/materials/{materialId}/note` | `MaterialNotePutRequest`, `MaterialNoteSaveResponse` | 버전 비교 저장 구현 | 2단계 |
| 업로드 준비 | `POST /v1/projects/{projectId}/uploads` | `UploadRequest`, `UploadTicket` | 형식과 크기 검사, 서명한 전송 주소 발급 구현 | 2단계 |
| 메모 이미지 등록 | `POST /v1/projects/{projectId}/images` | `ProjectImageRequest`, `ProjectImage` | 구현. kind image로 준비한 PNG, JPEG, GIF, WebP를 내용으로 검사해 프로젝트 이미지로 확정한다 | 2단계 |
| 프로젝트 이미지 목록 | `GET /v1/projects/{projectId}/images` | `ProjectImageList` | 구현. 이미지 요소 추가가 받는 파일만 최근 것부터 나눠 보여 준다 | 2단계 |
| 메모 이미지 받기 | `GET /v1/projects/{projectId}/images/{fileObjectId}` | 이미지 바이트 | 구현. 그 프로젝트의 활성 팀원만 받고 다른 프로젝트 주소는 `NOT_FOUND`다. 슬라이드에 놓은 이미지 파일 자료의 원본도 이 주소로 받고 지운 자료의 원본은 `MATERIAL_DELETED`다 | 2단계 |
| 파일 자료 등록 | `POST /v1/projects/{projectId}/materials/file` | `FileMaterialRequest`, `MaterialCreated` | 크기, 체크섬, PDF 형식 검사 뒤 원본 확정과 멱등 등록 구현 | 2단계 |
| 분석 다시 시도 | `POST /v1/materials/{materialId}/reprocess` | `MaterialCreated` | 보관한 원본으로 새 작업을 만드는 멱등 요청 구현 | 2단계 |
| 원문 조회 | `GET /v1/materials/{materialId}/source` | `MaterialSource` | 구현. 파일은 짧게 유효한 주소, 마크다운과 링크는 본문을 돌려준다 | 2단계 |
| 링크 자료 등록 | `POST /v1/projects/{projectId}/materials/link` | `LinkMaterialRequest`, `MaterialCreated` | 주소 검사와 멱등 등록, 내부망을 막는 수집 작업 구현 | 2단계 |

단계 번호는 개발 순서의 번호다. 1은 인증과 프로젝트, 2는 자료, 3은 구성과 디자인, 4는 편집과 공유 저장, 5는 최초 생성, 6은 이력과 검토, 7은 발표와 내보내기다.

## 기준으로 정한 기술 선택

설계서에 값이 없던 항목 가운데 설계와 구현으로 판단할 수 있는 것을 기준으로 정리했다.

| 항목 | 기준 | 근거 |
| --- | --- | --- |
| 요청 식별자 헤더 | `X-Request-Id`. 서버가 만들고 클라이언트 값은 쓰지 않는다 | 구현과 시험이 있다. 클라이언트 값을 받으면 로그를 흐릴 수 있다 |
| CSRF 헤더 | `X-CSRF-Token`. GET이 아닌 요청에 싣는다 | 프론트엔드 클라이언트가 이미 이 이름을 쓴다. 스프링 시큐리티의 세션 기반 기본 헤더 이름과 같다. 검증은 인증을 만드는 1단계에서 구현한다 |
| 수정 요청의 교체 방식 | 보낸 항목을 통째로 교체 | 부분 병합 규칙이 필요 없고 요청 본문 비교가 단순하다. 서버 구현과 프론트엔드 모킹이 같은 방식이다 |
| 이벤트 식별자 | 프로젝트 이벤트 순번의 십진 문자열. 클라이언트는 같은지만 비교 | 설계서가 이벤트 순번을 불투명한 문자열로 다루게 했다 |
| 이벤트 누락 판단 | `presentationVersion`이 2 이상 건너뛰면 스냅샷을 다시 읽음 | 문서 변경 한 번이 문서 버전을 1 올린다. 설계서가 문서 버전 공백을 재조회 조건으로 들었다 |
| 다시 연결하는 순서 | 위 표와 같음 | 1차 출시 기준의 구독 규칙과 연결 끊김 규칙을 상황별로 나눴다 |
| 묶음 종료 | 시간 기준은 서버가, 화면에서만 알 수 있는 종료는 클라이언트가 알림 | 1차 출시 기준이 시간을 서버 수신 시각으로 정했고 브라우저 종료 이벤트에 의존하지 않게 했다 |
| 닫는 요청의 버전 확인 | 세대만 확인 | 내용이 바뀌지 않는다. 서버 구현과 프론트엔드 모킹이 같은 방식이다 |
| 묶음 식별자 오용 | `VALIDATION_FAILED` | 묶음은 작성자, 편집 세션, 요소에 묶인다 |
| 변경 묶음 이벤트의 payload | `changeId`, `groupState` | 구현과 예제가 있다 |
| 삭제 응답 | `tombstone`에 `resourceType`, `id`, `version`, `deletedAt` | 설계서의 삭제 표시를 필드로 옮겼다 |
| `snapshot_required` 본문 | `projectId` | 받으면 할 일이 스냅샷 재조회 하나뿐이다 |
| 이미지 자르기 | 원본 대비 0과 1 사이 비율 | 이미지 해상도와 무관하고 PPTX의 자르기 표현으로 그대로 옮겨진다 |
| 읽기 응답의 이미지 주소 | `url` | 메모 이미지와 같은 프로젝트 이미지 받기 주소다. 바뀌지 않으므로 저장해 두고 그대로 돌려준다 |
| 세션 초기 정보 | `status`, `csrfToken`, `expiresAt`, 로그인했을 때만 `user` | 설계서의 항목을 필드로 옮겼다 |
| 동기화 스냅샷의 편집 범위 | `presentation`, `members`, `designSettings`, `activeJobs`, `materials` | 설계서가 든 다섯 가지를 필드로 옮겼다 |
| 기능 지원 정보의 구조 | 스키마의 `Capabilities` | 설계서의 항목을 필드로 옮겼다. 값은 아래 사용자 결정 항목이다 |
| 항목별 오류 | `fieldErrors`에 `field`, `code`, `message` | 입력란과 요약에 연결하는 데 필요한 최소 항목이다 |
| 오류 코드의 상태 | `error-codes.json`의 `basis`가 기술 선택인 항목 | 설계서의 상태 구분인 401, 403, 404, 409, 413, 422, 429, 503에 맞췄다 |
| 캔버스 단위 | `px`. 파일 출력에서 1px을 0.75pt로 바꾼다 | 편집 화면이 px로 그리고 출력 실험이 이 환산으로 PowerPoint 기본 크기와 맞았다 |
| 문서 형식의 범위 | 도형은 `rect`와 `ellipse`, 글자 스타일은 요소 단위 | 편집 실험과 출력 실험이 이 범위로 확인됐다. 넓히려면 `schemaVersion`을 올린다 |

## 사용자 결정이 필요한 항목

제품 정책이거나 외부 제공자에 달린 값이라 확정하지 않았다. 예제의 값은 형식을 보여 주기 위한 것이다.

| 항목 | 지금 상태 |
| --- | --- |
| 슬라이드에서 쓸 수 있는 글꼴과 웹폰트 제공 | 예제는 Pretendard를 쓴다. 기능 지원 정보의 `fonts`는 비워 두었다 |
| PowerPoint에 글꼴이 없을 때의 정책 | 출력 실험에서 글꼴이 바뀌어 줄바꿈이 달라졌다 |
| 한글 줄바꿈 | 편집 화면은 글자 단위, PDF와 PowerPoint는 낱말 단위로 나뉜다. 하나로 정해야 한다 |
| 출처 연결을 파일에 표시하는 방식 | 출력 실험은 일반 글자인 출처 문구만 옮긴다 |
| 내보내기 형식을 지원한다고 공개하는 기준 | 만든 파일을 다시 읽는 시험과 PowerPoint나 PDF 뷰어로 열어 본 확인을 마친 형식만 `formats`에 넣는다. 지금은 `pptx`, `pdf`다 |
| 기본 캔버스 크기 | 예제는 1280x720이다. 문서마다 `canvas`를 가지므로 형식에는 영향이 없다 |
| 업로드 허용 형식과 크기 | PDF, DOCX, DOC, PPTX, PPT, PNG, JPEG를 파일당 20MB까지 받는다. 크기는 검증용 기본값이며 서버 설정으로 바꾼다 |
| 파일 저장소와 요약 모델 | 파일은 서버 폴더에 보관한다. 자료 요약은 제공자를 설정하고 사용자가 요청하면 개정에 저장한다. `stage-2.md`에 설정과 요청 규칙을 적었다 |
| 목록 크기 | 예제의 기본 30과 상한 100은 설계서의 제안값이다 |
| 약관 문서의 종류, 버전, 주소 | `legalDocuments`는 비워 두었다. 비어 있으면 가입 완료를 열지 않는다 |
| 프로젝트에 참여한 적 없는 사용자의 응답 | 지금은 403이다. 대상이 있는지 숨기려면 404로 바꿔야 한다 |
| 메일, 소셜 로그인, AI, 파일 저장소 제공자와 배포 환경 | 정해지지 않았다 |

## 이후 단계에서 정할 항목

| 항목 | 단계 | 미루는 이유 |
| --- | --- | --- |
| 편집 세션을 식별하는 방법, 세션 쿠키, CSRF 검증 | 1단계 | 인증과 세션을 만들 때 정해진다. 지금은 호출자가 식별자를 넘긴다 |
| 입력 내용 오류를 422와 `fieldErrors`로 응답 | 1단계 | 입력 검증을 쓰는 첫 기능에서 적용한다. 지금은 형식 오류만 400으로 응답한다 |
| 동기화 스냅샷의 작업 공간 범위 | 1단계 | 프로젝트와 팀원 기능이 있어야 내용이 정해진다 |
| 생성과 내보내기 작업의 종류 이름과 `inputVersions`의 항목 | 5단계, 7단계 | 자료 분석은 `material_analysis`와 `materialVersion`으로 정했다. 나머지는 그 기능을 만들 때 정한다 |
| 출처 연결 저장과 수정 | 3단계 | 근거를 연결하는 구성 기능에서 정한다. 지금 응답의 `sourceRefs`는 비어 있다 |
| 생성 작업이 쓰는 자료의 삭제 충돌 응답 | 5단계 | 자료를 입력으로 고정하는 작업이 생길 때 추가한다 |
| 동기화 스냅샷의 구성 범위 | 3단계 | 구성과 디자인 기능이 있어야 내용이 정해진다 |
| 구조 변경의 변경 이력 기록 | 6단계 | 슬라이드와 요소의 추가, 삭제, 순서 변경은 버전과 이벤트만 남긴다. 이력에 남기는 형식은 이력과 검토 단계에서 정한다 |
| 이미지 요소의 파일 교체 | 4단계 | 요소 수정은 내용과 스타일을 요소 종류에 맞게 검증한다. 이미지의 `fileObjectId`는 아직 바꿀 수 없다 |
| 글자 범위별 스타일이 필요한지 | 4단계 | 편집 화면을 만들 때 확인한다 |
| 이벤트 기록의 보관 기간 정리 | 4단계 | 구독 HTTP 연결은 열었다. 오래된 이벤트를 지우는 처리는 아직 없다 |
| 컨테이너가 거절하는 요청의 응답 형식 | 배포 구성을 정할 때 | 프록시와 서버 구성에 달려 있다 |

## 계약을 바꿀 때

스키마, 예제, `manifest.json`, `error-codes.json`을 함께 고치고 `./gradlew test`로 확인한다.
바뀐 내용은 `CHANGELOG.md`에 적는다.
문서 형식이 호환되지 않게 바뀌면 `schemaVersion`을 올린다.
