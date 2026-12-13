# 자료, 원문, 팀 메모, 작업 계약

2단계 구현에서 사용하는 HTTP 계약이다
공통 오류, 헤더, 버전 규칙은 `README.md`를 따르고 형식은 `schemas/stage-2.schema.json`과 `schemas/api.schema.json`에 있다
경로마다 어디까지 구현했는지는 `README.md`의 구현 상태 표에 적는다

## 공통 규칙

- 모든 요청은 가입을 마친 활성 계정의 세션이 필요하다. 쓰기는 `X-CSRF-Token`과 설정한 프론트 Origin이 필요하다
- 자료, 원문, 팀 메모, 작업은 그 자원이 속한 프로젝트의 활성 팀원만 쓸 수 있다. 요청마다 서버가 다시 확인한다
- 참여한 적 없는 프로젝트의 자원과 없는 자원은 `NOT_FOUND`, 나갔거나 제거된 팀원은 `ACCESS_DENIED`다. 다른 프로젝트의 식별자를 넣어도 같은 규칙으로 거절한다
- 팀원이지만 권한이 없는 요청은 `FORBIDDEN`이다
- 삭제한 자료의 상세, 원문, 팀 메모 요청은 `MATERIAL_DELETED`다
- 입력 내용 오류는 `VALIDATION_FAILED`와 `fieldErrors`로 응답한다. 버전 충돌은 `VERSION_CONFLICT`와 `currentVersions`로 응답한다

## 자료

| 요청 | 본문 또는 쿼리 | 성공 응답 |
| --- | --- | --- |
| GET /v1/projects/{projectId}/materials | q, kind, status, cursor, limit 선택 | MaterialList |
| GET /v1/materials/{materialId} | 없음 | Material |
| PATCH /v1/materials/{materialId} | MaterialPatchRequest | Material |
| DELETE /v1/materials/{materialId} | MaterialDeleteRequest | MaterialDeleted |
| GET /v1/materials/{materialId}/source | revisionId 선택 | MaterialSource |
| POST /v1/materials/{materialId}/reprocess | 없음 | 201 MaterialCreated |
| POST /v1/materials/{materialId}/summary-jobs | MaterialSummaryJobRequest | 202 Job |

- 목록은 최근에 추가한 자료부터 나온다. q는 제목 검색어, kind는 file, link, memo, status는 processing, ready, failed다
- `counts`는 검색어에 맞는 자료의 유형별 개수다. 유형과 상태 필터는 반영하지 않는다
- 자료는 작성자 `createdBy`, 출처 `source`, 현재 개정 `currentRevision`을 가진다. 분석이 실패해도 작성자와 출처는 유지된다
- `canDelete`는 요청한 사용자가 소유자이거나 자료 작성자인지를 서버가 판단한 값이다
- 이름과 설명 변경은 개정을 만들지 않고 `version`만 올린다. 이름과 설명은 활성 팀원 누구나 바꿀 수 있다
- 마크다운 자료의 `markdown`을 바꾸면 새 개정이 생기고 `sourceVersion`이 1 오른다. 파일과 링크 자료에 `markdown`을 보내면 `VALIDATION_FAILED`다
- 삭제는 소유자 또는 자료 작성자만 할 수 있다. 그 밖의 팀원은 `FORBIDDEN`이다
- 삭제한 자료는 목록에서 사라지고 개정과 본문은 남는다. 진행 중인 분석과 현재 개정의 요약 작업은 함께 취소한다. 문서의 출처 연결은 지우지 않고 `sourceDeleted`로 표시한다
- 삭제 응답을 받지 못해 다시 보냈을 때 `MATERIAL_DELETED`가 오면 이미 삭제된 것으로 본다
- 자료를 입력으로 고정하는 생성 작업은 이후 단계에서 만든다. 그때 진행 중인 생성 작업이 쓰는 자료의 삭제 충돌 응답을 추가한다

### 자료 상태

| 상태 | 뜻 | 다음 상태 |
| --- | --- | --- |
| processing | 등록했고 분석 작업이 대기 중이거나 실행 중 | ready, failed |
| ready | 현재 개정이 있어 원문을 볼 수 있음 | 삭제 |
| failed | 분석이 실패했거나 취소됨 | 다시 시도하면 processing, 삭제 |

- 마크다운 자료는 등록과 동시에 ready다
- 원문 조회는 ready일 때만 된다. 그 밖의 상태는 `MATERIAL_STATE_CONFLICT`다
- 분석 다시 시도는 failed일 때만 된다. 그 밖의 상태는 `MATERIAL_STATE_CONFLICT`다. 파일을 다시 올리지 않고 보관한 원본으로 새 작업을 만든다

### 원문

