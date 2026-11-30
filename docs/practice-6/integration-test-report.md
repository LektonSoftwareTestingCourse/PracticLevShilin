# Практика 6. Интеграционные тесты СМП

## 1. Граница уровней

На уровне unit проверяются статус и срок действия карты, приоритет проверки баланса перед лимитами, коды отказов и обработка ошибок зависимостей. В примере из ТЗ для практики 4 `AuthServiceImplSimpleTest` подменяет `upsertLimitUsage` мок-репозиторием. Класс из примера отсутствует в базовой ветке, а сценарии с таким моком описаны в материалах практикума. В практике 6 `LimitUsageRepositoryIT` вызывает настоящий репозиторий. PostgreSQL исполняет `INSERT … ON CONFLICT`, а тест проверяет число затронутых строк и сохранённые суммы в отдельной транзакции. [Тест-кейсы практикума](../practice-3-pyramid/test-cases.md) · [LimitUsageRepositoryIT](../../services/authorization/src/test/java/com/processing/authorization/repositories/LimitUsageRepositoryIT.java)

Сквозной тест отправляет одну успешную операцию на `POST /api/internal/route` в Switch. Switch вызывает `POST /api/internal/authorize` в Authorization, который присваивает RRN. Тест сопоставляет этот RRN с записью в Transaction Logger и резервом Card Management. STAN задаёт тест. [RouteController](../../services/switch/src/main/java/com/processing/controller/RouteController.java)

### Сравнение с H2

В локальном эксперименте H2 2.4.240 в режиме PostgreSQL выполнила миграции V5.1–V5.7 и остановилась на V5.8. Команда `CREATE UNIQUE INDEX uk_cards_pan ON cards (pan) WHERE cards.status != 'DELETED'` завершилась ошибкой синтаксиса `42000-240` на `WHERE`. Для сравнения бизнес-проверок использовалась временная копия JPA-теста с отключённым Flyway, `ddl-auto=create-drop` и очисткой через `DELETE FROM cards`. PostgreSQL-команда `TRUNCATE … RESTART IDENTITY CASCADE` также вызвала ошибку синтаксиса H2.

Round-trip и отказ при дубликате активного PAN прошли. Переиспользование PAN удалённой карты завершилось `PanCollisionException`. Hibernate создал в H2 безусловный `UNIQUE (pan)`, который блокирует дубликат при любом статусе. Две успешные проверки на H2 поэтому ничего не говорят о применимости V5.8 и корректном переиспользовании PAN.

## 2. Persistence-checklist

| Что проверяется | Тест и наблюдение |
| --- | --- |
| Round-trip | [CardRepositoryIT](../../services/card-management/src/test/java/com/processing/cardmanagement/repositories/CardRepositoryIT.java) сохраняет карту через адаптер и читает её в отдельной транзакции. Сравнение использует все поля `Card`, включая срок действия, суммы и время создания. |
| Целостность PAN | Активный дубликат вызывает `PanCollisionException`. После отказа исходная карта доступна. После пометки исходной карты как `DELETED` повторное использование PAN успешно, обе строки существуют, а чтение по PAN возвращает активную. |
| Миграции на чистой БД | PostgreSQL Card Management начинает с пустой БД. Flyway применяет V5.1–V5.8, затем Hibernate валидирует схему. Старт тестов зависит от этих двух шагов. |
| Диалектный запрос | `LimitUsageRepositoryIT` проверяет вставку, повторный upsert той же строки, точную дневную границу и отказ при превышении дневного или месячного лимита. `limit_usage` создаёт Hibernate с `ddl-auto: update`. Миграция Flyway в Authorization создаёт последовательность `rrn_seq`. Отдельная проверка миграции Authorization в задание не входит. |
| Транзакционность | `TransactionTemplate` отделяет подготовку данных, действие и чтение результата. Тесты проверяют сохранённое состояние после коммита и после отказа записи. |
| Асинхронные эффекты | [TransactionChainIT](../../services/integration-tests/src/test/java/com/processing/integration/TransactionChainIT.java) проверяет ответ `APPROVED/00`, публикацию в RabbitMQ, запись Logger с тем же RRN, сумму резерва и изменение дневного и месячного накоплений. |
| Битое сообщение | [PoisonMessageDlqIT](../../services/transaction-logger/src/test/java/com/processing/transactionlogger/listener/PoisonMessageDlqIT.java) отправляет битый JSON, читает тот же payload из DLQ и проверяет `x-death` с причиной `rejected`. После этого основная очередь пуста, а следующее сообщение приводит к записи в PostgreSQL. |

## 3. Стратегия изоляции

