# subscription-billing

Сервис биллинга подписок и квот потребления для корпоративных клиентов: тарифные планы, организации, жизненный цикл
подписок, идемпотентный приём событий потребления, выставление и оплата счетов, транзакционный аудит, оплата счетов
через внешний платёжный шлюз с частичными возвратами, вебхуком, сверкой зависших операций и outbox для других сервисов.

Стек: Java 21, Gradle 8.14 (`./gradlew`), Spring Boot 4.0.7, Spring JDBC (`JdbcClient`), H2 (режим PostgreSQL), Flyway,
`RestClient` (клиент платёжного шлюза), JUnit 6.

```bash
./gradlew test
./gradlew bootRun
```

Эксплуатационные параметры, схема таблиц и перечень событий аудита описаны в [`docs/operations.md`](docs/operations.md).

## Пакеты `com.example.billing`

| Пакет | Назначение | Разрешённые зависимости |
|---|---|---|
| `domain` | `Money`, `Plan`, `Account`, `Subscription`, `UsageRecord`, `Invoice`, `AuditEvent`, `SubscriptionPolicy`, `InvoiceCalculator`, `Payment`, `Refund`, `OutboxEvent`, `GatewayEvent`, `PaymentPolicy` | нет |
| `application` | транзакционные сервисы, порты хранилищ, валидация входа, `BillingException` | `domain` |
| `adapter.persistence` | SQL-репозитории на `JdbcClient` поверх схемы миграций Flyway (`db/migration`) | `application`, `domain` |
| `adapter.web` | HTTP-контроллеры, JSON-представления, маппинг ошибок | `application`, `domain` |
| `config` | сборка бинов инфраструктуры (`Clock`, `IdGenerator`, репозитории) и сервисов | `adapter`, `application`, `domain` |
| `adapter.gateway` | клиент платёжного шлюза на `RestClient` (таймауты, классификация ответов), разбор тела вебхука Jackson | `application`, `domain` |
| `adapter.scheduling` | фоновая сверка зависших платежей и возвратов (`@Scheduled`), только вызывает сервис | `application` |
| `adapter.outbox` | фоновая публикация outbox и адаптер публикации в лог | `application`, `domain` |

## Инварианты и соглашения

- Деньги хранятся в `Money` (`NUMERIC(14, 2)`), всегда два десятичных знака, округление `HALF_EVEN`. В JSON денежные поля передаются строкой `"120.50"`; значения с числом дробных знаков больше двух отвергаются.
- Время читается только через бин `Clock` (UTC). Расчётный период подписки — полуинтервал дат `[periodStart, periodEnd)` в UTC: один календарный месяц для `MONTHLY` и один год для `ANNUAL`.
- У активной организации (`AccountStatus.ACTIVE`) одновременно допускается не более одной неотменённой подписки (`ACTIVE` или `PAUSED`).
- Стоимость периода по тарифу составляет `seats × basePrice`, включённая квота периода — `seats × includedUnits`. При создании подписки в той же транзакции выпускается счёт `RECURRING` в статусе `OPEN`.
- Приём потребления идемпотентен по паре `(subscriptionId, idempotencyKey)`: первая запись возвращает `201` (`replayed: false`), повтор с теми же `metric`, `units`, `recordedAt` — `200` (`replayed: true`), повтор с другими параметрами — `409 IDEMPOTENCY_CONFLICT`.
- Закрытие периода (`close-period`) доступно для `ACTIVE`-подписки при `today >= periodEnd` (UTC): при `usedUnits > seats × includedUnits` выпускается счёт `OVERAGE`, период подписки сдвигается вперёд с проверкой оптимистической версии `version`, выпускается счёт `RECURRING` следующего периода.
- Любой отказ возвращается в формате `{"error": "<КОД>", "detail": "<подробность>"}`: `400 VALIDATION` (`detail` — имя поля или `body`), `404 NOT_FOUND`, `409` конфликт уникальности или версии, `422` нарушение бизнес-правила.
- Коды отказов платежей: `401 INVALID_SIGNATURE` (`detail` — `Gateway-Signature` или `v1`), `401 STALE_SIGNATURE` (`detail` — `t`), `409 PAYMENT_IN_PROGRESS` (`detail` — `id` платежа в обработке), `422 PAYMENT_NOT_REFUNDABLE` (`detail` — статус платежа), `422 REFUND_EXCEEDS_PAYMENT` (`detail` — остаток строкой денег). Ожидание блокировки строки дольше таймаута блокировки (2 с в H2) и конфликт блокировок БД дают `409 {"error": "CONCURRENT_MODIFICATION", "detail": "transaction"}`: запрос можно повторить.

### Платежи через внешний шлюз

