# 계약 변경 기록

계약이 바뀐 내용을 최근 것부터 적는다. 프론트엔드는 다시 복사할 때 자기가 복사했던 지점 이후의 항목을 본다.
각 항목의 제목 아래에 그 변경이 머지된 main의 커밋을 적는다. 복사할 때 그 커밋을 프론트엔드의 계약 기록에 적는다.

지금의 기준 커밋은 `a28bc37`다. 스키마, 예제, 오류 목록이 마지막으로 바뀐 커밋이다.

## 2026-12-14 PPTX 내보내기에 표와 차트 반영

기준 커밋은 `a28bc37`다.

- PPTX의 표와 차트가 자리 표시 대신 PowerPoint에서 고칠 수 있는 표와 차트가 된다. 차트 값은 차트에 딸린 표에도 들어간다. 원 차트는 첫 계열만 옮긴다
- PowerPoint 표는 글이 넘치면 행이 늘어나고, 표와 차트의 회전, 뒤집기, 그림자, 한 겹 투명도와 차트의 눈금, 범례 줄바꿈은 PowerPoint 규칙을 따른다
- 무게 계산에 차트가 들어간다. 차트는 요소 무게에 10과 항목 수와 계열 수를 곱한 값을 더한다. 상한 5만과 오류 응답은 그대로다
- 도형 테두리, 말풍선 꼬리와 반경, 점선, 화살촉, 목록 들여쓰기, 그림자 거리, 글상자 뒤집기를 PDF와 PPTX 모두 화면 규칙에 맞췄다. 경로, 응답, 오류 코드는 그대로다

## 2026-12-14 내보내기에서 프로젝트 글꼴 사용

기준 커밋은 `a28bc37`다.

- PDF가 글상자, 표, 차트의 글꼴 이름(`ProjectFont-` 뒤에 글꼴 식별자)이 이 프로젝트에 올린 글꼴이면 그 글꼴 파일을 담아 그린다. 식별자는 화면과 같이 소문자여야 한다
- PDF에 들어가는 글꼴은 TTF와 윤곽이 glyf 모양인 OTF다. CFF 모양 OTF는 PDF 라이브러리가 담지 못해 Pretendard로 그린다. 깨진 글꼴 파일, 다른 프로젝트의 글꼴, 지운 글꼴도 Pretendard로 그리고 내보내기는 실패하지 않는다. 프론트의 안내 문구에서 CFF 모양 OTF는 PDF에서 Pretendard로 바뀐다고 알릴 수 있다
- 글꼴 파일에 없는 글자는 Pretendard로 그린다. 프로젝트 글꼴은 굵기 파일이 하나라 굵기 600 이상은 화면처럼 테두리를 더해 굵게 그리고 기울임은 글자를 기울여 그린다
- 한 번에 PDF에 담는 글꼴 파일의 크기 합은 30MB까지다. 넘으면 오류 없이 문서에 먼저 나온 글꼴부터 담고 나머지는 Pretendard로 그린다. 프로젝트 글꼴은 한 파일이 5MB, 한 프로젝트에 20개까지라 최대 100MB인데 20개를 모두 쓰는 문서는 힙 350MB쯤이 들었고 30MB면 100MB쯤이다
- PPTX는 글꼴 파일을 담지 않고 글자 묶음에 글꼴 이름만 적는다. 프로젝트 글꼴은 글꼴 파일 안의 글꼴 이름을 적고 찾을 수 없는 글꼴은 Pretendard로 적는다. 이 크기 상한은 PPTX에 걸리지 않는다
- 경로, 응답, 오류 코드와 다른 상한 값은 그대로다

## 2026-12-14 PDF 내보내기에 표와 차트 반영

기준 커밋은 `a28bc37`다.

- PDF가 표를 그린다. 열 너비와 행 높이(`columnWidths`, `rowHeights`)는 비율로 보고 표가 요소 상자를 채운다. 칸 안쪽 여백은 좌우 12, 상하 8이고 머리글 행은 굵게 쓴다. 칸을 넘친 글은 첫 줄부터 놓고 칸 경계에서 잘린다
- 표의 세로 정렬 기본값이 top에서 middle로 바뀐다. `TableStyle.verticalAlign`의 설명을 "없으면 middle"로 고쳤고 PDF가 이 기본값을 쓴다. 글상자의 기본값은 그대로 top이다. 줄 높이(`style.lineHeight`)는 없으면 1.4다
- PDF가 막대, 선, 원 차트를 그린다. 제목, 범례, 눈금과 값 글자는 프론트 화면과 같은 규칙이다
- 도형과 표의 테두리는 굵기 전체가 요소 상자 안쪽에 보이게 그린다. 보이는 굵기는 `strokeWidth`와 짧은 변의 절반 가운데 작은 값이고 상자로 자르지 않는다. 편집기 화면은 프론트의 다음 PR에서 같은 규칙으로 바뀌므로 그 전에는 화면과 PDF의 테두리가 조금 다를 수 있다
- 경로, 응답, 오류 코드와 상한 값은 그대로다

## 2026-12-14 PDF 내보내기에 새 요소 반영

기준 커밋은 `52f87ba`다.

- PDF가 새 도형 종류(선, 삼각형, 별, 다각형, 말풍선)와 테두리 선 모양, 선의 화살표를 그린다
- 글상자의 서식 구간(굵게, 기울임, 밑줄, 취소선, 색), 목록, 세로 정렬, 자간을 그린다. 기울임은 글자를 기울여 근사한다
- 슬라이드 배경(단색, 그라데이션, 이미지)과 요소의 투명도, 뒤집기를 그린다. 투명도는 화면처럼 그림자까지 묶은 요소 전체에 한 겹으로 걸린다. 그림자는 번짐 없이 같은 모양을 그림자 색으로 옮겨 그리고 글자 그림자는 글로 꺼내지지 않는다
- 표와 차트는 PDF에서도 아직 "아직 파일에 옮기지 못하는 요소예요" 자리 표시다. 경로, 응답, 오류 코드와 상한 값은 그대로다

## 2026-12-14 PPTX 내보내기의 새 요소와 발표자 노트

기준 커밋은 `52f87ba`다.

- PPTX 내보내기가 글상자의 서식 구간(굵게, 기울임, 밑줄, 취소선, 색)과 목록, 세로 정렬, 자간을 옮긴다
- 도형 일곱 종류와 테두리 선 모양, 선의 화살표, 그라디언트를 옮긴다. 별과 다각형은 꼭짓점을 이은 자유형 도형이 된다
- 요소의 투명도, 그림자, 뒤집기와 슬라이드 배경(단색, 그라디언트, 이미지의 `cover`와 `contain`)을 옮긴다. 배경 이미지도 이미지 크기 합 상한과 WebP 풀기 시간에 같이 센다. 읽지 못한 배경 이미지는 배경 없이 둔다. 묶음은 낱개 요소로 두고 잠금은 옮기지 않는다
- 발표 대본이 있는 슬라이드는 키워드와 전환 멘트를 발표자 노트에 넣는다. 대본이 없는 슬라이드는 노트를 만들지 않는다
- 표와 차트는 아직 같은 자리의 자리 표시다. PDF는 지금처럼 편집기 고도화 전 형식만 옮긴다
- 무게 계산이 바뀌었다. 슬라이드는 10, 발표자 노트가 있는 슬라이드는 20, 요소는 1(별은 4, 다각형은 3)로 세고 그림자가 있는 요소와 그라데이션이 있는 도형은 1씩 더한다. 글상자는 줄 수와 서식 구간 수, 글자 100자마다 1을 더하고 표는 칸 수와 칸 글자 100자마다 1을 더한다. 상한 5만과 오류 응답은 그대로다

## 2026-12-14 AI 수정 적용 때 서식 구간 보존

기준 커밋은 `a8ee2bc`다.

- `POST /v1/ai-proposals/{proposalId}/apply`가 글상자의 글을 바꿀 때 서식 구간을 지우지 않고 바뀐 글에 맞춰 남긴다. 경로, 응답 형식, 실시간 이벤트, 버전 충돌 처리는 그대로이고 적용 결과와 이벤트의 요소 내용에 남긴 `ranges`가 담긴다
- 글 전체에 걸린 구간은 새 글 전체로 늘린다
- 일부에 걸린 구간은 덮던 글이 새 글에 그대로 있으면 그 자리로 옮긴다. 여러 번 나오면 원래 시작에 가장 가까운 것을 쓰고, 없으면 같은 위치에 두지 않고 지운다
- 옮긴 구간이 앞 구간과 겹치면 뒤의 것을 지운다. 남은 구간은 시작 순이다
- 서식 구간이 없던 글상자의 적용 결과는 전과 같다

## 2026-12-14 발표 PDF 내보내기

기준 커밋은 `94ff703`다.

- `GET /v1/presentations/{presentationId}/export?format=pdf`를 더했다. 권한, 오류, 보호 장치, 파일 이름은 PPTX 내보내기와 같고 `Content-Type`은 `application/pdf`다
- 한 쪽이 슬라이드 하나다. 캔버스 1px을 0.75pt로 옮겨 1280x720 캔버스는 960x540pt 쪽이 된다. 슬라이드가 없는 발표는 빈 쪽 하나다
- 편집기 고도화 전 형식인 글상자, 사각형과 원(채우기, 그라데이션, 테두리, 모서리 둥글림), 이미지와 자르기를 위치, 크기, 회전, 쌓임 순서대로 그린다. 표, 차트, 새 도형 종류와 모르는 요소 종류는 같은 자리와 크기에 "아직 파일에 옮기지 못하는 요소예요" 자리 표시를 둔다. 서식 구간, 새 속성, 슬라이드 배경은 아직 그리지 않는다
- 글상자는 글자로 넣어 선택과 검색이 된다. 줄바꿈은 편집 화면과 같은 규칙(띄어쓰기 기준, 한 줄보다 긴 낱말만 글자 단위)이다
- 글꼴은 Pretendard만 쓴다. 다른 글꼴 이름도 Pretendard에서 가장 가까운 굵기로 그리고 Pretendard에 없는 글자(이모지, 한자 등)는 건너뛴다
- 이미지는 PPTX와 같은 규칙으로 읽어 WebP는 투명한 부분이 없으면 JPEG, 있으면 PNG로 바뀐다. JPEG는 그대로 담고 PNG는 긴 변을 2560px로 줄여 담는다. PNG가 4천만 픽셀을 넘거나 한 번에 푸는 픽셀 합이 4억을 넘으면 그 이미지는 "이미지를 불러오지 못했어요" 자리 표시가 된다
- 기능 지원 정보의 `formats`가 `["pptx", "pdf"]`다. 예제 `capabilities.json`도 바꿨다

