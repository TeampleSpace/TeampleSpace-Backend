# 구독과 사용량 계약

개인 월 구독의 요금제, 내 구독과 사용량 조회다. 결제 대행사는 토스페이먼츠 정기 결제이고 지금은 결제를 열지 않았다.

| 요청 | 성공 응답 |
| --- | --- |
| GET /v1/billing/plans | 200 [BillingPlans](examples/billing-plans.json) |
| GET /v1/me/subscription | 200 [Subscription](examples/subscription.json) |

- 로그인한 사용자만 요청할 수 있고 그 밖에는 `UNAUTHENTICATED`다
- 서버 설정에서 구독이 켜져 있고 토스페이먼츠 키 두 개가 모두 있을 때만 `featureFlags.billing`이 true다. false면 두 요청은 `SERVICE_UNAVAILABLE`이고 사용량 한도를 적용하지 않는다
- `testMode`는 토스페이먼츠 테스트 키를 쓰는지 알린다. 테스트 결제는 실제로 청구되지 않는다
- 금액은 원 단위 정수 `amountMinor`만 쓰고 클라이언트에서 계산하지 않는다. `checkoutEnabled`는 결제를 열기 전까지 false다
- 요금제의 금액과 한도는 요금 검토에 따라 바뀔 수 있다. 바뀌면 `planVersion`이 달라진다
- `limits`와 `usage`는 한도 이름을 키로 하는 객체다. 한도 값이 null이면 무제한이고 클라이언트는 모르는 이름을 무시한다. 지금 한도 이름은 아래와 같다

| 한도 이름 | 세는 것 |
| --- | --- |
| `presentationGeneration` | 기간 안에 내가 요청한 발표 자료 생성 작업 |
| `materialAi` | 기간 안에 내가 요청한 자료 요약과 자료 조사 작업. 이어 묻는 조사도 한 번씩 센다 |
| `ownedProjects` | 지금 소유한 활성 프로젝트 |
| `uploadBytes` | 내가 올린 파일의 바이트 합. 전송 중인 업로드와 메모 이미지를 넣고 삭제한 자료와 삭제한 프로젝트의 파일은 뺀다. 조사 결과를 저장하며 서버가 복사한 웹 이미지는 세지 않는다 |

- 작업은 대기, 실행 중, 성공만 세고 실패와 취소는 세지 않는다. 목차 생성과 슬라이드 AI 수정은 세지 않는다
- 지금은 모든 사용자가 free이고 `status`도 `free`다. 기간은 한국 시간 달력 월이다. `currentPeriod.start`는 이번 달 1일 0시, `end`는 다음 달 1일 0시이고 UTC로 적는다. 남은 횟수는 이월하지 않는다
- 한도는 작업 등록, 프로젝트 생성, 업로드 준비에서 확인한다. 넘는 요청은 `USAGE_LIMIT_EXCEEDED`(403)로 거절하고 작업, 프로젝트, 업로드를 만들지 않는다
- 오류의 error에 `metric`, `limit`, `used`, `resetsAt`, `planKey`를 담는다. `used`는 이번 요청 전까지의 양이고 `planKey`는 지금 요금제다. 프로젝트 수와 용량의 `resetsAt`은 null이다. 예제는 [error-usage-limit-exceeded.json](examples/error-usage-limit-exceeded.json)이다
- 업로드 준비는 올릴 파일 크기를 더해 용량 한도를 넘는지 본다. 이전받거나 요금제가 바뀌어 한도를 넘은 프로젝트는 잠그지 않고 새로 만들 때만 막는다
- 같은 멱등키로 다시 보낸 요청은 저장된 응답을 돌려주고 다시 세지 않는다. 같은 사용자가 동시에 보낸 요청도 남은 한도만큼만 만들어지고 나머지는 `USAGE_LIMIT_EXCEEDED`로 거절한다