- Платёж всегда на полный `total` счёта и идемпотентен по паре `(invoiceId, idempotencyKey)`: повтор ключа отвечает `200` с текущим состоянием и `"replayed": true` раньше проверки статуса счёта, шлюз повторно не вызывается. Порядок отказов: `400` → `404` → повтор → `422 INVOICE_NOT_OPEN` → `409 PAYMENT_IN_PROGRESS`.
- У счёта одновременно не больше одного платежа `PENDING`. Ручные `pay` и `void` при платеже `PENDING` отвечают `409 PAYMENT_IN_PROGRESS`; без платежа в обработке работают как раньше, события outbox ручная оплата не пишет.
- Платёж записывается `PENDING` (`attempts = 0`) в своей короткой транзакции; вызов шлюза идёт вне транзакции БД с таймаутами соединения и ответа и не более `max-attempts` вызовами на платёж (пауза перед `n+1`-м — `initial-backoff × 2^(n−1)`), с одним `Idempotency-Key` = `id` платежа на всех попытках. Итог пишет отдельная транзакция.
- Ответ: `201`, если платёж закрыт (`SUCCEEDED` или `FAILED`), `202`, если исход неизвестен (`PENDING`: шлюз ответил `PENDING` или повторы исчерпаны), `200` — повтор. `failureReason`: `DECLINED:<declineCode>`, `GATEWAY_REJECTED:<HTTP-код>` (на `400`, `409`, `422` шлюза, без повторов), `NOT_CHARGED` (сверка: шлюз списания не создавал).
- Успешное списание одной транзакцией: платёж `SUCCEEDED` с `chargeId`, счёт `PAID` с `paidAt`, событие outbox `INVOICE_PAID`, аудит `PAYMENT_SUCCEEDED` и `INVOICE_PAID`. Сбой любой записи откатывает весь шаг; платёж остаётся `PENDING` и закрывается сверкой.
- Платёж выходит из `PENDING` только условным переходом после блокировки строки счёта: ответ шлюза, вебхук и сверка меняют статус платежа один раз, у счёта не больше одного события `INVOICE_PAID`; проигравший путь ничего не пишет и отвечает текущим состоянием.
- Вебхук `POST /api/payment-gateway/webhooks` принимается только с заголовком `Gateway-Signature: t=<секунды Unix>,v1=<HMAC-SHA256>` по сырым байтам `<t>.<тело>` с ключом `billing.gateway.webhook-secret`; подпись и давность (`signature-tolerance`) проверяются до разбора тела, сравнение — за постоянное время. Принятые события хранятся по `eventId`: повторная доставка — `DUPLICATE`, платёж не найден — `UNKNOWN_PAYMENT`, платёж уже закрыт — `ALREADY_FINAL`, применено — `APPLIED`. Секрет и подпись не пишутся ни в логи, ни в ответы, ни в аудит.
- Частичный возврат идемпотентен по `(paymentId, idempotencyKey)` (сумма сравнивается как деньги: `"30"` = `"30.00"`), доступен для платежей `SUCCEEDED` и `PARTIALLY_REFUNDED`. Сумма успешных и ожидающих возвратов не превышает сумму платежа и под параллельными запросами (блокировка строки платежа); успешный возврат увеличивает `refundedAmount`, переводит платёж в `PARTIALLY_REFUNDED` или `REFUNDED`, пишет outbox `PAYMENT_REFUNDED` и аудит `PAYMENT_REFUNDED`; счёт остаётся `PAID`.
- Сверка (фоновая задача раз в `reconcile-interval` и `POST /api/payments/reconcile`) проверяет платежи и возвраты `PENDING` старше `stuck-after`: по одному запросу статуса к шлюзу на запись за прогон, вне транзакции; итог записывается тем же шагом, что и ответ шлюза.
- События `INVOICE_PAID`, `PAYMENT_FAILED`, `PAYMENT_REFUNDED` пишутся в `outbox_events` в той же транзакции, что и смена состояния; фоновая задача публикует их в порядке `seq` (доставка «хотя бы один раз»). Публикация и сверка рассчитаны на один экземпляр сервиса.

## HTTP API