## 2026-12-14 PPTX 내보내기의 WebP 담기

기준 커밋은 `c408942`다.

- 발표 내보내기에서 투명한 부분이 없는 WebP는 JPEG로, 투명한 부분이 있는 WebP만 PNG로 담는다. 이미지 크기 합 100MB 상한도 이렇게 바꾼 크기로 센다. 그래서 WebP 사진 수십 장인 발표도 거절되지 않는다
- 손실 WebP의 색이 틀리게 들어가던 것을 고쳤다. 경로, 응답, 오류 코드와 상한 값은 그대로다

## 2026-12-14 발표 PPTX 내보내기

기준 커밋은 `438fa3e`다.

- `GET /v1/presentations/{presentationId}/export?format=pptx`를 더했다. 요청한 때 저장된 발표 전체를 PowerPoint 파일로 만든 뒤 한 번에 보낸다. 응답은 파일 바이트이고 `Content-Disposition`은 `filename*=UTF-8''`의 첨부 파일 이름, `Cache-Control`은 `no-store`다
- 파일 이름은 프로젝트 이름이다. 파일 이름에 못 쓰는 글자는 `_`로 바꾸고 비면 `presentation`이다
- 팀원이 아니거나 다른 프로젝트의 발표면 `NOT_FOUND`, 팀에서 빠졌으면 `ACCESS_DENIED`다. `format`이 없거나 `formats`에 없는 값이면 `fieldErrors`의 `format`, `INVALID`를 담은 `VALIDATION_FAILED`다
- 요소와 슬라이드 배경의 이미지 파일(같은 파일은 한 번) 크기 합이 100MB를 넘거나, 파일에 넣을 이미지를 WebP는 PNG로 바꾼 크기로 센 합이 100MB를 넘으면 파일을 만들기 전에 `fieldErrors`의 `images`, `TOO_LARGE`를 담은 `VALIDATION_FAILED`다. 슬라이드 수의 10배와 요소 수, 글 줄 수를 더한 값이 5만을 넘어도 파일을 만들기 전에 `fieldErrors`의 `presentation`, `TOO_LARGE`를 담은 `VALIDATION_FAILED`다. 서버가 동시에 만드는 파일이 많으면 `RATE_LIMITED`(429)와 `Retry-After`다
- 편집기 고도화 전 형식인 글상자, 사각형과 원, 이미지를 옮긴다. 표, 차트, 새 도형 종류는 같은 자리와 크기의 자리 표시 도형이 되고, 지운 파일과 읽지 못한 이미지는 "이미지를 불러오지 못했어요" 자리 표시가 된다. WebP를 푸는 시간이 길면 남은 WebP는 자리 표시가 된다. 서식 구간, 새 속성, 슬라이드 배경은 아직 옮기지 않는다
- 기능 지원 정보의 `formats`가 `["pptx"]`다. 예제 `capabilities.json`도 바꿨다

## 2026-12-14 슬라이드 차트 요소

기준 커밋은 `cebed9b`다.

- 요소 종류에 `chart`를 더했다. 요소 추가 요청의 종류에도 있다
- `content`는 `ChartContent`다. 필수 `kind`(`bar`, `line`, `pie`), `categories`(1자에서 50자 글 1개에서 20개), `series`(1개에서 6개의 `ChartSeries`)와 선택 `title`(100자)이고 다른 키는 거절한다
- `ChartSeries`는 `{ name, values }`다. `name`은 50자까지, `values`는 수 배열이고 길이가 `categories`와 같다. 값은 유한한 수이고 절댓값이 1조 미만이다. 글 길이는 글자 수로 센다
- `pie`는 첫 계열만 그린다. 다른 계열도 받아 저장하지만 그리지 않는다. 첫 계열 값은 0 이상이고 모두 0이면 받은 뒤 빈 원으로 그린다
- `style`은 `ChartStyle`이다. 필수 `fontFamily`, `fontSize`, `color`, `palette`(색 1개에서 12개), 선택 `showLegend`(없으면 true), `showValues`(없으면 false)와 공통 항목이다. `palette`는 계열 순서대로, `pie`는 항목 순서대로 쓰고 모자라면 처음부터 다시 쓴다
- 맞지 않으면 추가와 수정 모두 `VALIDATION_FAILED`다. `kind`만 바꾸는 수정도 `content`를 통째로 보내고 그 안에서 판정한다
- AI 슬라이드 수정과 발표 대본 생성은 차트의 글을 읽지 않는다. 발표 생성이 그리는 차트는 지금처럼 도형과 글상자다
- 예제 `element-chart.json`과 잘못된 예제 `invalid/element-chart-palette-too-long.json`을 추가했다

## 2026-12-14 슬라이드 표 요소

기준 커밋은 `18a7a9f`다.

- 요소 종류에 `table`을 더했다. 모르는 종류는 자리만 표시하는 처리를 먼저 배포한 뒤 쓴다. `chart`는 아직 `VALIDATION_FAILED`다
- `content`는 `TableContent`다. `cells`는 행 배열이고 각 행은 셀 배열이며 행 1에서 20, 열 1에서 10, 모든 행의 셀 수가 같다. 병합 셀은 없다
- 셀은 `{ text, fill?, color?, bold?, align? }`이고 다른 키는 거절한다. `text`는 500자(글자 수)까지, `fill`은 색 또는 null이다
- `columnWidths`는 열 수만큼, `rowHeights`는 행 수만큼의 양수 상대 비율이고 선택 값이다. `headerRow`가 true이면 첫 행에 `style.headerFill`과 `style.headerColor`를 쓴다
- `style`은 `TableStyle`이다. 필수는 `fontFamily`, `fontSize`, `color`, `borderColor`(색 또는 null), `borderWidth`(0 이상), 선택은 `fill`(색 또는 null), `headerFill`, `headerColor`, `align`, `verticalAlign`, `lineHeight`와 공통 항목이다
- 셀 하나를 고쳐도 `content`를 통째로 보낸다. 같은 표의 동시 수정은 나중 저장이 `VERSION_CONFLICT`다. `content` 64KB 상한이 같아서 가장 큰 표에 긴 글을 채우면 `VALIDATION_FAILED`다
- AI 슬라이드 수정과 발표 대본 생성은 표의 글을 읽지 않는다
- 예제 `element-table.json`과 잘못된 예제 `invalid/element-table-merged-cell.json`을 추가했다

## 2026-12-14 슬라이드 복제

기준 커밋은 `b94e716`다.

- 슬라이드 추가 `POST /v1/presentations/{presentationId}/slides`에 `sourceSlideId`(선택)를 더했다. 없으면 지금과 같이 빈 슬라이드를 만든다. 있으면 원본의 `layoutId`, `background`, 지우지 않은 요소를 새 슬라이드로 복사하고 위치는 지금처럼 `afterSlideId`로 정한다
- `sourceSlideId`와 `layoutId`를 함께 보내면 `VALIDATION_FAILED`(422)다. 원본이 이 발표의 지금 세대에 남은 슬라이드가 아니면 `VALIDATION_FAILED`(422)와 `fieldErrors`의 `sourceSlideId`, `INVALID`이고 다른 프로젝트의 슬라이드도 같은 오류다
- 새 슬라이드의 `slideId`는 지금처럼 클라이언트가 만들고 복사한 요소의 식별자는 서버가 만든다. 요소는 버전 1에서 시작하고 위치와 크기, 회전, 쌓임 순서(같은 `z` 안의 순서 포함), 내용, 스타일, `sourceRefs`, 이미지의 `fileObjectId`, `url`, `materialId`가 그대로다. `style.groupId`는 원본 묶음마다 새 값 하나로 바뀐다
- 응답과 `slide.created` 이벤트의 `resource`에 복사된 요소와 배경이 모두 담긴다. 변경 이력에는 남지 않는다
- 스키마 `SlideCreateRequest`에 `sourceSlideId`와 `layoutId`를 함께 받지 않는 조건을 더했다. 예제 `slide-duplicate-request.json`, `invalid/slide-duplicate-request-with-layout.json`, `slide-duplicate-response.json`을 추가했다

## 2026-12-14 글상자 서식 구간과 문단 스타일

기준 커밋은 `d98ef17`다.

- 글상자 `content.ranges`를 선택으로 받는다. 구간은 `{ start, end, bold?, italic?, underline?, strike?, color? }`이고 서식 키가 하나 이상 있어야 하며 200개까지다. 정의는 `document.schema.json`의 `TextContent`, `TextRange`에 있다
- `start`, `end`는 `text`의 UTF-16 코드 단위 위치(JS 문자열 인덱스)다. 0 이상, `start`가 `end`보다 작고 `end`는 글의 UTF-16 길이 이하다. 글 길이 2000자는 글자 수로 세니 이모지 하나는 구간 위치로 두 단위다. 줄바꿈은 한 단위다
- 구간은 `start` 순으로 정렬하고 겹치지 않는다. 맞닿는 것은 된다. 글 밖, 겹침, 뒤집힌 순서, 서식 없는 구간, 201개 이상은 추가와 수정 모두 `VALIDATION_FAILED`다. 대리 쌍 가운데를 자르는지는 서버가 보지 않는다
- `content`는 통째로 바뀐다. `text`를 바꾸는 수정은 `ranges`도 같이 보내고, 빠뜨리면 구간이 사라진다. AI 슬라이드 수정이 글을 바꾼 글상자도 구간이 사라지고 변경 기록의 전 상태에는 구간이 남는다
- 글상자 `style`에 선택 항목 `italic`, `underline`, `strike`(boolean), `list`(`none`, `bullet`, `number`), `verticalAlign`(`top`, `middle`, `bottom`), `letterSpacing`(-0.2에서 2)을 받는다
- 예제 `element-text-ranges.json`과 잘못된 예제 `invalid/element-text-range-without-format.json`을 추가했다

## 2026-12-14 슬라이드 배경

기준 커밋은 `f44fbd1`다.

