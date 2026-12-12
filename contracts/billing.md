# 구독과 사용량 계약

개인 월 구독의 요금제, 결제와 구독 시작, 해지와 요금제 변경, 환불, 결제 수단 변경, 내 구독과 사용량 조회다. 결제 대행사는 토스페이먼츠 정기 결제다.

| 요청 | 성공 응답 |
| --- | --- |
| GET /v1/billing/plans | 200 [BillingPlans](examples/billing-plans.json) |
| GET /v1/me/subscription | 200 [Subscription](examples/subscription.json) |
| POST /v1/billing/checkouts | 201 [CheckoutStart](examples/checkout-start.json), 같은 결제를 돌려주면 200 |
| POST /v1/billing/checkouts/{checkoutId}/confirm | 202 [CheckoutStatus](examples/checkout-status.json), 이미 처리 중이거나 끝났으면 200 |
| GET /v1/billing/checkouts/{checkoutId} | 200 [CheckoutStatus](examples/checkout-status.json), 성공하면 [예제](examples/checkout-succeeded.json) |
| POST /v1/me/subscription/cancel | 200 [SubscriptionReply](examples/subscription-cancel-scheduled.json) |
| POST /v1/me/subscription/resume | 200 SubscriptionReply |
| POST /v1/me/subscription/downgrade | 200 [SubscriptionReply](examples/subscription-downgrade-scheduled.json) |
| DELETE /v1/me/subscription/downgrade | 200 SubscriptionReply |
| GET /v1/billing/upgrade-quote?planKey= | 200 [UpgradeQuote](examples/upgrade-quote.json) |
| POST /v1/me/subscription/refund | 202 [SubscriptionReply](examples/subscription-refund-processing.json) |
| GET /v1/billing/transactions?cursor=&limit= | 200 [BillingTransactionList](examples/billing-transactions.json) |

- 로그인한 사용자만 요청할 수 있고 그 밖에는 `UNAUTHENTICATED`다
- 서버 설정에서 구독이 켜져 있고 토스페이먼츠 키 두 개가 모두 있을 때만 `featureFlags.billing`이 true다. false면 두 요청은 `SERVICE_UNAVAILABLE`이고 사용량 한도를 적용하지 않는다
- `testMode`는 토스페이먼츠 테스트 키를 쓰는지 알린다. 테스트 결제는 실제로 청구되지 않는다
- 금액은 원 단위 정수 `amountMinor`만 쓰고 클라이언트에서 계산하지 않는다. `checkoutEnabled`는 구독이 켜져 있으면 true다
- 요금제의 금액과 한도는 요금 검토에 따라 바뀔 수 있다. 바뀌면 `planVersion`이 달라진다
- `limits`와 `usage`는 한도 이름을 키로 하는 객체다. 한도 값이 null이면 무제한이고 클라이언트는 모르는 이름을 무시한다. 지금 한도 이름은 아래와 같다

| 한도 이름 | 세는 것 |
| --- | --- |
| `presentationGeneration` | 기간 안에 내가 요청한 발표 자료 생성 작업 |
| `materialAi` | 기간 안에 내가 요청한 자료 요약과 자료 조사 작업. 이어 묻는 조사도 한 번씩 센다 |
| `ownedProjects` | 지금 소유한 활성 프로젝트 |
| `uploadBytes` | 내가 올린 파일의 바이트 합. 전송 중인 업로드와 메모 이미지를 넣고 삭제한 자료와 삭제한 프로젝트의 파일은 뺀다. 조사 결과를 저장하며 서버가 복사한 웹 이미지는 세지 않는다 |

