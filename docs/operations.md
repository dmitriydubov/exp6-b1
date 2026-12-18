# Эксплуатация `subscription-billing`

Сводка конфигурации, таблиц реляционного хранилища, событий outbox и событий транзакционного аудита. Описание предметной модели и HTTP API приведено в [`README.md`](../README.md).

## Свойства конфигурации (`application.properties`)

| Свойство | Значение по умолчанию | Назначение |
|---|---|---|
| `spring.application.name` | `subscription-billing` | Имя сервиса в контексте Spring Boot |
| `spring.datasource.url` | `jdbc:h2:mem:billing;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1` | Встроенная БД H2 в режиме совместимости с PostgreSQL |
| `spring.datasource.driver-class-name` | `org.h2.Driver` | JDBC-драйвер хранилища |
| `spring.sql.init.mode` | `never` | Скрипты `schema.sql` не применяются: схемой владеют версионные миграции Flyway |
| `billing.gateway.base-url` | `http://localhost:8099` | Адрес внешнего платёжного шлюза |
| `billing.gateway.connect-timeout` | `PT1S` | Таймаут установления соединения со шлюзом |
| `billing.gateway.read-timeout` | `PT2S` | Таймаут ожидания ответа шлюза |
| `billing.gateway.max-attempts` | `3` | Вызовов шлюза на одно списание или возврат: первый и повторы после временной ошибки |
| `billing.gateway.initial-backoff` | `PT0.2S` | Пауза перед вторым вызовом; каждая следующая вдвое больше |
| `billing.gateway.currency` | `USD` | Валюта списаний |
| `billing.gateway.webhook-secret` | `${BILLING_GATEWAY_WEBHOOK_SECRET:local-dev-secret}` | Ключ HMAC-SHA256 подписи вебхуков; в эксплуатации задаётся переменной окружения |
| `billing.gateway.signature-tolerance` | `PT5M` | Допустимое расхождение времени подписи `t` и часов сервиса |
| `billing.payments.stuck-after` | `PT15M` | Платёж или возврат `PENDING` старше этого — предмет сверки |
| `billing.payments.reconcile-interval` | `PT1M` | Период фоновой сверки; первый прогон — через интервал после старта |
| `billing.outbox.publish-interval` | `PT1S` | Период фоновой публикации outbox |

## Переменные окружения

| Переменная | Свойство | Назначение |
|---|---|---|
| `BILLING_GATEWAY_WEBHOOK_SECRET` | `billing.gateway.webhook-secret` | Секрет подписи вебхуков шлюза. Без переменной действует `local-dev-secret` — только для локальной разработки. Значение не пишется в логи, ответы, аудит и outbox |

Длительности задаются в ISO-8601 (`PT0.5S`) или простом формате (`500ms`). Значения свойств не проверяются при старте:
`max-attempts` не меньше 1, `stuck-after` больше длительности цепочки вызовов одной операции (с умолчаниями до
3 × (1 с + 2 с) + 0,6 с = 9,6 с), иначе сверка может закрыть платёж, вызов которого ещё идёт.

## Миграции схемы (Flyway)

Схемой владеет Flyway (`spring-boot-starter-flyway`, версия из BOM Spring Boot): миграции `V<версия>__<имя>.sql` лежат в
`classpath:db/migration` и применяются при старте контекста, `spring.sql.init.mode=never`. История — в таблице
`flyway_schema_history` (версии `1` и `2` и служебная строка Flyway без версии).

| Миграция | Содержимое |
|---|---|
| `V1__baseline.sql` | Прежний `schema.sql` без изменений: `plans`, `accounts`, `subscriptions`, `usage_records`, `invoices`, `invoice_lines`, `audit_events` |
| `V2__payments.sql` | Таблицы и индексы платежей: `payments`, `refunds`, `outbox_events`, `payment_gateway_events` |

Применённую миграцию не редактируют: правка меняет её контрольную сумму, и Flyway откажется стартовать. Изменение схемы —
новая версия `V3__…`.