- 슬라이드에 선택 항목 `background`를 더했다. 단색 `{ type: "color", color }`, 그라디언트 `{ type: "gradient", startColor, endColor, angle }`(도형의 `gradient`와 같은 규칙), 이미지 `{ type: "image", fileObjectId, url, fit? }` 가운데 하나다. `fit`은 `cover` 또는 `contain`이고 없으면 `cover`로 본다. 정하지 않은 슬라이드에는 항목이 없어 기존 발표의 응답은 그대로다
- 슬라이드 수정 `PATCH /v1/slides/{slideId}`를 더했다. `Idempotency-Key`가 필수이고 본문은 `{ generation, clientMutationId, patch: { background } }`다. `background`가 null이면 지운다. `patch`에 `background`가 없거나 다른 키가 있으면 `VALIDATION_FAILED`(422)다
- 세대만 비교하고 슬라이드 버전은 비교하지 않아 마지막 저장이 이긴다. 세대가 다르거나 지운 슬라이드면 `VERSION_CONFLICT`(409)다. 저장하면 `slideVersion`과 `presentationVersion`이 1씩 오르고 같은 값을 다시 저장해도 오른다
- 이미지 배경은 요소 이미지와 같이 그 프로젝트의 PNG, JPEG, WebP 파일만 되고 그 밖은 `VALIDATION_FAILED`다. `url`은 서버가 요소 이미지와 같은 주소로 붙이고 요청에 넣으면 `VALIDATION_FAILED`다. 모르는 키와 모르는 `type`도 같다
- 응답은 `MutationResponse`이고 `background`(지웠으면 null), `slideVersion`, `presentationVersion`, `generation`, `clientMutationId`, `eventId`를 담는다
- 이벤트 종류 `slide.updated`를 더했다. `resourceId`가 슬라이드, `resourceVersion`이 새 슬라이드 버전이고 `presentationVersion`과 `generation`을 싣는다. `payload`는 응답에서 `clientMutationId`와 `eventId`를 뺀 같은 값이다. 변경 이력에는 남지 않는다
- 스키마 `SlideBackground`, `ColorBackground`, `GradientBackground`, `ImageBackground`(문서), `SlideUpdateRequest`(API)를 추가하고 `Slide`, `DocumentChange`, `Event`, `EventType`을 고쳤다. 예제 `slide-update-request.json`, `slide-update-request-clear.json`, `invalid/slide-update-request-with-url.json`, `slide-update-response.json`, `event-slide-updated.json`을 추가했다

## 2026-12-14 도형 종류와 선 모양

기준 커밋은 `81f17d6`다.

- 도형 `content.shape`에 `line`, `triangle`, `star`, `polygon`, `bubble`을 더했다. `rect`, `ellipse`는 그대로다. 그리는 방법은 `README.md`의 문서 형식과 `document.schema.json`의 `ShapeContent`에 있다
- `star`는 `content.points`(4에서 12 정수, 없으면 5)와 `content.innerRatio`(0.2에서 0.8, 없으면 0.5), `polygon`은 `content.sides`(5에서 12 정수, 없으면 6)를 선택으로 받는다. 다른 도형에 오면 `VALIDATION_FAILED`다. 서버는 없는 값을 채우지 않는다
- 모든 도형의 `style.strokeDash`는 `solid`, `dash`, `dot`이고 없으면 `solid`다
- `line`의 `style.lineStart`, `style.lineEnd`는 `none` 또는 `arrow`이고 없으면 `none`이다. 선이 아닌 도형에 오면 `VALIDATION_FAILED`다. 선도 `fill` 키는 있어야 하고 null이어도 된다
- `gradient`는 `line`이 아닌 도형에만 받는다. `cornerRadius`는 모든 도형에 받고 그릴 때는 `rect`와 `bubble`만 쓴다
- 수정에서 `content`나 `style` 한쪽만 보내도 저장된 다른 쪽과 맞춰 본다. `lineEnd`가 있는 선을 `content`만 바꿔 사각형으로 만들거나 그라디언트가 있는 도형을 선으로 바꾸면 `VALIDATION_FAILED`이고, 맞지 않는 항목을 뺀 `style`을 함께 보내야 한다
- 예제 `element-shape-line-arrow.json`, `element-shape-star.json`과 잘못된 예제 `invalid/element-shape-line-gradient.json`, `invalid/element-shape-sides-on-star.json`을 추가했다

## 2026-12-14 자료 댓글의 글 위치와 해결

기준 커밋은 `1bfc0a5`다.

- 댓글 작성 `POST /v1/materials/{materialId}/comments`에 `anchor`(선택) `{ exact, prefix, suffix, start, end }`를 받는다. `exact`는 필수로 1자에서 1000자, `prefix`와 `suffix`는 각 100자 이하, `start`와 `end`는 화면이 만든 위치 문자열로 각 1자에서 1000자이고 둘 다 있거나 둘 다 없다. 모르는 키나 틀린 형식은 `VALIDATION_FAILED`(422)다. 서버는 뜻을 해석하지 않고 그대로 돌려준다
- 댓글 응답과 목록에 `anchor`가 담긴다. 위치 없는 댓글에는 항목이 없고 기존 댓글은 그대로다
- 해결 `PATCH /v1/materials/{materialId}/comments/{commentId}`를 더했다. 본문은 `{ resolved }`이고 응답은 댓글이다. 자료에 쓸 수 있는 팀원이면 누구나 해결하고 다시 연다. 해결한 댓글에 `resolvedAt`, `resolvedBy`(`userId`, `name`)가 담기고 해결되지 않은 댓글에는 항목이 없다. 같은 상태로 다시 보내면 그대로 돌려준다. 지운 댓글과 다른 자료의 댓글은 `NOT_FOUND`(404)다
- 이벤트 종류 `material.comment.updated`를 더했다. 해결하거나 다시 열 때만 남고 payload는 `materialId`, `commentId`다
- 스키마 `MaterialCommentAnchor`, `MaterialCommentUpdateRequest`를 추가하고 `MaterialComment`, `MaterialCommentRequest`, `EventType`을 고쳤다. 예제 `material-comment-anchored.json`, `material-comment-request-anchor.json`, `material-comment-request-anchor-invalid.json`, `material-comment-update-request.json`을 추가했다

## 2026-12-14 슬라이드 요소 공통 속성

기준 커밋은 `e907b50`다.

- 글상자, 도형, 이미지의 `style`에 선택 항목 `opacity`, `shadow`, `locked`, `groupId`, `flipX`, `flipY`를 넣을 수 있다. 정의는 `document.schema.json`의 `TextStyle`, `ShapeStyle`, `ImageStyle`, `Shadow`, `GroupId`에 있다
- `opacity`는 0에서 1이다. `shadow`는 `color`, `blur`(0에서 100), `offsetX`와 `offsetY`(각각 -100에서 100, 캔버스 단위), `opacity`(0에서 1)를 모두 담는다. `locked`, `flipX`, `flipY`는 boolean이고 `groupId`는 소문자 UUID다
- 이미지의 `style`은 지금까지 빈 객체만 받았고 이제 공통 항목만 받는다
- 서버는 저장만 한다. 잠긴 요소의 수정을 거절하지 않고 같은 `groupId`의 짝을 보지 않는다. 범위를 벗어난 값과 모르는 키는 추가와 수정 모두 `VALIDATION_FAILED`다
- `content`와 `style`은 각각 JSON으로 64KB까지다. 넘으면 추가와 수정 모두 `VALIDATION_FAILED`다
- 없는 항목은 응답에도 넣지 않는다. 기존 문서의 응답과 `schemaVersion` 1은 그대로다. 글만 바꾸는 AI 슬라이드 수정은 `style`을 그대로 둔다
- 예제 `element-shape-common-style.json`과 잘못된 예제 `invalid/element-shadow-out-of-range.json`을 추가했다

## 2026-12-14 조사 요청의 인용

기준 커밋은 `3e3b682`다.

- 조사 요청 `POST /v1/projects/{projectId}/research-jobs`에 `quote`(선택) `{ materialId, text }`를 받는다. 새 조사, 이어 묻기(`followUpJobId`), 기존 자료 반영(`materialId`, `operation`) 모두에 붙일 수 있다. 인용 없는 요청은 그대로다
- `text`는 앞뒤 공백을 뺀 1자 이상 3000자 이하이고 그 밖이나 `quote`에 다른 키가 있으면 `VALIDATION_FAILED`(422)다. `materialId`가 다른 프로젝트 자료, 지운 자료, 없는 자료이면 `NOT_FOUND`(404)다. 글이 자료에 실제로 있는지는 확인하지 않는다
- 작업 목록과 상세의 `research.quote`에 `{ materialId, text }`가 담긴다. 인용 없는 조사에는 항목이 없다
- 조사 답변은 인용 글을 근거로 삼고, 이어 묻는 조사에는 앞선 차례의 인용도 함께 간다
- 스키마 `ResearchQuote`를 추가하고 `MaterialResearchJobRequest`와 `Job.research`에 `quote`를 더했다. 예제 `material-research-quote-request.json`, `material-research-quote-request-invalid.json`, `job-research-quoted.json`을 추가했다

## 2026-12-12 결제 수단 변경

기준 커밋은 `f3c67cc`다.

- 결제 시작 `POST /v1/billing/checkouts`에 `kind: card_change`를 받는다. 본문은 `{ kind }`뿐이고 카드 등록과 확인, 상태 조회는 구독 시작과 같다. 설명은 `billing.md`의 결제 수단 변경에 있다
- 응답의 `planKey`는 지금 요금제, `amountMinor`는 0이다. 재시도 중인 구독이면 확인 뒤 새 카드로 바로 결제하며 `amountMinor`가 구독 금액이 된다
- 새 카드로 한 밀린 결제가 거절되면 결제는 `succeeded`이고 `failure`에 결제 실패 코드가 담긴다. 카드는 바뀌고 구독은 재시도 중 그대로다
- 살아 있는 구독이 없거나 환불을 처리하는 중이면 `BILLING_SUBSCRIPTION_NOT_ACTIVE`(409)다
- 새 카드로 한 밀린 결제는 결제 내역에 `payment`로 나오고 거절되면 `failed`다
- 새 카드로 결제하는 동안 해지하면 승인 결과를 본 뒤 처리한다. 결제 전에 기간이 지났으면 결제하지 않고 `amountMinor`가 0이다
- 예제 `checkout-card-change.json`을 추가했다

## 2026-12-12 탈퇴 때 저장한 카드 삭제

- 탈퇴 `DELETE /v1/me`가 끝나면 저장한 카드의 빌링키를 토스에서 지우도록 맡기고 카드 정보를 비운다. 토스 삭제가 실패해도 탈퇴 응답은 그대로 202이고 서버가 다시 시도한다. 결제 기록은 그대로 남는다
- 요청과 응답 형식, 스키마, 오류 코드는 바뀌지 않는다

## 2026-12-12 환불 조건의 AI 작업 사용