- 작업은 대기, 실행 중, 성공만 세고 실패와 취소는 세지 않는다. 목차 생성과 슬라이드 AI 수정은 한도에서 세지 않고 환불 판정에서만 사용으로 본다
- 구독이 없으면 `planKey`와 `status`가 `free`이고 기간은 한국 시간 달력 월이다. `currentPeriod.start`는 이번 달 1일 0시, `end`는 다음 달 1일 0시이고 UTC로 적는다. 남은 횟수는 이월하지 않는다
- 구독 중이면 `planKey`가 구독한 요금제, `status`가 `active`이고 한도도 그 요금제 값이다. `currentPeriod`는 구독 기간이고 사용량도 그 기간으로 센다. 구독 기간은 승인을 확인한 시각부터 한국 시간으로 한 달이고 다음 달에 같은 날이 없으면 그 달 말일에 끝난다
- `nextChargeAt`은 다음 정기 결제 시각이고 free면 null이다. past_due면 다음 재시도 시각이다. `paymentMethod`는 `{ cardCompany, last4 }`이고 free면 null이다. 카드사 앱 등에서 자동결제를 해지해 토스가 빌링키를 지우면 구독 중이어도 null이다 `last4`는 카드사가 가린 자리를 `*`로 담을 수 있다
- 한도는 작업 등록, 프로젝트 생성, 업로드 준비에서 확인한다. 넘는 요청은 `USAGE_LIMIT_EXCEEDED`(403)로 거절하고 작업, 프로젝트, 업로드를 만들지 않는다
- 오류의 error에 `metric`, `limit`, `used`, `resetsAt`, `planKey`를 담는다. `used`는 이번 요청 전까지의 양이고 `planKey`는 지금 요금제다. 프로젝트 수와 용량의 `resetsAt`은 null이다. 예제는 [error-usage-limit-exceeded.json](examples/error-usage-limit-exceeded.json)이다
- 업로드 준비는 올릴 파일 크기를 더해 용량 한도를 넘는지 본다. 이전받거나 요금제가 바뀌어 한도를 넘은 프로젝트는 잠그지 않고 새로 만들 때만 막는다
- 같은 멱등키로 다시 보낸 요청은 저장된 응답을 돌려주고 다시 세지 않는다. 같은 사용자가 동시에 보낸 요청도 남은 한도만큼만 만들어지고 나머지는 `USAGE_LIMIT_EXCEEDED`로 거절한다

## 결제와 카드 등록

결제는 checkout 하나로 다룬다. `kind`가 `subscribe`인 구독 시작, `upgrade`인 상위 요금제 변경, `card_change`인 결제 수단 변경을 받는다. 상위 변경은 아래 해지와 요금제 변경에, 결제 수단 변경은 아래 결제 수단 변경에 적는다. 구독 시작은 카드를 등록하면 서버가 빌링키를 저장하고 첫 결제를 승인한 뒤 구독을 시작한다.