- 파일 자료는 `file.url`로 원본 파일을 받는다. 주소는 5분 동안 유효하고 발급할 때마다 권한을 다시 확인한다
- 주소가 만료되면 원문 조회를 다시 요청해 새 주소를 받는다. 주소는 저장하지 않는다
- 서버가 파일을 직접 내려 줄 때는 원문 주소 요청에서도 세션과 프로젝트 참여 여부를 확인한다. 만료됐거나 잘못된 주소는 `FILE_URL_EXPIRED`다
- `file.pageCount`가 실제 쪽수다. 쪽수를 알 수 없는 문서와 이미지는 null이다. DOCX와 PPTX의 추출 본문은 file.text에 담는다
- 마크다운 자료는 `markdown`, 링크 자료는 `link`의 주소, 제목, 추출 본문을 돌려준다
- `revisionId`를 주면 그 자료의 해당 개정을, 없으면 현재 개정을 돌려준다

### AI 분석 정리

- `featureFlags.materialSummary`가 true일 때 활성 팀원이 직접 요청할 수 있다. 기본값은 비활성이며 이때 새 요청은 `SERVICE_UNAVAILABLE`이다
- `Idempotency-Key`와 `expectedRevisionId`가 필요하다. 같은 키와 본문을 재전송하면 먼저 등록한 작업을 돌려준다. 같은 개정의 새 요청이 이미 처리 중이면 `REQUEST_IN_PROGRESS`다
- 링크 자료는 분석 정리를 요청할 수 없고 `MATERIAL_STATE_CONFLICT`다. 링크는 본문을 읽지 못하는 경우가 많아 파일과 메모 자료만 받는다. 이미 대기 중이던 링크 자료의 작업은 제공자를 부르지 않고 `JOB_INPUT_STALE`로 끝난다. 기존 링크 자료에 남은 분석 결과는 지우지 않는다
- 원문 개정이 바뀌었거나 자료가 준비되지 않았거나 현재 개정에 분석 정리가 있으면 `MATERIAL_STATE_CONFLICT`다. 이전 요약 문장만 있고 `analysis`가 null인 개정은 다시 요청할 수 있다. 추출한 본문이 비어 있으면 `VALIDATION_FAILED`다
- `type`과 `targetType`은 `material_summary`, `targetId`는 현재 원문 개정 식별자다. 자료 상세의 `summaryJob`에서 현재 개정의 최신 분석 작업을 확인한다. 경로와 작업 유형 이름은 기존 요약 이름을 유지한다. 작업 상세와 취소에는 기존 작업 API를 사용한다
- 제공자에게 요청한 자료의 제목과 정리한 본문 최대 20000자를 보내고 저장 옵션을 끈다. 원문 분석 작업과 원문 보기는 이 제공자를 호출하지 않는다
- 결과를 반영할 때 요청자의 접근 권한과 현재 개정을 다시 확인한다. 성공하면 그 개정의 `currentRevision.analysis`에 개요, 주요 논점과 근거, 발표 포인트를 채우고 `currentRevision.summary`에는 개요를 함께 넣는다. 결과 참조에 `materialId`와 `revisionId`를 돌려준다. 원문, 발췌, 자료 버전은 그대로 유지한다
- 분석 결과의 `keyPoints`는 `claim`과 `evidence`를 가진다. 원문에서 근거를 찾지 못한 논점의 `evidence`는 빈 문자열이다
- 분석을 실패하거나 취소해도 자료는 ready 상태로 남는다. 메모 본문이 바뀌면 새 개정은 기존 개정의 분석 결과를 사용하지 않는다

### AI 자료 조사

| 요청 | 본문 | 성공 응답 |
| --- | --- | --- |
| POST /v1/projects/{projectId}/research-jobs | MaterialResearchJobRequest | 202 Job |
| POST /v1/projects/{projectId}/research-jobs/{jobId}/apply | 새 자료 저장은 title, 이미 반영한 작업은 빈 객체 | 200 { material } |