- 환불 판정 `refund.reason`의 `used`에 한도에서 차감하지 않는 목차 생성과 슬라이드 AI 수정 작업도 센다. 기준 결제 뒤에 두 작업을 요청했으면 `eligible`이 false이고 환불 요청은 `BILLING_REFUND_NOT_ALLOWED`(409)다. 전에는 한도에서 차감하는 작업만 셌다
- 실패하거나 취소된 작업과 결제 전 작업은 그대로 세지 않고, 자료를 올리면 자동으로 도는 본문 추출은 세지 않는다. 사용량 한도와 스키마, 오류 코드는 바뀌지 않는다

## 2026-12-12 결제 내역과 구독 중 탈퇴

기준 커밋은 `282c10e`다.

- 결제 내역 `GET /v1/billing/transactions?cursor=&limit=`를 더했다. 응답은 `{ items, nextCursor }`이고 항목은 `{ id, kind, description, amountMinor, currency, status, occurredAt, receiptUrl, testMode }`다. 내 기록만 최근 순으로 나오고 `limit`은 1에서 100, 기본 20이다. 남의 기록이나 틀린 커서는 `INVALID_CURSOR`(422)다
- `kind`는 `payment`, `refund`이고 `status`는 `done`, `failed`, `canceled`다. 승인 중인 정기 결제는 끝난 뒤에 나오고 부분 취소된 결제는 `done`이다. `occurredAt`은 결제가 승인되거나 실패한 시각, 환불은 요청한 시각이고 취소되어도 바뀌지 않는다. 환불은 끝난 뒤에 `done`이나 `failed`로 나오고 환불된 결제는 `canceled`다. `receiptUrl`은 토스 영수증 주소이고 없으면 null이다. `testMode`는 그 결제를 테스트 키로 처리했는지다
- 살아 있는 구독이 있으면 탈퇴 `DELETE /v1/me`가 `BILLING_SUBSCRIPTION_EXISTS`(409), 처리 중인 결제가 있으면 `BILLING_CHECKOUT_IN_PROGRESS`(409)다. 재인증 증명보다 먼저 확인한다. 카드 등록 전인 결제는 탈퇴할 때 닫고 결제 기록은 지우지 않는다
- 스키마 `BillingTransaction`, `BillingTransactionList`와 예제 `billing-transactions.json`을 추가했다. 두 오류 코드의 설명에 탈퇴를 더했다

## 2026-12-12 구독 환불

기준 커밋은 `56140b3`다.

- 환불 `POST /v1/me/subscription/refund`를 더했다. 본문 없이 `Idempotency-Key`가 필요하고 202 `{ subscription }`으로 답한다. 토스 결제 취소가 확인되면 구독이 끝나 `free`와 `lastEnded.reason` `refunded`다. 설명은 `billing.md`의 환불에 있다
- 내 구독 조회에 필수 값 `refund`를 더했다. 구독 중이 아니면 null이고 `{ eligible, reason, deadline, status }`다. reason은 period_passed, used, canceled이고 status는 processing, failed다
- 기준 결제는 구독 시작이나 정기 결제의 가장 최근 승인이고 그 뒤 7일 안에 한도에서 차감되는 AI 작업이 없어야 한다. 기준 뒤에 낸 상위 변경 차액은 같이 환불한다
- 처리하는 동안은 무료 한도로 판정하고 상위 변경은 `BILLING_SUBSCRIPTION_NOT_ACTIVE`다
- 기준 결제의 환불이 확인되면 차액 환불이 실패해도 구독이 끝난다. 기준 결제의 환불이 실패하면 구독이 남고 `refund.status`가 failed다
- 오류 코드 `BILLING_REFUND_NOT_ALLOWED`(409)를 더했다. 기한이 지났거나 AI 작업을 썼거나 토스에서 기준 결제가 이미 취소되었거나 앞 환불이 실패한 경우다
- 예제 `subscription-refund-processing.json`을 추가했고 구독 예제들에 `refund`를 넣었다

## 2026-12-12 구독 해지와 요금제 변경

기준 커밋은 `eefdc90`다.

- 해지 예약 `POST /v1/me/subscription/cancel`과 되돌리기 `POST /v1/me/subscription/resume`을 더했다. 기간이 끝날 때까지 지금 요금제 한도를 쓰고 다음 결제를 하지 않는다. 재시도 중인 구독은 바로 끝나고 기간이 끝난 해지 예약은 되돌릴 수 없다. 설명은 `billing.md`의 해지와 요금제 변경에 있다
- 상위 변경 견적 `GET /v1/billing/upgrade-quote?planKey=`와 상위 변경 결제 `POST /v1/billing/checkouts` 본문 `{ kind: "upgrade", planKey, planVersion, expectedAmountMinor }`를 더했다. 저장한 카드로 남은 기간의 차액을 결제하고 202 CheckoutStatus를 돌려준다. 결제가 확인된 뒤에만 요금제가 오르고 결제일은 그대로다. 금액이 견적과 다르면 `VERSION_CONFLICT`다
- 하위 변경 예약 `POST /v1/me/subscription/downgrade` 본문 `{ planKey, planVersion }`과 지우기 `DELETE /v1/me/subscription/downgrade`를 더했다. 다음 결제일부터 적용된다
- 해지, 되돌리기, 하위 예약과 지우기는 `Idempotency-Key`가 필요하고 응답은 `{ subscription }`이다. 스키마 `SubscriptionReply`, `UpgradeQuote`를 더했다
- 내 구독 조회에 필수 값 `pendingPlan`을 더했다. 예약한 하위 요금제의 `{ planKey, effectiveAt }`이고 예약이 없거나 해지를 예약했으면 null이다
- 오류 코드 `BILLING_SUBSCRIPTION_NOT_ACTIVE`(409, 구독이 없거나 결제가 밀린 구독), `BILLING_PAYMENT_METHOD_REQUIRED`(409, 저장한 카드가 없음)를 더했다
- 예제 `subscription-cancel-scheduled.json`, `subscription-downgrade-scheduled.json`, `upgrade-quote.json`, `checkout-upgrade.json`을 추가했다

## 2026-12-12 요청 제한의 다시 시도 시간

- 시간당 요청 제한을 넘은 429 `RATE_LIMITED`의 `Retry-After`는 이제 제한 구간이 끝날 때까지 남은 초다. 1보다 작으면 1이다. 전에는 남은 시간과 관계없이 구간 길이 3600을 돌려줬다
- 인증 코드 요청, 익명 세션 발급, 소셜 로그인 시작, 자료 조사와 출처 대조, AI 수정 제안, 발표 대본, 결제 시작의 시간당 제한에 같이 적용된다
- 응답 형식과 오류 코드는 바뀌지 않는다

## 2026-12-12 프로젝트 이미지 목록

기준 커밋은 `d4e868c`다.

- `GET /v1/projects/{projectId}/images`를 더했다. 슬라이드에 이미지를 놓을 때 고를 목록으로, 이미지 요소 추가가 받는 파일과 같은 기준인 이 프로젝트의 PNG, JPEG, WebP 중 지운 자료의 원본이 아닌 것만 최근 것부터 나온다. 메모 이미지, 조사 저장 때 복사한 이미지, 이미지 파일 자료의 원본이 모두 나오고 GIF는 나오지 않는다
- 응답은 `stage-2.schema.json`의 `ProjectImageList`다. 항목은 `fileObjectId`, `url`, `fileName`, `mimeType`, `sizeBytes`, `createdAt`, `materialId`이고 `fileName`은 올린 파일이 아니면 null, `materialId`는 이미지 파일 자료의 원본이 아니면 null이다
- 활성 팀원만 조회하고 팀원이 아니면 `NOT_FOUND`다. limit은 기본 30, 최대 100이고 cursor는 앞 페이지 마지막 `fileObjectId`다. 틀린 cursor는 `INVALID_CURSOR`다
- 예제 `project-image-list.json`을 더했다. 오류 코드는 바뀌지 않는다

## 2026-12-12 정기 결제와 실패 재시도

기준 커밋은 `8666123`다.

- 구독 기간이 끝나면 서버가 저장한 카드로 다음 기간을 결제한다. 결제일은 처음 시작한 시각에서 한 달씩 센다. 설명은 `billing.md`의 정기 결제에 있다
- 내 구독 조회 `status`에 `past_due`가 온다. 정기 결제가 실패해 3일 간격으로 3번까지 다시 시도하는 중이고 그동안 유료 한도를 쓴다
- 내 구독 조회에 필수 값 `retry`와 `lastEnded`를 더했다. `retry`는 past_due일 때 `{ attempt, maxAttempts, nextAttemptAt }`이고 아니면 null이다. `lastEnded`는 free일 때 가장 최근에 끝난 구독의 `{ reason, at }`이고 reason은 payment_failed, canceled, refunded다
- past_due면 `nextChargeAt`이 다음 재시도 시각이다
- 기간이 끝난 구독도 정기 결제가 갱신하거나 끝낼 때까지는 살아 있어 새 결제 시작은 `BILLING_SUBSCRIPTION_EXISTS`다
- 결제를 확인하는 중에 토스 결제가 중단이나 취소로 끝나 있으면 기다리지 않고 `BILLING_PAYMENT_FAILED`로 끝난다
- 예제 `subscription-past-due.json`, `subscription-ended.json`을 추가했다. 오류 코드는 바뀌지 않는다

## 2026-12-12 인증 코드 메일 전송과 용도 누락

- 인증 코드 요청에 `purpose`가 없으면 500이 아니라 422 `VALIDATION_FAILED`다
- 메일은 코드를 저장한 뒤에 보낸다. 보내지 못하면 그 코드를 지우고 이메일 기준 요청 횟수에는 넣지 않는다. 접속 주소와 브라우저 기준 횟수에는 그대로 센다. 응답은 전처럼 503 `PROVIDER_UNAVAILABLE`과 `Retry-After`이고 메일이 회복되면 60초를 기다리지 않고 다시 요청할 수 있다
- 응답 형식과 오류 코드는 바뀌지 않는다

## 2026-12-12 요소 입력과 프로젝트 글꼴 상한

기준 커밋은 `a8340f4`다.

- 글상자 글 2000자, 글꼴 이름 100자, 글자 크기 400, 이미지 설명 255자를 넘는 요소 추가와 수정은 `VALIDATION_FAILED`다. `document.schema.json`의 `TextContent`, `TextStyle`, `ImageContent`에 같은 상한을 적었다
- 슬라이드 하나에 요소는 200개까지다. 넘는 추가는 `VALIDATION_FAILED`와 `fieldErrors`의 `element`, `LIMIT_EXCEEDED`다
- 프로젝트 글꼴은 20개까지다. 넘는 등록은 `VALIDATION_FAILED`와 `fieldErrors`의 `file`, `LIMIT_EXCEEDED`다. 이미 올린 파일은 그대로 돌려준다
- 오류 코드는 바뀌지 않는다