- 결제 시작 본문은 `{ kind, planKey, planVersion, termsVersion, termsAccepted }`이고 `Idempotency-Key`가 필요하다. 금액, 요금제, 약관 버전은 이때 서버 값으로 고정하고 클라이언트가 보낸 금액은 쓰지 않는다
- 무료 요금제나 모르는 요금제는 `VALIDATION_FAILED`, 약관에 동의하지 않으면 `REQUIRED_CONSENT`, `planVersion`이나 `termsVersion`이 지금 값과 다르면 `VERSION_CONFLICT`다. 요금제 조회를 다시 읽고 시작한다
- 살아 있는 구독이 있으면 `BILLING_SUBSCRIPTION_EXISTS`(409)다. 기간이 끝난 구독도 정기 결제가 갱신하거나 끝낼 때까지는 살아 있다
- 같은 요금제의 대기 중인 결제가 있으면 새로 만들지 않고 그 결제를 200으로 돌려준다. 다른 요금제로 시작하면 앞의 대기 결제는 `expired`가 된다. 처리 중인 결제가 있으면 `BILLING_CHECKOUT_IN_PROGRESS`(409)다
- 새 결제는 사용자마다 시간당 10번까지 연다. 넘으면 `RATE_LIMITED`(429)이고 `Retry-After`만큼 기다린다. 대기 중인 같은 결제를 돌려받는 것은 세지 않는다
- `toss.authUrl`이 null이면 토스 SDK로 `tossPayments.payment({ customerKey })`를 만든 뒤 `requestBillingAuth({ method: "CARD", successUrl, failUrl })`를 부른다. successUrl과 failUrl에는 checkoutId를 붙여 돌아올 결제를 안다. 고객 이메일과 이름은 보내지 않는다
- `toss.authUrl`이 있으면 로컬 대역이다. `authUrl?customerKey=&successUrl=&failUrl=`로 이동하고 값은 URL 인코딩한다. 돌아오는 값은 토스와 같다
- 카드 등록에 성공하면 successUrl에 `customerKey`와 `authKey`가 붙어 돌아온다. 두 값을 그대로 확인 요청 본문 `{ authKey, customerKey }`로 보낸다. 실패하면 failUrl에 `code`와 `message`가 붙어 돌아오고 서버를 거치지 않는다. 결제는 대기 중으로 남아 같은 결제로 카드 등록을 다시 열 수 있다
- 확인 요청은 202로 바로 돌아오고 빌링키 발급은 서버가 따로 한다. 화면은 상태 조회를 `succeeded`나 `failed`가 될 때까지 2초 간격으로 부른다. 빌링키 발급과 첫 결제 승인이 모두 끝나야 `succeeded`이고 그때 응답의 `subscription`에 내 구독 조회와 같은 값이 담긴다. 그 전에는 null이고 구독도 켜지지 않는다
- 확인을 여러 번 보내거나 두 탭에서 보내도 빌링키 발급과 결제 승인은 한 번이다. 승인 응답을 받지 못하면 서버가 같은 주문 번호로 결제를 찾아 이어 가고 새 주문을 만들지 않는다. 그동안 결제는 `processing`이다. 몇 분 동안 확인해도 결제가 없으면 `BILLING_PROVIDER_UNAVAILABLE`로 끝난다. 이미 처리 중이거나 끝난 결제는 바꾸지 않고 지금 상태를 200으로 돌려준다. `customerKey`가 이 결제의 값과 다르면 `VALIDATION_FAILED`다
- 대기 중인 결제는 `expiresAt`(시작 뒤 30분)까지 카드 등록을 마쳐야 한다. 지나면 상태 조회에서 `expired`로 보이고 확인 요청은 `BILLING_CHECKOUT_EXPIRED`(409)다. 결제 시작부터 다시 한다
- 다른 사용자의 결제는 `NOT_FOUND`다
- `failed`의 `failure.code`는 `BILLING_CARD_DECLINED`(카드사 거절), `BILLING_CARD_REGISTRATION_FAILED`(카드 등록 인증 만료나 불일치), `BILLING_PROVIDER_UNAVAILABLE`(결제 대행사 설정이나 응답 문제), `BILLING_PAYMENT_FAILED`(카드 거절이 아닌 승인 실패)다. 실패하면 구독은 켜지지 않는다. 실패한 결제는 열린 결제가 아니라서 바로 다시 시작할 수 있다
- 빌링키와 인증 키는 응답에 담지 않는다. 카드 번호는 저장하지 않고 카드사와 끝 네 자리만 둔다

## 결제 수단 변경

구독 중인 사용자가 카드를 바꾼다. 카드 등록과 확인, 상태 조회는 구독 시작과 같다.