- `featureFlags.materialResearch`가 true일 때 활성 팀원이 요청할 수 있다. 기본값은 비활성이며 이때 새 요청은 `SERVICE_UNAVAILABLE`이다
- `Idempotency-Key`가 필요하다. 같은 키와 본문을 재전송하면 먼저 등록한 작업을 돌려준다. 주제는 앞뒤 공백을 뺀 1자 이상 200자 이하이고 그 밖에는 `VALIDATION_FAILED`다
- 사용자마다 한 시간에 20번까지 요청할 수 있다. 넘으면 `RATE_LIMITED`와 `Retry-After`다
- `type`은 `material_research`, `targetType`은 `project`, `targetId`는 프로젝트 식별자다. 작업 상세와 취소에는 기존 작업 API를 사용한다
- 새 조사는 제공자에게 주제만 보낸다. 준비된 기존 자료를 선택하면 materialId와 operation을 함께 보낸다. append, revise, organize는 각각 추가, 수정, 정리다. 선택한 자료의 개정과 편집 본문을 고정하고 제공자에게 전달한다. 웹 검색 도구를 켜고 저장 옵션은 끈다
- 작업 목록과 상세의 research에 주제, 작업 방식, 선택한 자료의 식별자, 종류와 이름이 담긴다. 반영 결과는 appliedMaterialId로 확인한다
- 성공하면 `resultRef`에 `MaterialResearchResult`가 담긴다. 출처는 검색 도구가 실제로 연 주소와 인용 주소에 있는 것만 남기고, 하나도 없으면 `JOB_RESEARCH_INVALID_RESULT`로 끝난다
- 새 조사와 내용 추가는 8000자까지 받는다. 수정과 정리는 변경할 구간과 블록 순서만 요청하고 서버에서 원문을 결합한다. 지정한 원문이 없거나 모호한 경우 실패하고 자료를 그대로 둔다. 수정 결과 본문은 100000자까지 반환하며 첨부 자료 메모에는 기존 20000자 저장 한도를 적용한다
- followUpJobId로 같은 프로젝트에서 성공한 새 조사에 이어 물을 수 있다. 주제와 인용만 함께 보낼 수 있고 기존 자료 지정과 같이 쓰면 `VALIDATION_FAILED`다. 다른 프로젝트나 없는 작업은 `NOT_FOUND`, 실패하거나 기존 자료를 대상으로 한 작업은 `VALIDATION_FAILED`다
- 새 조사, 이어 묻기, 기존 자료 반영 요청에 `quote`로 자료에서 고른 글을 하나 인용할 수 있다. `{ materialId, text }`이고 다른 키는 `VALIDATION_FAILED`다. text는 앞뒤 공백을 뺀 1자 이상 3000자 이하이고 아니면 `VALIDATION_FAILED`다. materialId는 같은 프로젝트에서 지우지 않은 자료여야 하고 다른 프로젝트 자료, 지운 자료, 없는 자료는 `NOT_FOUND`다. 글이 자료에 실제로 있는지는 확인하지 않는다
- 인용이 있으면 제공자에게 인용 글을 주제와 구분한 참고 자료로 함께 보내 그 글을 근거로 답하게 한다. 이어 묻는 조사의 의도 분류에도 같이 보내고, 앞선 질문과 답변에는 그 차례의 인용이 함께 간다. 작업 목록과 상세의 research.quote에 인용이 담기고 인용 없는 조사에는 항목이 없다
- 조사는 팀원 모두 읽을 수 있고 research.requester에 요청한 팀원이 담긴다. 이어 묻기와 apply는 요청한 팀원만 할 수 있고 다른 팀원은 `FORBIDDEN`이다
- 이어 묻는 조사는 등록할 때 앞선 질문과 답변을 최근 3개까지 고정해 제공자에게 함께 보낸다. 답변은 3000자까지 자른다
- 이어 묻는 조사의 `targetType`은 `research_thread`, `targetId`는 대화의 첫 조사다. 대화 목록은 `targetType=project`, 한 대화의 이어 묻기는 `targetType=research_thread&targetId=첫 조사`로 조회한다. research에 threadId와 followUpJobId가 담긴다
- 이어 묻는 조사를 실행하면 웹 검색 없이 먼저 요청의 의도를 나눈다. 결과의 `action`은 `research`, `save`, `rewrite` 중 하나이고 없으면 `research`로 본다. 분류 요청이 실패하면 `JOB_RESEARCH_PROVIDER_UNAVAILABLE`, 분류 결과를 읽을 수 없으면 `JOB_RESEARCH_INVALID_RESULT`로 끝나고 웹 검색과 자료 저장을 하지 않는다
- `save`는 앞선 답변을 새 메모 자료로 저장한다. 형태를 바꿔 달라고 했으면 다시 쓴 본문을 저장한다. `markdown`은 저장한 본문, `sources`는 앞선 답변의 출처이고 저장한 자료는 research.appliedMaterialId로 확인한다. 앞선 답변을 그대로 저장하면 앞선 조사 작업에도 appliedMaterialId가 남고, 이미 저장한 답변이면 새로 만들지 않고 그 자료를 돌려준다
- `rewrite`는 앞선 답변의 형태만 바꾸고 저장하지 않는다. `markdown`은 다시 쓴 본문, `sources`는 앞선 출처이며 apply나 저장 요청으로 저장할 수 있다. 다시 쓴 본문의 인용 번호는 앞선 출처 범위 안의 것만 남긴다
- 저장하는 자료의 제목은 요청에서 말한 제목이고 없으면 대화에서 가장 최근에 조사한 질문이다. 다시 쓴 본문이 비었거나 8000자를 넘으면 `JOB_RESEARCH_INVALID_RESULT`로 끝나고 저장하지 않는다
- 새 조사 결과는 서버에 보관하고 요청한 팀원이 제목을 정해 apply로 한 번만 저장한다. 중복 요청은 기존 자료를 돌려준다
- 새 조사와 이어 묻는 조사의 결과 `images`에 검색한 페이지에서 찾은 이미지가 최대 6장 담긴다. 서버가 링크 자료와 같은 차단 규칙으로 가져와 내용이 PNG, JPEG, GIF, WebP인 https 주소만 남기고 없으면 빈 배열이다. 확인에 실패해도 조사는 실패하지 않는다. 기존 자료에 반영하는 조사는 빈 배열이다
- 대화 화면은 `images`의 원래 주소를 그대로 보여 준다. apply나 대화로 새 자료를 저장하면 이미지를 프로젝트 이미지로 복사해 본문 끝, 출처 목록 앞에 넣고 바로 다음 줄에 `이미지 출처: <페이지 주소>`를 적는다. 복사는 확인할 때 받은 파일로 하며 올린 이미지와 같은 형식 확인과 10MB 상한을 다시 적용한다. 확인 요청은 리디렉션으로 옮겨 간 주소마다 같은 차단 규칙을 적용한다. 복사하지 못한 이미지는 빼고 저장은 계속한다
- 올린 메모 이미지는 올린 사람의 업로드 용량에 들어간다. 조사 결과를 저장하며 서버가 복사한 웹 이미지는 세지 않는다
- 저장한 자료가 삭제됐으면 apply에 title을 보내거나 대화로 그대로 저장을 요청할 때 새 메모 자료를 만들고 appliedMaterialId를 새 자료로 바꾼다. 빈 객체로 apply하면 `MATERIAL_DELETED`다
- 기존 자료를 지정하면 완료 트랜잭션에서 개정과 작업을 함께 저장한다. 파일과 링크의 원본은 보존하고 팀 메모를 바꾼다. 다른 팀원이 먼저 수정했으면 결과를 보관하고 research.applicationConflict를 true로 내려준다
- 공동 편집 중인 메모는 저장된 원문과 편집기의 본문이 일치할 때 expectedVersion, expectedMemoEpoch와 expectedMemoSeq를 보낸다. 등록 시와 완료 시 각각 버전을 비교한다
- 메모 본문을 갱신하면 협업 조각의 epoch가 증가한다. memo.reset 신호와 조각 목록에 새 epoch가 담긴다. 편집기는 현재 본문으로 다시 시작하고 새 epoch를 조각 추가와 압축에 전달한다. 메모 자료의 memoEpoch를 본문 변경 PATCH의 expectedMemoEpoch에도 전달한다. 이전 epoch의 입력은 VERSION_CONFLICT다