## Реляционная схема (миграции `src/main/resources/db/migration`)

| Таблица | Ключи и ограничения | Назначение |
|---|---|---|
| `plans` | `PRIMARY KEY (code)` | Каталог тарифных планов (`MONTHLY` / `ANNUAL`, базовая ставка за место, квота за место, ставка перерасхода) |
| `accounts` | `PRIMARY KEY (id)`, `UNIQUE (external_ref)` | Организации-клиенты и их статус (`ACTIVE`, `SUSPENDED`) |
| `subscriptions` | `PRIMARY KEY (id)`, `FOREIGN KEY (account_id, plan_code)`, поле `version` | Подписки, границы текущего периода `[period_start, period_end)` и версия оптимистической блокировки |
| `usage_records` | `PRIMARY KEY (id)`, `UNIQUE (subscription_id, idempotency_key)` | События потребления ресурсов с защитой от дублей |
| `invoices` | `PRIMARY KEY (id)`, `FOREIGN KEY (subscription_id, account_id)` | Выставленные счета (`RECURRING`, `OVERAGE`) и их статус (`OPEN`, `PAID`, `VOID`) |
| `invoice_lines` | `PRIMARY KEY (id)`, `FOREIGN KEY (invoice_id) ON DELETE CASCADE` | Строки счёта в порядке `line_order` |
| `audit_events` | `PRIMARY KEY (id)`, `UNIQUE (seq)` | Журнал доменных событий, записываемый в одной транзакции с изменением состояния |
| `payments` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, `UNIQUE (invoice_id, idempotency_key)`, `FOREIGN KEY (invoice_id, account_id)`, индекс `(status, created_at)` | Платежи счетов через шлюз: сумма, `refunded_amount`, статус (`PENDING`, `SUCCEEDED`, `FAILED`, `PARTIALLY_REFUNDED`, `REFUNDED`), `charge_id`, `failure_reason`, `attempts` |
| `refunds` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, `UNIQUE (payment_id, idempotency_key)`, `FOREIGN KEY (payment_id)`, индекс `(status, created_at)` | Возвраты платежей: сумма, статус (`PENDING`, `SUCCEEDED`, `FAILED`), `gateway_refund_id`, `failure_reason` |
| `outbox_events` | `PRIMARY KEY (id)`, `UNIQUE (seq)`, индекс `(published_at, seq)` | Интеграционные события для других сервисов, записываемые в одной транзакции со сменой состояния; `published_at` — `NULL` до публикации |
| `payment_gateway_events` | `PRIMARY KEY (event_id)` | Принятые события вебхука шлюза (прошедшие подпись и разбор тела) для дедупликации по `eventId` |
| `flyway_schema_history` | служебная таблица Flyway | История применённых миграций |

## События outbox

Таблица `outbox_events` — договор с другими сервисами: `id VARCHAR(64)`, `seq BIGINT` (автоинкремент, порядок записи),
`aggregate_type VARCHAR(64)`, `aggregate_id VARCHAR(64)`, `event_type VARCHAR(64)`, `payload VARCHAR(4000)` (JSON-объект:
деньги — строки с двумя знаками, моменты — ISO-8601 в UTC), `created_at`, `published_at TIMESTAMP WITH TIME ZONE`.

| `event_type` | Агрегат | `payload` | Когда записывается |
|---|---|---|---|
| `INVOICE_PAID` | `INVOICE`, `invoiceId` | `{"invoiceId", "accountId", "subscriptionId", "paymentId", "amount", "paidAt"}` | Счёт оплачен платежом через шлюз (ответ шлюза, вебхук или сверка); не больше одного на счёт |
| `PAYMENT_FAILED` | `PAYMENT`, `paymentId` | `{"paymentId", "invoiceId", "reason"}` | Платёж закрыт отказом: `DECLINED:<код>`, `GATEWAY_REJECTED:<HTTP-код>`, `NOT_CHARGED` |
| `PAYMENT_REFUNDED` | `PAYMENT`, `paymentId` | `{"paymentId", "refundId", "amount", "refundedTotal"}` | Успешный возврат; `refundedTotal` — `refundedAmount` платежа после возврата |

