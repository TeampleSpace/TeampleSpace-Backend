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
- 한도를 넘는 요청은 `USAGE_LIMIT_EXCEEDED`(403)로 거절하고 작업, 프로젝트, 업로드를 만들지 않는다. 오류 상세에 `metric`, `limit`, `used`, `resetsAt`을 담고 프로젝트 수와 용량의 `resetsAt`은 null이다. 이 오류는 한도 적용을 여는 변경부터 온다