### 팀원 확인 표시와 출처 대조

| 요청 | 본문 | 성공 응답 |
| --- | --- | --- |
| PUT /v1/materials/{materialId}/verification | MaterialVerificationRequest | 200 MaterialVerificationResponse |
| POST /v1/materials/{materialId}/verification-jobs | MaterialVerificationJobRequest | 202 Job |

- 자료 목록과 상세의 `verification`은 조사로 만든 메모(`createdFrom = research`)만 객체이고 그 밖의 자료는 null이다. 기본값은 `unverified`다
- 확인 표시는 확인한 개정에 묶인다. 본문을 고쳐 새 개정이 생기면 `unverified`로 돌아가고 `verifiedBy`와 `verifiedAt`은 null이다. `verifiedBy`는 `createdBy`와 같은 `{ userId, name }`이다
- PUT은 활성 팀원 누구나 할 수 있고 플래그와 무관하게 동작한다. `verified`가 false면 표시를 뗀다. 버전 검사와 `material.updated` 이벤트는 자료 수정과 같다. 버전이 다르면 `VERSION_CONFLICT`, 조사로 만들지 않은 자료는 `MATERIAL_STATE_CONFLICT`다
- 대조 요청은 `featureFlags.materialVerification`이 true일 때 활성 팀원이 할 수 있고 꺼져 있으면 `SERVICE_UNAVAILABLE`이다. `Idempotency-Key`가 필요하고 사용자마다 한 시간에 20번까지다
- `expectedRevisionId`가 현재 개정이 아니거나 조사로 만들지 않은 자료는 `MATERIAL_STATE_CONFLICT`다. 대조할 인용이 하나도 없으면 `VALIDATION_FAILED`이고 작업을 만들지 않는다
- `type`은 `material_verification`, `targetType`은 `material`, `targetId`는 자료 식별자다. 최신 결과는 작업 목록을 `type=material_verification&targetType=material&targetId=자료`로 조회한다. 같은 자료의 분석 작업과 구분하려면 type을 함께 보낸다
- `[n]`이 붙은 문장은 바로 뒤 `## 출처` 목록의 n번 주소와 짝짓는다. 조사를 이어 붙인 메모는 구간마다 그 구간의 출처 목록을 쓴다. 조사 수정이 만드는 `[n](<URL>)` 인용은 그 주소와 짝짓는다. 대괄호를 이스케이프한 `\[n\]`과 `\[n\](<URL>)`도 같은 인용으로 읽는다. 본문 순서로 앞의 20개까지 대조하고 결과의 `totalClaims`에 전체 수를 담는다. `totalClaims`가 `claims` 길이보다 크면 나머지는 대조하지 않은 것이다. 출처마다 페이지를 한 번 가져오며 링크 자료와 같은 차단 규칙을 쓰므로 내부 주소는 요청하지 않는다
- 출처 본문이 4000자를 넘으면 그 출처를 인용한 문장과 겹치는 구간을 골라 4000자 안에서 판정에 보낸다
- 성공하면 `resultRef`에 `MaterialVerificationResult`가 담긴다. 문장마다 `supported`, `unsupported`, `unreachable`, `inconclusive`와 짧은 근거가 있다. 가져오지 못한 출처의 문장은 `unreachable`이고, 출처가 길어 일부만 보았는데 그 안에서 근거를 찾지 못한 문장은 `unsupported` 대신 `inconclusive`다
- 대조 결과는 참고용이며 확인 표시를 바꾸지 않는다. 결과의 `revisionId`가 자료의 현재 개정과 다르면 이전 본문의 결과다
- 제공자 호출 실패는 `JOB_VERIFICATION_PROVIDER_UNAVAILABLE`, 응답 형식 오류는 `JOB_VERIFICATION_INVALID_RESULT`, 요청자의 접근이 회수되면 `JOB_VERIFICATION_ACCESS_REVOKED`로 끝난다