## 2026-12-12 인증 요청 주소별 한도 설정

- 접속 주소별 인증 코드 요청 한도(시간당 30회)와 익명 세션 발급 한도(시간당 120회)를 서버 설정으로 바꿀 수 있다. 기본값은 그대로다
- 한도를 넘은 응답은 전처럼 429 `RATE_LIMITED`와 `Retry-After`다. 응답 형식과 오류 코드는 바뀌지 않는다

## 2026-12-12 결제 웹훅 수신

기준 커밋은 `19c4233`다.

- `POST /v1/billing/webhooks/toss`를 추가했다. 토스페이먼츠가 서버로 보내는 웹훅이고 화면은 부르지 않는다. 설명은 `billing.md`의 토스 웹훅에 있다
- 카드사 앱 등에서 자동결제를 해지해 토스가 빌링키를 지우면 구독 중이어도 내 구독 조회의 `paymentMethod`가 null이다
- 오류 코드는 바뀌지 않는다

## 2026-12-12 이벤트 구독 연결 한도와 커서 슬라이드 확인

- 한 사용자는 프로젝트와 관계없이 이벤트 구독을 10개까지 연다. 넘는 구독은 `RATE_LIMITED`(429)와 `Retry-After`로 거절한다. 끝난 구독의 자리는 바로 다시 쓸 수 있다
- 로그아웃 등으로 로그인 세션이 끝나면 열려 있던 구독도 다음 조회에서 끝난다. 다시 구독하면 일반 인증 오류를 받는다
- 커서 위치의 `slideId`가 이 프로젝트의 현재 슬라이드가 아니면 `NOT_FOUND`(404)다. 보는 탭 알림과 같은 기준이다
- 스키마와 오류 코드는 바뀌지 않는다

## 2026-12-12 오류 응답 상태 코드와 누락 항목

- DB 교착과 잠금 대기 초과는 500 대신 503 `SERVICE_UNAVAILABLE`과 `Retry-After: 1`이다. 아무것도 저장하지 않았으니 같은 멱등키로 다시 보낸다
- `1e400`처럼 서버가 수로 다룰 수 없는 값은 500 대신 422 `VALIDATION_FAILED`다
- 슬라이드 AI 수정 요청의 세대 충돌은 `currentVersions.generation`, 수정 제안 적용 충돌은 막힌 요소의 `currentVersions`, 프로젝트 수정의 충돌은 `projectVersion`, 팀원 내보내기의 충돌은 `membershipVersion`, 내 정보 수정의 충돌은 `userVersion`을 함께 돌려준다
- 같은 종류의 변경 요청이 이미 기다릴 때의 `REQUEST_IN_PROGRESS`에 `Retry-After`가 붙는다
- 스키마와 오류 코드는 바뀌지 않는다

## 2026-12-12 첫 결제 승인과 구독 시작

기준 커밋은 `68c17a0`다.

- 카드 등록을 확인하면 서버가 빌링키 발급 뒤 첫 결제를 승인하고 구독을 시작한다. 결제는 승인까지 끝나야 `succeeded`이고 그때 `CheckoutStatus.subscription`에 내 구독 조회와 같은 값이 담긴다
- `checkoutEnabled`는 구독이 켜져 있으면 true다
- 내 구독 조회에 `nextChargeAt`과 `paymentMethod: { cardCompany, last4 }`를 더했다. free면 둘 다 null이다. 구독 중이면 `status`가 `active`이고 한도와 사용량 기간이 그 요금제와 구독 기간을 따른다
- 오류 코드 `BILLING_SUBSCRIPTION_EXISTS`(409, 구독 중 새 결제 시작)와 결제 실패 코드 `BILLING_PAYMENT_FAILED`를 추가했다
- 승인 응답을 받지 못하면 결제는 `processing`으로 남고 서버가 같은 주문 번호로 확인해 이어 간다. 화면은 계속 상태를 조회한다

## 2026-12-12 이스케이프된 인용 표시

- 출처 대조가 대괄호를 이스케이프한 `\[n\]`과 `\[n\](<URL>)`도 `[n]`과 같은 인용으로 읽는다. 이런 메모도 이제 대조를 거절하지 않는다
- 응답 형식과 오류 코드는 바뀌지 않는다

## 2026-12-12 근거 이미지 칸

- 근거 자료에 이미지 파일이 있는 내용 슬라이드는 글과 도형의 가로 폭을 줄여 오른쪽에 4:3 이미지 칸을 비운다. 이미지는 x 896, y 240, 320x240 칸 가운데에 비율을 지켜 놓인다
- 글이 길어 줄인 폭에 들어가지 않으면 원래 폭으로 만들고 전처럼 빈 자리를 찾는다. 자리가 없으면 이미지 없이 만든다
- 스키마와 오류 코드는 바뀌지 않는다

## 2026-12-12 발표 대본 키워드

기준 커밋은 `4196973`다.

- `POST /v1/presentations/{presentationId}/script-jobs`(본문 없음, 202 `Job`)와 `GET /v1/presentations/{presentationId}/script`(`PresentationScript`)를 추가했다. 설명은 `stage-3-generation.md`의 발표 대본 키워드에 있다
- 작업 유형은 `presentation_script`이고 대상은 발표 자료다. 진행 중인 대본 작업이 있으면 그 작업을 돌려준다. 새 작업은 사용자마다 한 시간에 10번까지다
- 슬라이드마다 키워드 3개에서 6개와 전환 멘트 한 줄을 만든다. 글이 없는 슬라이드는 빈 키워드와 null 전환 멘트다. 대본이 없거나 만든 뒤 글이 바뀐 슬라이드는 `stale: true`다. 실패하면 이전 대본이 남는다
- 플래그 `featureFlags.presentationScript`를 추가했다. 꺼져 있으면 생성은 `SERVICE_UNAVAILABLE`이고 조회는 된다
- 작업 실패 코드 `JOB_SCRIPT_PROVIDER_UNAVAILABLE`, `JOB_SCRIPT_INVALID_RESULT`, `JOB_SCRIPT_ACCESS_REVOKED`를 추가했다. 결과 참조는 `PresentationScriptResult`다

## 2026-12-12 출처 대조의 일부 확인 표시

기준 커밋은 `b659e6b`다.

- `MaterialVerificationResult`에 필수 값 `totalClaims`를 더한다. 본문의 인용 문장과 출처 쌍 전체 수이고 `claims` 길이보다 크면 나머지는 대조하지 않은 것이다. 대조는 본문 순서로 앞의 20개까지다
- `verdict`에 `inconclusive`를 더한다. 출처가 4000자를 넘으면 문장과 겹치는 구간만 골라 판정하고, 그 안에서 근거를 찾지 못한 문장은 `unsupported` 대신 `inconclusive`와 안내 `note`를 담는다
- 판정 프롬프트 버전이 `material-verification-v2`로 바뀐다. 오류 코드는 바뀌지 않는다

## 2026-12-12 슬라이드 AI 수정 요청 제한

- 같은 슬라이드에 진행 중인 AI 수정 작업이 있으면 새 요청은 `REQUEST_IN_PROGRESS`(409)와 `Retry-After`다. 다른 팀원의 요청도 같다
- 새 작업은 사용자마다 한 시간에 20번까지 만든다. 넘으면 `RATE_LIMITED`(429)와 `Retry-After`다
- 스키마와 오류 코드는 바뀌지 않는다

## 2026-12-12 슬라이드 이미지

기준 커밋은 `e9adb3a`다.

- 요소 추가가 `type: "image"`를 받는다. 이 프로젝트에 올린 PNG, JPEG, WebP 파일만 놓을 수 있고 올리기와 받기는 메모 이미지 주소를 쓴다
- 이미지 요소 `content`에 서버가 정한 `url`과 `materialId`가 담긴다. 직접 넣은 이미지의 `materialId`는 null이다. 쓰지 않던 `assetUrl`은 없앤다
- 발표 생성은 슬라이드 근거 자료가 이미지 파일이면 그 슬라이드의 빈 자리에 이미지 요소를 놓는다. 다른 요소와 겹치지 않는 자리가 없으면 놓지 않는다
- 이미지 받기는 지운 이미지 파일 자료의 원본이면 `MATERIAL_DELETED` 410이다. 지운 자료의 원본은 이미지 요소로 놓을 수 없어 `VALIDATION_FAILED`다. 메모 이미지와 조사 이미지는 그대로다

## 2026-12-12 결제 시작과 카드 등록

기준 커밋은 `d5204fa`다.

- `POST /v1/billing/checkouts`, `POST /v1/billing/checkouts/{checkoutId}/confirm`, `GET /v1/billing/checkouts/{checkoutId}`를 추가했다. 형식은 `billing.schema.json`의 `CheckoutStart`, `CheckoutStatus`이고 설명은 `billing.md`의 결제와 카드 등록에 있다
- 요금제 조회에 `termsVersion`이 추가됐다. 결제를 시작할 때 이 값과 `planVersion`을 함께 보낸다
- 오류 코드 `BILLING_CHECKOUT_IN_PROGRESS`, `BILLING_CHECKOUT_EXPIRED`(409)와 결제 실패 코드 `BILLING_CARD_DECLINED`, `BILLING_CARD_REGISTRATION_FAILED`, `BILLING_PROVIDER_UNAVAILABLE`을 추가했다
- 새 결제는 사용자마다 시간당 10번까지 연다. 넘으면 `RATE_LIMITED`(429)다
- 승인 전이라 결제는 `processing`에서 멈추고 `checkoutEnabled`는 계속 false다. 로컬 대역의 카드 등록 화면을 쓰면 `toss.authUrl`에 주소가 온다

## 2026-12-12 동시 요청의 사용량 한도 판정

- 같은 사용자가 동시에 보낸 요청도 남은 한도만큼만 만들어지고 나머지는 `USAGE_LIMIT_EXCEEDED`로 거절한다. 작업 등록, 프로젝트 생성, 업로드 준비에 모두 적용된다
- 스키마와 오류 코드는 바뀌지 않는다

## 2026-12-12 메모 이미지와 조사 웹 이미지

기준 커밋은 `9066469`다.

- 업로드 준비의 kind에 `image`가 추가된다. PNG, JPEG, GIF, WebP를 10MB까지 받고 `uploadTypes`에 image 항목이 생긴다
- `POST /v1/projects/{projectId}/images`로 이미지를 등록하고 `GET /v1/projects/{projectId}/images/{fileObjectId}`로 받는다. 메모 본문에는 `![설명](url)`로 넣는다
- 조사 결과 `MaterialResearchResult`에 `images`가 추가된다. 새 자료로 저장하면 이미지를 프로젝트 이미지로 복사해 출처 목록 앞에 넣는다