- 결제 시작 본문은 `{ kind: "card_change" }`이고 `Idempotency-Key`가 필요하다. 201 [CheckoutStart](examples/checkout-card-change.json)가 오고 `planKey`는 지금 요금제, `amountMinor`는 0이다. 살아 있는 구독이 없거나 환불을 처리하는 중이면 `BILLING_SUBSCRIPTION_NOT_ACTIVE`(409)다. 대기 중인 결제 수단 변경이 있으면 그 결제를 200으로 돌려준다
- 새 빌링키 발급이 성공한 뒤에만 카드를 바꾼다. 발급에 실패하면 결제가 `failed`이고 이전 카드를 그대로 쓴다. 바꾼 뒤 이전 빌링키는 서버가 토스에서 지우고 실패하면 다시 시도한다
- 재시도 중(`past_due`)인 구독은 새 카드로 바로 한 번 결제한다. 이때 `amountMinor`가 구독 금액으로 바뀐다. 승인되면 `active`로 돌아가고 기간과 결제일은 그대로다. 거절되면 카드는 바뀐 채 결제는 `succeeded`이고 `failure`에 결제 실패 코드가 담긴다. 재시도 횟수와 다음 시도 시각은 그대로다
- 해지를 예약했거나 기간이 지났거나 정기 결제를 처리하는 중이면 바로 결제하지 않고 정기 결제에 맡긴다. 결제 수단 변경을 처리하는 동안 정기 결제는 기다린다
- 바로 결제하기 전에 서버가 멈춰 기간이 지났으면 결제하지 않고 `succeeded`에 `amountMinor`가 0이다
- 새 카드로 결제하는 동안 해지하면 결과를 본 뒤 처리한다. 승인되면 `active`에 `cancelAtPeriodEnd`가 true이고 기간 끝에 끝난다. 거절되면 바로 끝난다
- `succeeded`이면 응답의 `subscription.paymentMethod`가 새 카드다

## 해지와 요금제 변경

토스페이먼츠에 구독 관리 화면이 없어 서버 API로 한다. 쓰기 요청은 모두 `Idempotency-Key`가 필요하고 같은 키로 다시 보내면 저장한 응답을 돌려준다. 해지, 되돌리기, 하위 예약과 지우기의 응답은 `{ subscription }`이고 값은 내 구독 조회와 같다.

- 살아 있는 구독이 없으면 `BILLING_SUBSCRIPTION_NOT_ACTIVE`(409)다. 요금제 변경은 `past_due`일 때도 이 오류다
- 해지 `POST /v1/me/subscription/cancel`은 본문 없이 보낸다. 기간이 끝날 때까지 지금 요금제 한도를 쓰고 다음 결제를 하지 않는다. `cancelAtPeriodEnd`가 true, `nextChargeAt`이 null이 되고 기간이 끝나면 `free`와 `lastEnded.reason` `canceled`다. 재시도 중인 구독은 결제되지 않은 기간이라 바로 끝나 응답이 `free`다. 결제 수단을 바꾸며 새 카드로 결제하는 중이면 결과를 본 뒤 처리한다
- 되돌리기 `POST /v1/me/subscription/resume`은 본문 없이 보낸다. 기간이 끝나기 전이면 해지 예약을 지우고 다음 결제가 다시 잡힌다. 기간이 끝난 해지 예약은 `BILLING_SUBSCRIPTION_NOT_ACTIVE`이고 새로 구독한다
- 상위 변경 견적 `GET /v1/billing/upgrade-quote?planKey=`는 오늘 낼 금액을 서버가 계산해 준다. 월 요금 차액 `amountDiffMinor`에 남은 일수 `remainingDays`를 곱하고 기간 일수 `periodDays`로 나눠 원 단위로 내린 값이 `amountDueMinor`다. 남은 일수는 하루가 안 되어도 하루로 센다. `usageAfter`는 바꾼 뒤 한도로 본 이번 기간 사용량이다
- 상위 변경 결제는 `POST /v1/billing/checkouts` 본문 `{ kind: "upgrade", planKey, planVersion, expectedAmountMinor }`다. `expectedAmountMinor`에 견적의 `amountDueMinor`를 그대로 보낸다. 서버가 다시 계산한 금액과 다르거나 `planVersion`이 지금 값과 다르면 `VERSION_CONFLICT`라 견적을 다시 받는다
- 카드 등록 없이 저장한 카드로 결제해 202 [CheckoutStatus](examples/checkout-upgrade.json)가 바로 오고 상태는 `processing`이다. 구독 시작처럼 상태 조회를 2초 간격으로 불러 `succeeded`이면 응답의 `subscription`이 새 요금제다. 결제가 확인된 뒤에만 요금제가 오르고 `failed`면 그대로다. 기간과 결제일은 그대로이고 다음 결제부터 새 요금제 금액이다. 차액 결제를 처리하는 사이 결제일이 되면 정기 결제는 그 결과를 기다려 바뀐 요금제 금액으로 결제한다
- 지금보다 낮거나 같은 요금제는 `VALIDATION_FAILED`(`planKey`, `NOT_UPGRADE`)다. 토스에서 카드의 빌링키가 지워져 저장한 카드가 없으면 `BILLING_PAYMENT_METHOD_REQUIRED`(409)다. 처리 중인 결제가 있거나 정기 결제를 처리하는 중이면 `BILLING_CHECKOUT_IN_PROGRESS`(409)이고 끝난 뒤 다시 한다. 여러 번 눌러도 차액 결제는 한 번이다
- 하위 변경 `POST /v1/me/subscription/downgrade` 본문 `{ planKey, planVersion }`은 다음 결제일부터 적용되게 예약한다. 그때까지 지금 요금제 한도를 쓰고 다음 결제는 예약한 요금제 금액이다. `pendingPlan`에 `{ planKey, effectiveAt }`이 담기고 `effectiveAt`은 지금 기간의 끝이다
- 지금보다 낮은 유료 요금제만 예약할 수 있고 그 밖에는 `VALIDATION_FAILED`(`planKey`, `NOT_DOWNGRADE`)다. 무료로 바꾸려면 해지한다. `planVersion`이 다르면 `VERSION_CONFLICT`다. 다시 예약하면 앞의 예약을 바꾼다
- `DELETE /v1/me/subscription/downgrade`는 예약을 지워 `pendingPlan`이 null이 된다. 상위 변경이 성공해도 하위 예약은 지워진다. 해지를 예약하면 하위 예약은 적용되지 않아 `pendingPlan`이 null로 보이고 되돌리면 다시 보인다