## 파일 추가

| 단계 | 요청 | 본문 | 성공 응답 |
| --- | --- | --- | --- |
| 업로드 준비 | POST /v1/projects/{projectId}/uploads | UploadRequest | 201 UploadTicket |
| 파일 전송 | PUT uploadUrl | 파일 바이트 | 204 |
| 자료 등록 | POST /v1/projects/{projectId}/materials/file | FileMaterialRequest | 201 MaterialCreated |
| 분석 | GET /v1/jobs/{jobId} | 없음 | Job |

- PDF는 기존 material_pdf 종류를 유지한다. PPT, PPTX, DOC, DOCX, PNG, JPEG는 material_file과 해당 MIME을 보낸다. 이미지와 구형 DOC, PPT는 원본을 보관하고 자동으로 본문을 추출하지 않는다
- 업로드 준비는 형식과 크기를 기능 지원 정보의 `uploadTypes`로 검사한다. 맞지 않으면 `UPLOAD_TYPE_NOT_ALLOWED`, `UPLOAD_TOO_LARGE`다
- 전송 주소는 10분 동안 유효하다. 전송 요청에는 `uploadHeaders`만 싣고 CSRF 헤더는 싣지 않는다
- 등록 전에는 같은 전송 주소로 파일을 다시 보낼 수 있다. 등록한 뒤의 전송은 거절한다
- 자료 등록은 준비한 사용자와 프로젝트가 같은지 확인하고 실제 크기, 체크섬, 파일 형식을 검사한다. 통과한 파일만 바뀌지 않는 원본으로 보관한다
- 검사를 통과하지 못하면 `UPLOAD_REJECTED`이고 그 업로드는 다시 쓸 수 없다. 전송이 끝나지 않았으면 `UPLOAD_INCOMPLETE`, 준비가 만료됐으면 `UPLOAD_EXPIRED`, 이미 등록했으면 `UPLOAD_ALREADY_USED`다
- 자료 등록은 `Idempotency-Key`가 필수다. 응답을 받지 못했으면 같은 키와 본문으로 다시 보낸다. 자료와 작업은 한 번만 만들어진다
- 업로드 준비와 파일 전송의 실패는 업로드 실패, 등록 뒤 작업의 실패는 분석 실패다. 분석 실패는 `POST /v1/materials/{materialId}/reprocess`로 다시 시도한다

## 링크와 마크다운 자료