## 2026-12-12 조사 자료의 팀원 확인 표시와 출처 대조

기준 커밋은 `1aafca3`다.

- 자료 목록과 상세에 `verification`이 추가된다. 조사로 만든 메모만 `{ status, verifiedBy, verifiedAt }`이고 그 밖의 자료는 null이다. `verifiedBy`는 `createdBy`와 같은 `{ userId, name }`이다
- `PUT /v1/materials/{materialId}/verification`으로 현재 개정에 확인 표시를 붙이거나 뗀다. 본문이 바뀌면 `unverified`로 돌아간다
- `POST /v1/materials/{materialId}/verification-jobs`로 인용 문장과 출처를 대조한다. 결과는 `MaterialVerificationResult`이고 확인 표시를 바꾸지 않는다
- `featureFlags.materialVerification`과 작업 오류 코드 `JOB_VERIFICATION_PROVIDER_UNAVAILABLE`, `JOB_VERIFICATION_INVALID_RESULT`, `JOB_VERIFICATION_ACCESS_REVOKED`를 추가

## 2026-12-12 인증 요청의 접속 주소별 제한

- `GET /v1/auth/bootstrap`이 쿠키 없이 새 익명 세션을 만들 때 같은 접속 주소에서 시간당 120회를 넘으면 429 `RATE_LIMITED`와 `Retry-After`를 돌려준다. 쿠키가 있는 요청은 세지 않는다
- `POST /v1/auth/challenges`는 같은 접속 주소에서 시간당 30회, 같은 주소와 이메일 조합으로 5회, 이메일 하나에 15회까지다. 접속 주소를 구분할 수 없는 서버에서는 지금처럼 이메일 하나에 5회다. 넘으면 기존과 같은 429 `RATE_LIMITED`다
- 스키마와 오류 코드는 바뀌지 않는다

## 2026-12-12 요금제 사용량 한도 적용

기준 커밋은 `394786b`다.

- 구독이 켜져 있으면 작업 등록, 프로젝트 생성, 업로드 준비에서 한도를 확인한다. 넘으면 아무것도 만들지 않고 `USAGE_LIMIT_EXCEEDED`(403)다
- `ErrorResponse`의 error에 `metric`, `limit`, `used`, `resetsAt`, `planKey`가 추가됐다. 이 오류에서만 오고 프로젝트 수와 용량의 `resetsAt`은 null이다. 예제는 `error-usage-limit-exceeded.json`이다
- 같은 멱등키로 다시 보낸 요청은 다시 세지 않는다. 구독이 꺼져 있으면 지금처럼 한도를 적용하지 않는다
## 2026-12-12 네이버 이메일을 대표 이메일로 쓰지 않음

- 네이버로 새로 가입하면 대표 이메일 없이 계정이 만들어진다. `/v1/me`의 email은 null이고 연결 계정 목록에는 가려진 네이버 이메일이 그대로 보인다
- 이미 네이버 이메일이 대표 이메일인 계정은 대표 이메일만 비운다. 스키마와 오류 코드는 바뀌지 않는다
- 네이버 가입자와 같은 주소로 이메일, 구글, 카카오 가입을 해도 `IDENTITY_CONFLICT`가 나지 않고 서로 다른 계정이 된다

## 2026-12-12 요금제와 내 구독 조회

기준 커밋은 `983f82a`다.

- `GET /v1/billing/plans`와 `GET /v1/me/subscription`을 추가했다. 형식은 `billing.schema.json`의 `BillingPlans`, `Subscription`이고 설명은 `billing.md`에 있다
- 서버에서 구독을 켜면 `featureFlags.billing`이 true가 된다. 꺼져 있으면 두 요청은 `SERVICE_UNAVAILABLE`이다
- `limits`와 `usage`는 한도 이름을 키로 하는 객체이고 모르는 이름은 무시한다. 금액과 한도는 요금 검토에 따라 바뀌며 바뀌면 `planVersion`이 달라진다
- 오류 코드 `USAGE_LIMIT_EXCEEDED`(403)를 추가했다. 한도 적용은 다음 변경에서 연다

## 2026-12-12 AI 자료 조사 대화로 답변 저장

기준 커밋은 `f7bf33c`다.

- 이어 묻는 조사는 먼저 요청의 의도를 나눈다. 조사 결과 `MaterialResearchResult`에 선택 항목 `action`이 추가되고 값은 `research`, `save`, `rewrite`다. 없으면 `research`로 본다
- `save`는 앞선 답변을 새 메모 자료로 저장한 결과다. 저장한 자료는 research.appliedMaterialId로 확인하고 앞선 조사 작업에도 남는다. 이미 저장한 답변이면 그 자료를 돌려준다
- `rewrite`는 앞선 답변의 형태만 바꾼 결과다. 자료는 만들지 않고 apply나 저장 요청으로 저장한다
- 분류 요청이 실패하면 `JOB_RESEARCH_PROVIDER_UNAVAILABLE`, 분류 결과를 읽을 수 없으면 `JOB_RESEARCH_INVALID_RESULT`로 끝나고 저장하지 않는다
- 저장한 자료가 삭제됐으면 apply에 title을 보내거나 대화로 저장을 요청해 다시 저장할 수 있다. 빈 객체로 apply하면 `MATERIAL_DELETED`다

## 2026-12-08 AI 자료 조사 이어 묻기

기준 커밋은 `36320da`다.

- 조사 요청에 followUpJobId를 보내면 앞선 질문과 답변을 맥락으로 이어서 조사한다
- 작업의 research에 요청한 팀원 requester가 담긴다. 이어 묻기와 apply는 요청한 팀원만 할 수 있고 다른 팀원은 `FORBIDDEN`이다
- 이어 묻는 조사는 `targetType`이 `research_thread`이고 `targetId`가 대화의 첫 조사다. research에 threadId와 followUpJobId가 담긴다

## 2026-12-04 슬라이드 도형의 선형 그라디언트

기준 커밋은 `b20c86f`다.

- 도형의 선택 항목 `style.gradient`에 양 끝 색과 CSS 각도를 저장한다. 단색과 채우기 없음은 기존 형식을 사용한다
- 둥근 박스는 기존 사각형과 `cornerRadius`를 사용한다. 반경과 그라디언트를 함께 저장할 수 있다

## 2026-12-04 스택 도식을 지원하는 발표 생성 버전

기준 커밋은 `ca58837`이다.

- 새 발표 생성 작업의 `promptVersion`은 `presentation-v8`이다. 출처로 확인한 스택 연산은 단계별 원소와 맨 위 값을 편집 가능한 도형과 글자로 표시한다
- `presentation-v7`로 이미 등록된 작업은 등록 당시의 요청 형식으로 실행한다. 대기 중인 작업을 다시 요청할 필요가 없다

## 2026-12-04 발표 생성 근거와 구성 상세 설명

- 구성과 발표 생성 작업은 선택한 자료의 원문과 노트를 함께 사용하고 `noteVersion`을 고정한다. 노트가 없으면 0이다
- 고정 입력 버전은 `outline-v2`, `presentation-v7`이다. 이전 버전으로 대기하던 작업은 최신 근거로 다시 요청한다

## 2026-12-04 슬라이드별 열람 상태

- 슬라이드 탭에서 현재 페이지의 `slideId`를 보내면 다른 팀원의 `viewers.updated` 목록에 표시한다. 페이지를 지정하지 않는 기존 요청도 지원한다

## 2026-12-02 AI 자료 조사로 저장한 자료 구분

- `MaterialSummary`와 `Material`에 `createdFrom`을 추가했다. `direct`는 직접 추가한 자료, `research`는 AI 자료 조사 결과를 저장한 메모다. 기존 자료는 모두 `direct`다
- `MemoMaterialRequest`에 선택 항목 `createdFrom`을 추가했다. 생략하면 `direct`이고 다른 값은 `VALIDATION_FAILED`다
- 자료 목록의 `kind` 필터에 `research`를 받고 `counts.research`를 추가했다. `memo` 필터와 개수에서는 `research` 자료가 빠진다

## 2026-11-28 링크 자료의 AI 분석 정리 요청 거절

- 링크 자료의 `POST /v1/materials/{materialId}/summary-jobs`는 `MATERIAL_STATE_CONFLICT`로 거절한다. 대기 중이던 링크 자료의 분석 정리 작업은 제공자를 부르지 않고 `JOB_INPUT_STALE`로 끝난다
- 기존 링크 자료의 `currentRevision.analysis`와 `summary`는 지우지 않는다

## 2026-11-28 본문을 읽지 못한 링크 구분

- 작업의 `error.code`로만 전달하는 `LINK_NO_CONTENT`를 추가했다. 링크 문서가 로그인 화면이거나 본문이 거의 비어 있으면 링크 수집 작업이 이 코드로 끝나고 자료는 failed가 된다. 내부 재시도는 하지 않고 발표 구성의 근거에서 빠진다
- 본문이 완전히 빈 HTML도 이전의 `LINK_UNSUPPORTED_CONTENT` 대신 `LINK_NO_CONTENT`로 끝난다. `LINK_UNSUPPORTED_CONTENT`는 글이 아닌 형식에만 쓴다
- 판별 기준과 한계는 `stage-2.md`의 링크와 마크다운 자료 절에 있다

## 2026-11-28 스튜디오 템플릿 그래프 장 추가

- 발표 생성의 추천 배치와 슬라이드 `layoutId`에 `chart`를 추가했다. 같은 단위의 수치 2개에서 5개를 스튜디오 템플릿의 그래프 장으로 그리고, 그릴 수 없으면 카드나 목록으로 바꾼다
- 스튜디오 템플릿의 미리보기는 비교 다음에 그래프 장이 들어가 9장이다
- 발표 생성 고정 입력의 `promptVersion`을 `presentation-v6`으로 바꿨다. 이전 값으로 등록된 작업은 실행할 때 `JOB_INPUT_STALE`로 끝난다

## 2026-11-27 메모 편집 커서 공유 추가

- 메모 커서 상태 `POST /v1/materials/{materialId}/memo-awareness` 경로와 `MemoAwarenessRequest`, `MemoAwareness` 형식을 추가
- 커서 상태는 저장하지 않고 같은 프로젝트의 구독에 `memo.awareness`로 SSE `id` 없이 바로 넘긴다. 처음 보는 팀원의 상태를 받으면 자기 상태를 한 번 다시 보내 새로 들어온 팀원도 커서를 보게 한다

## 2026-11-27 메모 공유 편집 추가