- Каждый тестовый класс владеет своими статическими контейнерами. Для сквозного теста собираются исполняемые JAR из текущих исходников. Testcontainers поднимает сервисы в отдельной сети и назначает случайные порты для доступа с машины тестов.
- Сквозной тест использует PostgreSQL с отдельными схемами `cards`, `auth_service` и `logger`. Каждая схема проходит собственную инициализацию сервиса. В `@BeforeEach` тесты очищают рабочие таблицы через `TRUNCATE … RESTART IDENTITY CASCADE` и очереди через purge. Справочник BIN и история Flyway сохраняются. WireMock сбрасывает маппинги и журнал запросов.
- Репозиторные тесты генерируют PAN, а сквозной тест получает новый PAN через API Card Management. STAN генерируется тестом. Authorization выдаёт RRN из своей последовательности, поэтому сквозной тест использует RRN из ответа. Для проверки DLQ валидное сообщение получает собственные PAN, STAN и RRN.
- JPA-срезы отключают внешнюю транзакцию тестового метода. `TransactionTemplate` открывает самостоятельную транзакцию для каждой фазы. В сквозном сценарии настройки данных, HTTP-вызов и JDBC-чтение выполняются через отдельные соединения.
- Для асинхронных проверок используется Awaitility с таймаутом 5 секунд и интервалом 100 мс. DLQ читается сразу, поскольку TTL составляет 60 секунд. Когда Switch отсутствует, тест добавляет только DLX, DLQ и их привязку. Очередь `transaction-log`, её биндинг и слушатель берутся из Transaction Logger. Валидное сообщение отправляется через тот же AMQP-конвертер, который используется в Switch. В текущем коде этот конвертер использует сериализацию Java для `TransactionRequest`. Битый JSON с типом `application/json` отклоняется на преобразовании входящего сообщения к аргументу слушателя.
- Готовность RabbitMQ проверяется по HTTP API управления. Файлы тестового брокера находятся на временной файловой системе контейнера, чтобы сократить обращения к виртуальному диску при холодном старте. Ожидание запуска брокера и ожидание обработки сообщения имеют отдельные бюджеты времени.

## 4. Цепочка и роль остальных сервисов

```mermaid
flowchart LR
    T["Интеграционный тест"] -->|"POST /api/internal/route"| S["Switch"]
    S -->|"POST /api/internal/authorize"| A["Authorization"]
    A -->|"Чтение карты и резерв"| C["Card Management"]
    A -->|"GET /api/bin/{bin}"| B["BIN Lookup · unmanaged · WireMock"]
    S -->|"POST /api/simulator/merchant/fee"| M["Merchant Acquirer · unmanaged · WireMock"]
    S -->|"smp.transactions / transaction.log"| Q["RabbitMQ · managed"]
    Q -->|"transaction-log"| L["Transaction Logger"]
    A --> D["PostgreSQL · managed"]
    C --> D
    L --> D
    Q -.->|"Отдельная очередь с той же привязкой"| T
    D -.->|"JDBC-проверка трёх схем"| T
```

| Компонент | Роль в СМП и охват |
| --- | --- |
| Gateway | Публичная HTTP-точка входа и проксирование. Практика начинает путь с внутреннего HTTP-входа Switch. |
| Terminal Simulator | Генерирует операции терминалов через Gateway. В практике конкретную операцию формирует тест. |
| Switch | Маршрутизирует по BIN, вызывает Authorization и Merchant Acquirer, публикует результат. Запускается из текущего JAR. |
| Authorization | Проверяет карту и суммы, обновляет накопления, запрашивает резерв, выдаёт RRN. Запускается из текущего JAR. |
| Card Management | Управляет картами, балансом и резервами. Запускается из текущего JAR. |
| Transaction Logger | Потребляет события RabbitMQ, хранит операции и выдаёт историю. Запускается из текущего JAR. |
| BIN Lookup | Предоставляет данные эмитента по BIN. HTTP-контракт воспроизведён в WireMock. |
| Merchant Acquirer | Симулирует операции торговцев и рассчитывает комиссию. WireMock воспроизводит HTTP-контракт расчёта комиссии. |
| Notification Service | Обрабатывает карточные события из отдельной очереди. |
| Dashboard | React-интерфейс для просмотра и управления стендом. |

## 5. Запуск и результаты

Команда запускается из корня проекта под JDK 21 с доступным Docker.

```bash
mvn -B -fae -f services/pom.xml -Pintegration-tests verify
```

Job `integration-tests` дважды выполняет команду на одном runner. Отчёты Failsafe из `services/*/target/failsafe-reports/` сохраняются под отдельными именами. Локальный запуск создаёт инфраструктуру автоматически. [Workflow практики](../../.github/workflows/practice-6-integration.yml)

| Проверка | Фактический результат |
| --- | --- |
| Чистая Maven-сборка под JDK 21 с `-DskipITs` | `BUILD SUCCESS`. Все тестовые классы скомпилированы, Checkstyle прошёл для основного и тестового кода. |
| Восстановление окружения | Изначально Testcontainers завершался с `Could not find a valid Docker environment`. После перезапуска зависшей службы WSL Docker Desktop снова начал запускать контейнеры. |
| Локальные репозиторные проверки | Три теста Card Management и четыре теста Authorization прошли на PostgreSQL 16. Flyway применил восемь миграций Card Management. |
| Локальная проверка DLQ | Тест прошёл на RabbitMQ 3.13 и PostgreSQL 16. В журнале отказа зафиксированы `amqp_redelivered=false` и `amqp_retryCount=0`. |
| Первый полный локальный `mvn verify` | `BUILD SUCCESS`. Девять тестов из четырёх классов, 0 ошибок, 0 падений и 0 пропусков. |
| Второй последовательный локальный `mvn verify` | `BUILD SUCCESS`. Те же девять тестов прошли без ошибок, падений и пропусков. |
| Прогон в GitHub Actions | Ожидает публикации ветки. |

Оба полных прогона выполнены под JDK 21 в одном Linux-контейнере Maven на восстановленном Docker Desktop. Каждый прогон создал новые контейнеры PostgreSQL и RabbitMQ. В обоих сквозных тестах Switch вернул `APPROVED/00`, а проверки подтвердили публикацию в RabbitMQ, обе суммы использования лимита, резерв Card Management и запись Transaction Logger с тем же RRN. Checkstyle прошёл в обоих прогонах.