| 요청 | 본문 | 성공 응답 |
| --- | --- | --- |
| POST /v1/projects/{projectId}/materials/link | LinkMaterialRequest | 201 MaterialCreated |
| POST /v1/projects/{projectId}/materials/memo | MemoMaterialRequest | 201 MaterialCreated |

- 두 요청 모두 `Idempotency-Key`가 필수다. 분석 다시 시도도 같다
- 링크는 http와 https 주소만 받는다. 계정 정보가 든 주소, 내부망과 로컬 주소는 `INVALID_URL`이다
- 수집할 때 이름 풀이 결과와 이동할 때마다의 주소를 다시 검사한다. 이때 막힌 주소는 작업의 `LINK_BLOCKED`로 전달한다
- 수집은 응답 15초, 본문 2MB, 이동 3번, 80과 443 포트로 제한한다
- 문서를 받았어도 읽을 본문이 없으면 작업을 `LINK_NO_CONTENT`로 끝내고 자료는 failed가 된다. 내부 재시도는 하지 않는다. 링크 주소를 뺀 본문이 100자 미만이거나, 500자 미만인데 로그인 또는 가입 안내 문구가 있으면 읽을 본문이 없는 것으로 본다
- 이 판별은 글자 수와 문구만 보는 어림이다. 100자 미만의 짧은 정상 문서도 실패로 끝나고, 화면 틀 글자만 많은 페이지는 ready가 될 수 있다. 판별 전에 ready가 된 링크는 다시 판별하지 않는다
- 발표 구성과 발표 생성은 ready 자료만 근거로 쓰므로 읽을 본문이 없는 링크는 근거가 되지 않는다
- 링크 제목을 비우면 주소의 호스트를 임시 제목으로 쓰고 수집에 성공하면 문서 제목으로 바꾼다. 그 사이 사용자가 이름을 바꿨으면 바꾸지 않는다
- 수집에 실패해도 자료의 주소와 설명은 `source.url`과 `description`에 남는다
- 마크다운 자료는 작업 없이 첫 개정을 만든다. 응답의 `job`은 null이다
- 제목은 255자, 설명은 2000자, 마크다운 본문은 100000자, 주소는 2048자까지다
- 표는 GFM 마크다운 그대로 저장하고 돌려준다

## 메모 이미지

| 단계 | 요청 | 본문 | 성공 응답 |
| --- | --- | --- | --- |
| 업로드 준비 | POST /v1/projects/{projectId}/uploads | UploadRequest, kind는 image | 201 UploadTicket |
| 파일 전송 | PUT uploadUrl | 파일 바이트 | 204 |
| 이미지 등록 | POST /v1/projects/{projectId}/images | ProjectImageRequest | 201 ProjectImage |
| 이미지 받기 | GET /v1/projects/{projectId}/images/{fileObjectId} | 없음 | 200 이미지 바이트 |
| 이미지 목록 | GET /v1/projects/{projectId}/images | cursor, limit 선택 | 200 ProjectImageList |

- PNG, JPEG, GIF, WebP를 한 장에 10MB까지 받는다. SVG는 받지 않는다. 형식과 한도는 `uploadTypes`의 kind image 항목으로 알린다
- 이미지 등록은 활성 팀원만 할 수 있고 `Idempotency-Key`가 필수다. 실제 크기, 체크섬과 파일 내용의 형식을 검사해 다르면 `UPLOAD_REJECTED`다. 자료 파일로 준비한 업로드로 이미지를 등록하거나 그 반대면 `VALIDATION_FAILED`다
- 메모 본문에는 `![설명](/v1/projects/{projectId}/images/{fileObjectId})`로 넣는다
- 이미지 받기는 그 프로젝트의 활성 팀원만 할 수 있다. 메모 이미지, 조사 저장 때 복사한 이미지, 이미지 파일 자료의 원본을 받는다. 팀원이 아니거나 다른 프로젝트의 주소면 `NOT_FOUND`다. 지운 자료의 원본이면 `MATERIAL_DELETED`다. 확인한 형식의 `Content-Type`과 `X-Content-Type-Options: nosniff`로 응답하고 캐시는 매번 다시 확인한다
- 이미지 목록은 슬라이드에 이미지를 놓을 때 고를 목록이다. 그 프로젝트의 활성 팀원만 조회하고 팀원이 아니면 `NOT_FOUND`다. 이미지 요소 추가가 받는 파일과 같은 기준으로, 이 프로젝트의 PNG, JPEG, WebP 중 지운 자료의 원본이 아닌 것만 나온다. 메모 이미지, 조사 저장 때 복사한 이미지, 이미지 파일 자료의 원본이 모두 나오고 GIF는 나오지 않는다
- 목록은 최근에 올린 것부터 나온다. limit은 기본 30, 최대 100이다. cursor는 앞 페이지 마지막 항목의 `fileObjectId`이고, 형식이 틀리거나 이 프로젝트의 파일이 아니면 `INVALID_CURSOR`다
- `fileName`은 올린 파일 이름이고 조사 저장 때 복사한 이미지처럼 올린 파일이 아니면 null이다. `materialId`는 이미지 파일 자료의 원본이면 그 자료이고 아니면 null이다