- 메모 조각 목록 `GET /v1/materials/{materialId}/memo-updates`, 추가 `POST`, 압축 `POST .../compaction` 경로와 `MemoUpdateRequest`, `MemoUpdateCreated`, `MemoUpdateList`, `MemoCompactRequest`, `MemoUpdated` 형식을 추가
- 조각은 편집기가 만든 공유 문서 변경이고 서버는 합치지 않고 순번대로 쌓는다. 처음 조각을 `initial`로 보냈는데 이미 조각이 있으면 `MATERIAL_STATE_CONFLICT`다
- 이벤트 구독은 같은 프로젝트의 새 조각을 `memo.updated`로 SSE `id` 없이 보낸다. 놓친 조각은 순번으로 목록에서 다시 읽는다
- 메모 본문은 지금처럼 자료 수정 경로로 개정을 남긴다

## 2026-11-26 프로젝트 탭 접속 현황 추가

- 보는 탭 경로 `PUT /v1/projects/{projectId}/viewing`과 `ViewingRequest`, `ProjectTab`, `ViewersUpdated` 형식을 추가. 창마다 다른 `viewId`를 실으면 떠남은 그 창만 지우고 같은 사람의 다른 창은 남으며, 창마다 늘리는 `seq`를 실으면 늦게 도착한 이전 알림은 버린다
- 이벤트 구독은 나를 뺀 팀원의 탭 목록이 바뀔 때 `viewers.updated`를 SSE `id` 없이 보낸다. 이벤트 순번과 재연결 커서에는 영향이 없다

## 2026-11-26 AI 자료 조사 추가

- 조사 작업 등록 `POST /v1/projects/{projectId}/research-jobs`와 `MaterialResearchJobRequest`, `MaterialResearchResult` 형식을 추가
- 작업 종류는 `material_research`, 대상은 `project`다. 결과는 작업의 `resultRef`에 담기고 자료로 저장하지 않는다
- `featureFlags.materialResearch`를 추가
- 작업 실패 코드 `JOB_RESEARCH_PROVIDER_UNAVAILABLE`, `JOB_RESEARCH_INVALID_RESULT`, `JOB_RESEARCH_ACCESS_REVOKED`를 추가

## 2026-11-26 발표 생성 문구 규칙 보완

- 발표 생성 고정 입력의 `promptVersion`을 `presentation-v5`로 바꿨다. 이전 값으로 등록된 작업은 실행할 때 `JOB_INPUT_STALE`로 끝난다
- 생성한 글에서 이모지와 장식 기호를 지우고 공백을 정리한 뒤 길이를 검사한다

## 2026-11-26 기존 구성에 새 자료 반영

- `OutlineJobRequest`와 `OutlineJobInput`에 선택 값 `mode`(`replace`, `extend`)를 추가했다. 값이 없으면 지금처럼 구성 전체를 바꾼다
- `extend`는 기존 항목을 그대로 두고 새 항목과 근거만 더한다. 저장된 구성이 없으면 422다

## 2026-11-26 자료 AI 요약을 분석 정리로 확장

- 자료 상세의 `currentRevision`에 `analysis`를 추가했다. 개요 `overview`, 주요 논점과 근거 `keyPoints`, 발표 포인트 `presentationPoints`를 담고 분석 전에는 null이다
- `summary`에는 분석의 개요를 함께 넣는다. 이전에 만든 요약만 있고 `analysis`가 null인 개정은 분석을 다시 요청할 수 있다
- 요약 작업의 고정 입력 `promptVersion`을 `material-analysis-v1`로 바꿨다. 이전 값으로 등록된 작업은 실행할 때 `JOB_INPUT_STALE`로 끝난다

## 2026-11-26 발표 생성 결과 검증 실패의 재시도

- `JOB_PRESENTATION_INVALID_RESULT`의 `retryable`을 true로 바꿨다. 결과가 맞지 않으면 남은 시도 횟수 안에서 다시 생성하고, 시도를 다 쓴 뒤에도 사용자가 다시 요청할 수 있다
- 핵심 문장과 수치가 길이를 넘으면 작업을 실패시키지 않고 빈 값으로 둔다

## 2026-11-26 구성 항목마다 여러 장의 본문 생성

- 발표 생성 고정 입력의 `promptVersion`을 `presentation-v4`로 바꿨다. 이전 값으로 등록된 작업은 실행할 때 `JOB_INPUT_STALE`로 끝난다
- 생성한 발표의 본문 슬라이드 수가 구성 항목 수보다 많을 수 있다. 한 항목의 본문이 여러 장이면 같은 항목 번호와 출처를 쓰고, 목차는 구성 항목 수만큼 나온다

## 2026-11-25 템플릿 미리보기 슬라이드 조회 추가

- `GET /v1/templates/{templateId}/preview` 경로와 `TemplatePreview`, `TemplatePreviewSlide`, `TemplatePreviewElement` 형식을 추가
- 예시 발표를 발표 생성과 같은 배치와 테마 규칙으로 그린다. 요소에는 식별자와 버전이 없다

## 2026-11-24 발표 디자인 여덟 가지의 본문 배치

- 발표 생성 고정 입력의 `promptVersion`을 `presentation-v3`로 바꿨다. 이전 값으로 등록된 작업은 실행할 때 `JOB_INPUT_STALE`로 끝난다
- 텍스트 요소의 `fontFamily`에 `Gmarket Sans TTF`가 올 수 있다. 화면은 이 이름으로 등록한 글꼴로 그린다

## 2026-11-24 생성 발표 자료의 배치 개선

- 발표 생성 고정 입력의 `promptVersion`을 `presentation-v2`로 바꿨다. 이전 값으로 등록된 작업은 실행할 때 `JOB_INPUT_STALE`로 끝난다
- 생성한 슬라이드에 목차와 본문 배치별 `layoutId`(`agenda`, `cards`, `list`, `process`, `compare`, `statement`)가 생겼다. 제목 텍스트에는 줄바꿈 문자가 들어갈 수 있다

## 2026-11-24 문장 요청으로 슬라이드 글을 고치는 AI 수정 추가

- 수정 작업 등록 `POST /v1/slides/{slideId}/ai-revision-jobs`와 적용 `POST /v1/ai-proposals/{proposalId}/apply` 경로, `SlideRevisionRequest`, `SlideRevisionResult`, `SlideRevisionApplied` 형식을 추가
- 작업 종류는 `slide_revision`, 대상은 `slide`다. 제안은 작업의 `resultRef`에 담기고 제안 식별자는 작업 식별자다
- 적용은 대상마다 요소 수정과 같은 `element.updated` 이벤트와 변경 이력을 남긴다
- `featureFlags.aiRevision`이 발표 생성 제공자 설정을 따른다
- 작업 실패 코드 `JOB_REVISION_PROVIDER_UNAVAILABLE`, `JOB_REVISION_INVALID_RESULT`, `JOB_REVISION_NO_CHANGE`, `JOB_REVISION_ACCESS_REVOKED`를 추가

## 2026-11-23 편집 화면 커서 위치 공유 추가

- 커서 위치 경로 `POST /v1/projects/{projectId}/presence`와 `PresenceUpdateRequest`, `PresenceUpdated` 형식을 추가
- 이벤트 구독은 나를 뺀 팀원의 커서 목록이 바뀔 때 `presence.updated`를 SSE `id` 없이 보낸다. 이벤트 순번과 재연결 커서에는 영향이 없다

## 2026-11-23 AI 작업과 디자인 변경 승인 요청 추가

- 승인 요청 만들기, 목록, 승인, 거절, 취소 경로와 `ChangeRequest`, `ChangeRequestList`, `ChangeRequestCreate` 형식, 오류 코드 `REQUEST_NOT_PENDING`을 추가
- 요청과 처리 결과를 `request.created`, `request.updated` 이벤트로 보낸다

## 2026-11-23 자료 댓글 추가

- 자료 댓글 목록, 작성, 삭제 경로와 `MaterialComment`, `MaterialCommentList`, `MaterialCommentRequest`, `MaterialCommentDeleted` 형식을 추가
- 댓글 작성과 삭제는 `material.comment.created`, `material.comment.deleted` 이벤트를 보낸다. 받은 화면은 댓글 목록을 다시 읽는다

## 2026-11-23 팀원을 내보내면 초대 링크 무효화

- 소유자가 팀원을 내보내면 활성 초대 링크를 무효로 한다. 다음 초대 조회는 새 링크를 돌려주고, 내보낸 사람은 새 링크로 다시 참여할 수 있다. 스키마와 예제는 바뀌지 않았다

## 2026-11-22 첫 발표 자료 생성 작업 추가

- 발표 자료 생성 작업 등록과 고정 입력, 결과 참조 형식, `featureFlags.presentationGeneration`을 추가
- 작업 실패 코드 `JOB_PRESENTATION_PROVIDER_UNAVAILABLE`, `JOB_PRESENTATION_INVALID_RESULT`, `JOB_PRESENTATION_ACCESS_REVOKED`를 추가
- 성공하면 `presentation.replaced` 이벤트를 보낸다. 받은 화면은 동기화 스냅샷을 다시 읽는다
- 직접 입력에서 고른 프로젝트 글꼴은 텍스트 `fontFamily`에 `ProjectFont-{fontAssetId}`로 적는다

## 2026-11-21 슬라이드와 요소의 추가, 삭제, 순서 변경 추가

- `SlideCreateRequest`, `SlideDeleteRequest`, `SlideOrderRequest`, `ElementCreateRequest`, `ElementDeleteRequest`와 예제를 추가
- `DocumentChange`에 바뀐 뒤의 전체 슬라이드 순서 `slideIds`를 추가. 순서만 바꾼 응답과 이벤트는 `resource`와 `tombstone` 없이 `slideIds`만 싣는다. `resource`와 `tombstone`을 함께 싣는 것은 여전히 받지 않는다
- 요소 추가는 `element.updated`로 전달하고 새 슬라이드와 새 요소의 식별자는 클라이언트가 만든다

## 2026-11-20 편집 경로의 HTTP 공개

- 요소 수정, 동기화 스냅샷, 이벤트 구독을 HTTP 경로로 열었다. 스키마와 예제는 바뀌지 않았다
- 동기화 스냅샷은 `scope=editor`만 받고 그 밖의 값은 `VALIDATION_FAILED`로 거절한다
- 이벤트 구독은 `Last-Event-ID`가 없으면 연결한 뒤의 이벤트만 보낸다
- 세 경로 모두 참여한 적 없는 사용자는 `NOT_FOUND`, 나갔거나 제거된 팀원은 `ACCESS_DENIED`다
- 요소 수정은 요소 종류에 맞지 않는 내용과 스타일을 `VALIDATION_FAILED`로 거절한다. 이미지의 `fileObjectId`는 아직 바꿀 수 없다