Публикация: фоновая задача раз в `billing.outbox.publish-interval` берёт до 100 событий с `published_at IS NULL` в порядке
`seq`, передаёт каждое порту публикации вне транзакции и ставит `published_at`. Сбой порта останавливает партию на этом
событии (предупреждение в логе с `id` события); следующий запуск начинает с него. Доставка — «хотя бы один раз»: сбой между
передачей и отметкой повторит событие, потребители дедуплицируют по `id`. Адаптер публикации пишет в лог `id`, `seq`,
`eventType`, `aggregateType`, `aggregateId` и `payload`; брокер сообщений — вне сервиса. Ручная оплата
`POST /api/invoices/{invoiceId}/pay` событий outbox не пишет.

## Фоновые задачи и сверка

Планировщик Spring (`@EnableScheduling`) с одним потоком выполняет по очереди две задачи: публикацию outbox
(`billing.outbox.publish-interval`) и сверку (`billing.payments.reconcile-interval`, первый прогон — через интервал после
старта). Сверку также запускает `POST /api/payments/reconcile`.

Сверка отбирает до 100 платежей и до 100 возвратов `PENDING` с `created_at <= now − stuck-after` в порядке `seq` (сначала
платежи) и по каждой записи делает один запрос статуса к шлюзу (`GET /v1/charges?merchantReference=<paymentId>` или
`GET /v1/refunds?merchantReference=<refundId>`) без повторов: `200` — итог как у ответа шлюза, `404` — платёж
`FAILED` `NOT_CHARGED` или возврат `FAILED` `NOT_REFUNDED`, прочее — без изменений до следующего прогона. Публикация и сверка
рассчитаны на один экземпляр сервиса.

Ни один вызов шлюза не выполняется внутри транзакции БД. Транзакции короткие: ожидание блокировки строки дольше таймаута
(H2 — 2000 мс) отвечает клиенту `409 CONCURRENT_MODIFICATION`, запрос можно повторить.

## События аудита

| `entity_type` | `event_type` | Когда записывается |
|---|---|---|
| `ACCOUNT` | `ACCOUNT_CREATED` | Создание организации |
| `ACCOUNT` | `ACCOUNT_SUSPENDED` | Перевод активной организации в `SUSPENDED` |
| `ACCOUNT` | `ACCOUNT_ACTIVATED` | Возврат приостановленной организации в `ACTIVE` |
| `SUBSCRIPTION` | `SUBSCRIPTION_CREATED` | Оформление новой подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_PAUSED` | Приостановка активной подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_RESUMED` | Возобновление приостановленной подписки |
| `SUBSCRIPTION` | `SUBSCRIPTION_CANCELED` | Отмена подписки |
| `SUBSCRIPTION` | `PERIOD_CLOSED` | Закрытие расчётного периода и переход к следующему |
| `INVOICE` | `INVOICE_ISSUED` | Выпуск счёта (`RECURRING` или `OVERAGE`) |
| `INVOICE` | `INVOICE_PAID` | Оплата открытого счёта |
| `INVOICE` | `INVOICE_VOIDED` | Аннулирование открытого счёта |
| `PAYMENT` | `PAYMENT_SUCCEEDED` | Платёж через шлюз закрыт успехом; payload `invoiceId=…,amount=…,chargeId=…` |
| `INVOICE` | `INVOICE_PAID` | Оплата счёта платежом через шлюз — в одной транзакции с `PAYMENT_SUCCEEDED`; payload `total=…`, как у ручной оплаты |
| `PAYMENT` | `PAYMENT_REFUNDED` | Успешный возврат платежа; payload `refundId=…,amount=…,refundedTotal=…` |