## 팀 메모

| 요청 | 본문 | 성공 응답 |
| --- | --- | --- |
| GET /v1/materials/{materialId}/note | 없음 | MaterialNote |
| PUT /v1/materials/{materialId}/note | MaterialNotePutRequest | MaterialNoteSaveResponse |

- 팀 메모는 자료마다 하나이며 원문인 마크다운 자료와 다른 자원이다. 팀 메모를 저장해도 자료의 `version`과 개정은 바뀌지 않는다
- 아직 쓰지 않은 메모는 `version` 0과 빈 본문이다. 처음 저장할 때 `expectedVersion`은 0이다
- `expectedVersion`이 현재 버전과 다르면 `VERSION_CONFLICT`와 `currentVersions.noteVersion`을 돌려준다. 서버는 덮어쓰지 않는다
- 저장 응답을 받지 못했으면 메모를 다시 읽어 내 입력과 같은지 비교한다. 같으면 저장된 것으로 본다
- 본문은 20000자까지다

## 댓글

| 요청 | 본문 또는 쿼리 | 성공 응답 |
| --- | --- | --- |
| GET /v1/materials/{materialId}/comments | cursor, limit 선택 | MaterialCommentList |
| POST /v1/materials/{materialId}/comments | MaterialCommentRequest | 201 MaterialComment |
| PATCH /v1/materials/{materialId}/comments/{commentId} | MaterialCommentUpdateRequest | MaterialComment |
| DELETE /v1/materials/{materialId}/comments/{commentId} | 없음 | MaterialCommentDeleted |

- 팀원이 자료에 짧은 글을 남긴다. 화면의 팀 메모를 댓글 방식으로 바꾸며 쓴다. 기존 팀 메모 API와 본문은 그대로 남는다
- 목록은 오래된 댓글부터 나온다. limit은 기본 50, 최대 100이다. cursor는 앞 페이지 마지막 댓글의 식별자이고, 형식이 틀리거나 이 자료의 댓글이 아니면 `INVALID_CURSOR`다
- 작성은 `Idempotency-Key`가 필수다. 본문은 앞뒤 공백을 걷어 1자에서 2000자다
- 작성할 때 `anchor`로 자료에서 고른 글의 위치를 붙일 수 있다. `exact`는 필수로 1자에서 1000자, `prefix`와 `suffix`는 각 100자 이하, `start`와 `end`는 화면이 만든 위치 값으로 각 1자에서 1000자이고 둘 다 보내거나 둘 다 생략한다. 길이는 코드 포인트로 세고 모르는 키나 틀린 형식은 `VALIDATION_FAILED`다. 서버는 뜻을 해석하지 않고 문서에서 찾지도 않으며 그대로 저장해 돌려준다. 위치 없는 댓글에는 `anchor` 항목이 없다
- PATCH로 `{ resolved: true }`를 보내면 해결, false면 다시 열기다. 자료에 쓸 수 있는 팀원이면 작성자가 아니어도 할 수 있다. 해결한 댓글에는 `resolvedAt`, `resolvedBy`가 담기고 해결되지 않은 댓글에는 항목이 없다. 이미 같은 상태면 그대로 돌려주고 이벤트를 내지 않는다. 지운 댓글, 없는 댓글, 다른 자료의 댓글은 `NOT_FOUND`다. 목록에는 해결한 댓글도 같은 순서로 담긴다. 답글은 없다
- 작성자만 지울 수 있고 다른 사람은 `FORBIDDEN`, 없는 댓글은 `NOT_FOUND`다. 이미 지운 댓글을 다시 지우면 같은 결과를 돌려준다
- 권한과 삭제한 자료의 오류는 자료 규칙과 같다

## 작업

| 요청 | 본문 또는 쿼리 | 성공 응답 |
| --- | --- | --- |
| GET /v1/jobs/{jobId} | 없음 | Job |
| POST /v1/jobs/{jobId}/cancel | 없음 | Job |
| GET /v1/projects/{projectId}/jobs | type, status, targetType, targetId, cursor, limit 선택 | JobList |