## 환불

결제한 뒤 7일 안이고 그 뒤로 AI 작업을 쓰지 않았으면 전액 환불하고 무료로 돌아간다. 부분 환불은 없다.

- 내 구독 조회의 `refund`가 판단이다. 구독 중이 아니면 null이고 `{ eligible, reason, deadline, status }`다. 기준 결제는 구독 시작이나 정기 결제의 가장 최근 승인이고 `deadline`은 그 7일 뒤다. 상위 변경 차액은 기준이 아니고 기준 뒤에 낸 차액은 같이 환불한다
- `eligible`이 false인 이유 `reason`은 기한이 지났으면 `period_passed`, 기준 결제 뒤에 AI 작업을 요청했으면 `used`, 환불 요청 없이 토스에서 기준 결제가 취소되었으면 `canceled`다. 실패하거나 취소된 작업은 세지 않는다. 처리 중이거나 앞 환불이 실패했으면 null이다
- 환불에서 세는 AI 작업은 발표 자료 생성, 자료 요약, 자료 조사, 출처 대조, 발표 대본에 더해 한도에서 차감하지 않는 목차 생성과 슬라이드 AI 수정이다. 자료를 올리면 자동으로 도는 본문 추출은 AI를 쓰지 않아 세지 않는다
- `status`는 환불을 처리하는 중이면 `processing`, 토스에서 취소를 거절해 실패했으면 `failed`이고 그 밖에는 null이다. 실패한 환불은 다시 요청할 수 없어 문의로 처리한다. 기준 결제의 환불이 확인되면 차액 환불이 실패해도 구독이 끝나고, 기준 결제의 환불이 실패하면 차액이 환불됐어도 구독이 남아 `failed`가 보인다
- 환불 `POST /v1/me/subscription/refund`는 본문 없이 `Idempotency-Key`와 함께 보낸다. 202 `{ subscription }`이 바로 오고 `refund.status`가 `processing`이다. 내 구독 조회를 2초 간격으로 불러 `status`가 `free`이고 `lastEnded.reason`이 `refunded`면 끝난 것이다
- 처리 중에 다시 보내도 새로 환불하지 않고 같은 형식으로 답한다. 연달아 누르거나 토스 취소 웹훅이 함께 와도 결제마다 취소는 한 번이다
- 처리하는 동안은 무료 한도로 판정해 유료 한도를 더 쓸 수 없고 상위 변경은 `BILLING_SUBSCRIPTION_NOT_ACTIVE`다. 정기 결제는 환불 결과를 기다린다
- 조건에 맞지 않거나 앞 환불이 실패했으면 `BILLING_REFUND_NOT_ALLOWED`(409), 살아 있는 구독이 없으면 `BILLING_SUBSCRIPTION_NOT_ACTIVE`(409), 상위 변경 결제가 처리 중이면 `BILLING_CHECKOUT_IN_PROGRESS`(409)다