## 2026-11-20 자료의 AI 요약 요청 추가

- 원문 개정별 요약 요청과 작업 조회, `featureFlags.materialSummary`를 추가
- 자료 상세의 요약 작업은 `summaryJob`에 표시하며 기존 `job`은 PDF와 링크 원문 분석을 계속 나타낸다

## 2026-11-20 발표 구성 생성 작업과 입력 고정

- 구성 생성 작업 등록과 고정 입력, 후속 PPT 생성 입력 형식을 추가

## 2026-11-20 발표 템플릿과 디자인 설정 추가

- 템플릿 공개 개정과 디자인 조회 및 버전 비교 저장 형식을 추가

## 2026-11-20 발표 항목 근거 교체 추가

- 한 항목의 근거 집합만 교체하는 요청과 원문 개정 조회 계약을 추가

## 2026-11-20 발표 구성 조회 및 저장 추가

- `stage-3.schema.json`에 발표 구성 조회와 전체 교체 저장의 형식 및 예제를 추가
- 공통 `currentVersions.outlineVersion`과 자료 개정 참조 형식을 재사용
- [발표 구성 계약](stage-3.md)에 버전, 항목 순서, 근거 고정, 권한과 멱등 재시도 기준을 수록

## 2026-11-19 자료와 작업 처리 계약 추가

자료 기능 구현에 앞서 정리한 계약이다. 경로별 구현 상태는 `README.md`의 표를 본다.
프론트엔드가 검토 중인 계약을 가져오면 실제로 복사한 기능 브랜치 커밋을 기록한다.

스키마

- `stage-2.schema.json` 추가. 자료 목록과 상세, 개정, 출처, 업로드 준비, 자료 등록과 수정, 삭제, 원문 형식이다
- 원문 형식은 유형에 맞는 항목만 값을 갖도록 검사한다. 파일 자료는 `file`, 마크다운 자료는 `markdown`, 링크 자료는 `link`다
- 자료 형식은 ready일 때 현재 개정을 필수로 검사한다. 파일 자료는 파일 출처와 작업, 링크 자료는 주소와 작업을 갖고 마크다운 자료는 작업이 없다
- 등록 응답의 최상위 `job`도 자료 유형에 맞게 검사한다. 마크다운 자료는 null, 파일과 링크 자료는 작업 객체다
- 마크다운 자료는 목록과 상세에서 항상 ready다. 쪽수는 파일 자료의 현재 개정이 있을 때만 있고 출처 항목은 유형에 맞는 것만 값이 있다
- `MaterialNote`에 필수 항목 `updatedByName` 추가. 본문은 20000자까지다
- `CurrentVersions`에 `noteVersion` 추가

오류 코드

- 추가: `MATERIAL_DELETED` 410, `MATERIAL_STATE_CONFLICT` 409, `UPLOAD_TYPE_NOT_ALLOWED` 415, `UPLOAD_TOO_LARGE` 413, `UPLOAD_EXPIRED` 410, `UPLOAD_INCOMPLETE` 409, `UPLOAD_REJECTED` 422, `UPLOAD_ALREADY_USED` 409, `INVALID_URL` 422, `FILE_URL_EXPIRED` 403
- 작업의 `error.code`로만 전달하는 코드 추가: `ANALYSIS_FAILED`, `MATERIAL_UNREADABLE`, `LINK_FETCH_FAILED`, `LINK_BLOCKED`, `LINK_UNSUPPORTED_CONTENT`, `LINK_TOO_LARGE`, `JOB_ATTEMPTS_EXHAUSTED`, `JOB_TARGET_GONE`

예제

- 자료, 목록, 업로드, 등록과 수정 요청, 삭제 응답, 원문, 자료 분석 작업, 새 오류 예제 추가
- 기능 지원 정보 예제의 `configVersion`을 `stage-2`로, `uploadTypes`를 PDF 20MB로 바꿨다

문서

- `stage-2.md` 추가. 경로, 권한, 자료와 작업의 상태 전이, 이벤트, 외부 설정이 없어 남은 항목을 적었다
- 작업 종류 이름을 `material_analysis`로 정했다

프론트엔드가 확인할 것

- 팀 메모 응답에 `updatedByName`이 늘었다. 형식 검사에 추가한다
- 자료 등록, 링크와 마크다운 자료 등록, 분석 다시 시도는 `Idempotency-Key`가 필수다
- 파일 전송 요청에는 `uploadHeaders`만 싣는다. CSRF 헤더를 싣지 않는다
- 원문 주소는 저장하지 않고 만료되면 원문 조회를 다시 요청한다
- 요약 모델이 연결되지 않아 `summary`는 null로 온다. null이면 요약 영역을 숨긴다
- 작업과 자료의 상태 변화는 이벤트 구독이 열리기 전까지 다시 조회해 확인한다

## 2026-11-18 인증과 프로젝트 계약 추가

인증과 프로젝트 기능 PR에서 검토 중인 계약이다. 아직 main에 머지되지 않았다.
프론트엔드가 검토 중인 계약을 가져오면 실제로 복사한 기능 브랜치 커밋을 기록한다.

- 인증, 사용자, 가입 동의와 계정 삭제 요청 및 응답 형식 추가
- 제공자별 로그인과 재인증 지원 상태, 검증된 계정 이메일 재인증 가능 여부 추가
- 프로젝트 생성과 목록, 설정과 삭제, 팀원 목록과 제거, 소유권 이전, 초대 발급과 수락 형식 추가
- 프로젝트와 팀원은 커서 기반 페이지를 반환하며 마지막 페이지의 nextCursor는 null
- 프로젝트 생성과 팀원 제거는 멱등키로 결과를 재사용
- 소유자만 관리 작업을 수행하고 제거된 팀원은 회전 전 초대를 다시 사용할 수 없음
- 초대는 7일 동안 유효하며 회전 또는 프로젝트 삭제 시 기존 링크 무효화
- 계약 예제와 오류 코드 목록 추가

## 2026-11-18 공통 계약 기준 정리

main의 `1784978`이다.

스키마

- 문서 버전을 올리는 이벤트는 `presentationVersion`과 `generation`이 필수다. 요소 수정과 삭제, 슬라이드 추가와 삭제, 순서 변경, 전체 교체 이벤트가 해당한다
- 변경 묶음 이벤트는 `resourceId`가 필수이고 `payload`가 `ChangeGroupPayload` 형식이다
- `ChangeGroupPayload` 정의 추가

예제

- 추가: `error-bad-request.json`, `error-internal-error.json`
- 거절 예제 추가: `invalid/event-element-updated-without-version.json`, `invalid/event-change-created-without-state.json`

문서

- 합의가 필요한 항목이라는 한 목록을 기준으로 정한 기술 선택, 사용자 결정이 필요한 항목, 이후 단계에서 정할 항목으로 나눴다
- 요청 헤더 `X-CSRF-Token`을 기준으로 적었다
- 이벤트 식별자는 같은지만 비교하고, 빠진 변경은 `presentationVersion`이 2 이상 건너뛰는 것으로 알아챈다고 적었다
- 다시 연결할 때의 순서를 상황별로 적었다
- 편집 묶음을 누가 닫는지 경우별로 적었다. 시간 기준은 서버가 판단한다
- 버전 충돌 때 최신 내용은 이벤트나 동기화 스냅샷에서 얻는다고 적었다
- 형식을 정한 경로마다 구현 상태와 HTTP 경로를 여는 단계를 적었다

프론트엔드가 확인할 것

- `X-CSRF-Token`을 미확정 표시에서 기준으로 바꾼다
- 이벤트 형식에 필수 항목이 늘었다. 프론트엔드의 이벤트 형식과 모킹 서버가 문서 변경 이벤트에 `presentationVersion`과 `generation`을, 변경 묶음 이벤트에 `resourceId`를 싣는지 확인한다
- 시간 때문에 보내는 닫는 요청은 없어도 된다. 보낼 때 `EDIT_GROUP_CLOSED`가 오면 이미 닫힌 것으로 본다
- 계약 기록의 아직 합의되지 않은 항목 표를 이 문서의 세 구분에 맞춰 정리한다
- 한글 줄바꿈은 정해지지 않았다. 편집 화면은 글자 단위, PDF와 PowerPoint는 낱말 단위다

## 2026-11-18 요청 오류 공통 응답 처리

main의 `8589613`이다.

- 오류 코드 추가: `BAD_REQUEST` 400, `METHOD_NOT_ALLOWED` 405, `NOT_ACCEPTABLE` 406, `UNSUPPORTED_MEDIA_TYPE` 415
- 프레임워크가 거절한 요청도 `ErrorResponse` 형식으로 온다. HTTP 상태는 원래대로다
- `error-codes.json`의 `decided` 항목을 `basis`로 바꿨다. 값은 설계 또는 기술 선택이다

프론트엔드가 확인할 것

- 오류 본문을 읽지 못해 전송 오류로 처리하던 400, 405, 415 응답이 이제 공통 오류로 읽힌다
- `error-codes.json`의 `decided`를 읽는 코드가 있으면 `basis`로 바꾼다

## 2026-11-18 요청 식별자와 공통 오류 응답

main의 `fde772b`다.

- 응답 헤더 `X-Request-Id` 추가. 오류 본문의 `requestId`와 같은 값이다
- 오류 코드 추가: `INTERNAL_ERROR` 500

## 2026-11-18 PPTX와 PDF 출력 실험

main의 `99b547b`다.

- 문서에 한글 줄바꿈 항목을 더했다. 스키마와 예제는 바뀌지 않았다

## 2026-11-18 변경 이력 묶음과 이벤트 복구 검증

프론트엔드가 처음 복사한 지점이다. main의 `fb919ee`다.

## 인증과 계정 HTTP 경로 추가

- 세션 초기 정보와 기능 지원 정보를 실제 HTTP로 제공한다
- 기능 지원 정보의 필수 필드 authProviders에 제공자별 로그인과 재인증 지원 상태를 포함한다
- stage-1.schema.json에 사용자, 이메일 인증, 가입 동의, 재인증과 탈퇴 요청 응답을 추가했다
- bootstrap의 displayName과 사용자 상세의 name은 각각 기존 형식을 유지한다
- 세션 교체 뒤 bootstrap을 다시 읽어 CSRF 토큰을 갱신한다
- 운영 메일, 소셜 제공자, 약관 설정은 비어 있으면 해당 기능을 닫는다