- 자료 분석 작업의 `type`은 `material_analysis`, `targetType`은 `material`, `targetId`는 자료 식별자다
- `inputVersions.materialVersion`은 작업을 만들 때의 자료 버전이다. 성공하면 `resultRef`에 `materialId`와 `revisionId`가 온다
- 실패하면 `error`에 `code`, `message`, `retryable`이 온다. 코드는 `error-codes.json`에서 HTTP 상태가 없는 항목이다
- 목록의 `status`는 쉼표로 여러 값을 줄 수 있다. 최근에 만든 작업부터 나온다
- 취소는 작업을 요청한 사람과 프로젝트 소유자만 할 수 있다. 그 밖의 팀원은 `FORBIDDEN`이다
- 화면을 닫는 것은 취소가 아니다. 취소는 이 요청으로만 한다

### 작업 상태

| 상태 | 뜻 | 다음 상태 |
| --- | --- | --- |
| queued | 실행을 기다림 | running, canceled |
| running | 실행자가 임대를 잡고 처리 중 | succeeded, failed, canceled, 내부 재시도 때 queued |
| succeeded, failed, canceled | 끝남 | 바뀌지 않음 |

- 대기 중인 작업을 취소하면 바로 canceled가 된다
- 실행 중인 작업을 취소하면 `cancelRequestedAt`이 기록되고 실행자가 확인한 뒤 canceled가 된다. 그동안 상태는 running이다
- 취소와 완료가 겹치면 먼저 확정된 쪽이 남는다. 취소가 확정된 작업의 결과는 반영하지 않는다
- 끝난 작업을 취소하면 오류 없이 지금 상태를 돌려준다
- 실행자가 멈춰 임대가 만료되면 같은 작업이 queued로 돌아가고 `attempt`가 오른다. 기본 3번까지 시도하고 넘으면 `JOB_ATTEMPTS_EXHAUSTED`로 실패한다
- 임대를 잃은 실행자의 늦은 결과는 반영하지 않는다
- 사용자가 다시 시도하면 새 작업이 만들어진다

## 이벤트

이벤트 기록은 지금 단계부터 남기고 구독 HTTP 연결은 편집 단계에서 연다. 그 전에는 화면이 작업과 자료를 다시 조회해 상태를 확인한다

| 종류 | 기록하는 때 | payload |
| --- | --- | --- |
| material.updated | 등록, 이름과 본문 변경, 분석 상태 변경 | materialId, materialVersion, status |
| material.deleted | 삭제 | materialId, materialVersion |
| material.note.updated | 팀 메모 저장 | materialId, noteVersion |
| material.comment.created | 댓글 작성 | materialId, commentId |
| material.comment.deleted | 댓글 삭제 | materialId, commentId |
| material.comment.updated | 댓글 해결과 다시 열기 | materialId, commentId |
| job.updated | 작업 등록, 취소 요청, 종료 | jobId, type, status, targetType, targetId |

## 구현에서 정한 것

설계서에 없어 구현하며 정한 항목이다

| 항목 | 기준 | 이유 |
| --- | --- | --- |
| 자료의 등록 원본 | 자료가 올린 파일과 입력한 주소를 직접 가진다 | 개정은 분석이 성공해야 생기므로 분석 전과 실패 뒤에도 출처를 보여 주고 다시 시도하려면 자료에 있어야 한다 |
| 개정의 요약과 발췌 | 개정에 요약과 발췌를 저장한다 | 자료 상세가 분석 결과를 다시 조회할 때 쓴다 |
| 실행 중으로 바뀌는 이벤트 | 기록하지 않는다 | 선점은 작업 행만 잠그는 짧은 트랜잭션이라 프로젝트 이벤트 순번을 함께 올리지 않는다. 실행 중 여부는 작업 조회로 확인한다 |
| 원문 주소의 권한 확인 | 서버가 파일을 직접 내려 주는 동안은 요청마다 세션과 참여 여부를 확인한다 | 팀원 제거 뒤 남은 주소로 받을 수 없게 한다. 외부 저장소로 바꾸면 주소 만료 시간까지는 쓸 수 있다 |

## 외부 설정과 남은 결정

| 항목 | 지금 상태 |
| --- | --- |
| 파일 저장소 | 제공자가 정해지지 않아 서버의 지정 폴더에 보관하고 서버가 서명한 주소로 주고받는다. 저장 위치는 환경변수로 바꾼다 |
| 요약 모델 | `MATERIAL_SUMMARY_AI_ENABLED`, `MATERIAL_SUMMARY_AI_MODEL`, `OPENAI_API_KEY`를 구성한다. 요약 요청이 완료되기 전에는 `summary`가 null이다 |
| 자료 파일 크기 제한 | 20MB는 검증용 기본값이다. 환경변수로 바꾸고 기능 지원 정보로 알린다 |
| 파일 검사 | 크기, 체크섬과 실제 형식을 확인한다. 악성 파일 검사와 파서 격리 실행은 운영 구성을 정할 때 추가한다 |