## 정기 결제

구독 기간이 끝나면 서버가 저장한 카드로 다음 기간 요금을 결제한다. 화면이 부르는 API는 없고 내 구독 조회로 상태를 본다.

- 결제일은 처음 구독을 시작한 시각에서 한 달씩 센다. 다음 달에 같은 날이 없으면 그 달 말일이고 그다음 달은 다시 처음 날로 돌아가 밀리지 않는다
- 기간이 끝나면 다음 기간이 바로 시작되고 결제가 끝날 때까지 같은 요금제 한도를 쓴다. 성공하면 `active`로 남고 `nextChargeAt`이 새 기간의 끝이다
- 실패하면 `status`가 `past_due`가 되고 3일 간격으로 3번까지 다시 결제한다. 그동안도 유료 한도를 쓴다. `retry`에 다음 재시도 차례 `attempt`, `maxAttempts`, `nextAttemptAt`이 담긴다. 예제는 [subscription-past-due.json](examples/subscription-past-due.json)이다
- 재시도까지 모두 실패하면 구독이 끝나 `free`가 되고 무료 한도와 달력 월 기간을 쓴다. `lastEnded`에 `{ reason: "payment_failed", at }`이 담긴다. 예제는 [subscription-ended.json](examples/subscription-ended.json)이다
- 해지를 예약한 구독은 기간이 끝나면 결제하지 않고 끝나며 `lastEnded.reason`이 `canceled`다. 환불로 끝난 구독은 `refunded`다
- 기간마다, 시도마다 결제 기록을 먼저 만들고 고정한 주문 번호로 승인해 같은 기간에 두 번 결제하지 않는다. 결과를 모르는 결제는 같은 주문 번호로 조회해 이어 간다
- 서버가 오래 멈췄다가 올라오면 지난 기간은 건너뛰고 지금이 든 기간 하나만 결제한다. 재시도 중이던 기간이 지났으면 그 기간은 결제하지 않고 지금이 든 기간을 처음 시도부터 결제한다
- 정기 결제를 기다리거나 다시 시도하는 동안에는 새 결제를 시작할 수 없고 `BILLING_SUBSCRIPTION_EXISTS`(409)다

## 결제 내역

`GET /v1/billing/transactions`는 내 결제 기록을 최근 순으로 나눠 준다. 다른 사용자의 기록은 나오지 않는다.