| Метод и путь | Запрос | Ответ и коды отказа |
|---|---|---|
| `POST /api/plans` | `{"code", "name", "tier", "cycle", "basePrice", "includedUnits", "overageUnitPrice"}` | `201` тариф; `409 DUPLICATE_PLAN_CODE` |
| `GET /api/plans?activeOnly=false` | — | `200` список тарифов |
| `GET /api/plans/{code}` | — | `200` тариф; `404 NOT_FOUND` |
| `POST /api/plans/{code}/deactivate` | — | `200` деактивированный тариф |
| `POST /api/accounts` | `{"externalRef", "name"}` | `201` организация; `409 DUPLICATE_EXTERNAL_REF` |
| `GET /api/accounts/{accountId}` | — | `200` организация; `404 NOT_FOUND` |
| `POST /api/accounts/{accountId}/suspend` | — | `200` организация (`SUSPENDED`) |
| `POST /api/accounts/{accountId}/activate` | — | `200` организация (`ACTIVE`) |
| `GET /api/accounts/{accountId}/invoices` | — | `200` счета организации по времени выпуска |
| `POST /api/subscriptions` | `{"accountId", "planCode", "seats", "startDate"}` | `201` `{"subscription", "initialInvoice"}`; `409 ACTIVE_SUBSCRIPTION_EXISTS`; `422 ACCOUNT_SUSPENDED`, `PLAN_INACTIVE` |
| `GET /api/subscriptions/{subscriptionId}` | — | `200` подписка |
| `POST /api/subscriptions/{subscriptionId}/pause` | — | `200` подписка; `422 SUBSCRIPTION_NOT_ACTIVE` |
| `POST /api/subscriptions/{subscriptionId}/resume` | — | `200` подписка; `422 SUBSCRIPTION_NOT_PAUSED` |
| `POST /api/subscriptions/{subscriptionId}/cancel` | — | `200` подписка; `422 SUBSCRIPTION_ALREADY_CANCELED` |
| `POST /api/subscriptions/{subscriptionId}/close-period` | — | `200` `{"subscription", "renewalInvoice", "overageInvoice"}`; `422 SUBSCRIPTION_NOT_ACTIVE`, `PERIOD_NOT_ENDED` |
| `POST /api/subscriptions/{subscriptionId}/usage` | `{"idempotencyKey", "metric", "units", "recordedAt"}` | `201` новая запись / `200` повтор; `409 IDEMPOTENCY_CONFLICT`; `422 SUBSCRIPTION_NOT_ACTIVE`, `USAGE_OUTSIDE_PERIOD` |
| `GET /api/subscriptions/{subscriptionId}/usage` | — | `200` записи потребления подписки |
| `GET /api/subscriptions/{subscriptionId}/quota` | — | `200` снимок квоты текущего периода |
| `GET /api/invoices/{invoiceId}` | — | `200` счёт со строками |
| `POST /api/invoices/{invoiceId}/pay` | — | `200` оплаченный счёт (`PAID`); `422 INVOICE_NOT_OPEN`; `409 PAYMENT_IN_PROGRESS` при платеже `PENDING` |
| `POST /api/invoices/{invoiceId}/void` | — | `200` аннулированный счёт (`VOID`); `422 INVOICE_NOT_OPEN`; `409 PAYMENT_IN_PROGRESS` при платеже `PENDING` |
| `GET /api/audit-events?entityType=…&entityId=…` | — | `200` события аудита сущности в порядке записи |
| `POST /api/invoices/{invoiceId}/payments` | `{"idempotencyKey"}` | `201` платёж закрыт / `202` `PENDING` / `200` повтор; `400 VALIDATION`; `404 NOT_FOUND`; `422 INVOICE_NOT_OPEN`; `409 PAYMENT_IN_PROGRESS` |
| `GET /api/invoices/{invoiceId}/payments` | — | `200` платежи счёта в порядке создания; `404 NOT_FOUND` |
| `GET /api/payments/{paymentId}` | — | `200` платёж `{"id", "invoiceId", "accountId", "amount", "refundedAmount", "status", "chargeId", "failureReason", "attempts", "createdAt", "updatedAt", "replayed"}`; `404 NOT_FOUND` |
| `POST /api/payments/{paymentId}/refunds` | `{"idempotencyKey", "amount"}` | `201` возврат закрыт / `202` `PENDING` / `200` повтор; `400 VALIDATION`; `404 NOT_FOUND`; `409 IDEMPOTENCY_CONFLICT`; `422 PAYMENT_NOT_REFUNDABLE`, `REFUND_EXCEEDS_PAYMENT` |
| `GET /api/payments/{paymentId}/refunds` | — | `200` возвраты платежа `{"id", "paymentId", "amount", "status", "gatewayRefundId", "failureReason", "createdAt", "updatedAt", "replayed"}` в порядке создания; `404 NOT_FOUND` |
| `POST /api/payments/reconcile` | — | `200` `{"checked", "succeeded", "failed", "stillPending"}` — один прогон сверки |
| `POST /api/payment-gateway/webhooks` | заголовок `Gateway-Signature`, `{"eventId", "type", "chargeId", "merchantReference", "occurredAt", "declineCode"}` | `200` `{"eventId", "outcome"}` (`APPLIED`, `DUPLICATE`, `UNKNOWN_PAYMENT`, `ALREADY_FINAL`); `401 INVALID_SIGNATURE`, `STALE_SIGNATURE`; `400 VALIDATION` |