- `limit`은 1에서 100이고 기본 20이다. 범위 밖이면 `VALIDATION_FAILED`(422)다. 다음 페이지는 `nextCursor`를 `cursor`로 보내고 null이면 끝이다
- 커서는 내 기록의 식별자만 받는다. 형식이 틀리거나 내 기록이 아니면 `INVALID_CURSOR`(422)이고 처음부터 다시 부른다
- 순서는 `occurredAt`의 최근 순이다. 결제의 `occurredAt`은 승인되거나 실패한 시각이고 나중에 취소되어도 바뀌지 않아 목록 순서가 그대로다. 취소되면 `status`만 `canceled`로 바뀌고 환불은 따로 `refund` 기록으로 환불을 요청한 시각에 나온다
- 환불 기록은 토스 취소가 끝난 뒤에 `done`이나 `failed`로 나오고 처리하는 동안에는 나오지 않는다. 환불된 결제는 `canceled`다. 상위 변경 차액처럼 함께 환불한 결제마다 환불 기록이 하나씩 나오고 그중 일부만 실패하면 실패한 것만 `failed`다. 환불 기록의 주문 이름과 `testMode`는 원 결제와 같다
- `kind`는 결제 `payment`와 환불 `refund`다. `status`는 `done`, `failed`, `canceled`다. 정기 결제는 승인을 마친 뒤에 나오고 승인 중에는 나오지 않는다. 기간이 지나 승인하지 않고 닫은 정기 결제 시도도 `failed`로 나온다. 부분 취소된 결제는 `done`이다
- 실패한 결제도 시도마다 하나씩 나온다. 실패 사유는 담지 않는다
- `description`은 결제할 때 토스에 보낸 주문 이름이다. `receiptUrl`은 승인 응답의 토스 영수증 주소이고 실패했거나 받지 못했으면 null이다
- `testMode`는 그 결제를 토스페이먼츠 테스트 키로 처리했는지다. true인 결제는 실제로 청구되지 않았다. 나중에 라이브 키로 바꿔도 앞의 기록은 그대로 true다

## 탈퇴와 결제 기록

- 살아 있는 구독이 있으면 `DELETE /v1/me`는 `BILLING_SUBSCRIPTION_EXISTS`(409)다. 해지를 예약해도 기간이 끝나 구독이 끝날 때까지 탈퇴할 수 없다. 재시도 중인 구독도 재시도가 끝날 때까지 살아 있다
- 카드 등록 뒤 처리 중인 결제가 있으면 `BILLING_CHECKOUT_IN_PROGRESS`(409)다. 끝난 뒤 다시 시도한다. 카드 등록 전인 결제는 탈퇴할 때 `expired`로 닫는다
- 이 확인은 재인증 증명을 쓰기 전에 하므로 막혀도 증명은 그대로 쓸 수 있다
- 결제 기록은 탈퇴해도 지우지 않는다
- 탈퇴가 끝나면 저장한 카드의 빌링키를 토스에서 지우도록 맡기고 카드사와 끝 네 자리 같은 카드 정보를 비운다. 토스 삭제가 실패해도 탈퇴는 끝나고 서버가 다시 시도한다. 그 뒤 토스가 보내는 빌링키 삭제 웹훅은 200으로 받는다

## 토스 웹훅

`POST /v1/billing/webhooks/toss`는 토스페이먼츠가 서버로 보내는 웹훅이고 화면은 부르지 않는다. 로그인, Origin, CSRF 대신 토스 서명으로만 확인한다.

- `tosspayments-webhook-signature`의 `v1:` 서명 중 하나가 `{본문}:{tosspayments-webhook-transmission-time}`을 보안 키로 HMAC SHA-256 한 값과 같아야 한다. 서명이 없거나 틀리거나 발송 시각이 5분 넘게 차이 나면 `UNAUTHENTICATED`(401)다
- 본문은 64KB까지 받고 넘으면 `PAYLOAD_TOO_LARGE`(413), JSON이 아니면 `BAD_REQUEST`(400)다. 구독이 꺼져 있거나 보안 키가 없으면 `SERVICE_UNAVAILABLE`(503)이다
- 받으면 `{}`를 200으로 바로 돌려주고 반영은 서버가 따로 한다. 같은 웹훅은 `eventId`나 본문으로 가려 한 번만 반영한다
- `BILLING_DELETED`는 그 빌링키를 지워 내 구독 조회의 `paymentMethod`가 null이 된다
- `PAYMENT_STATUS_CHANGED`는 웹훅 본문을 믿지 않고 토스에서 결제를 다시 조회해 결제 기록에 반영한다. 결제 기록은 완료, 부분 취소, 취소 순으로만 바뀐다. 결제 성공은 웹훅이 아니라 승인 응답과 주문 조회로만 정한다
- 다른 이벤트와 우리 결제가 아닌 웹훅은 200으로 받고 넘긴다
