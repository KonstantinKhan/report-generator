# Loodsman API интеграция

Интеграция состоит из трёх частей, каждая в своём слое:

- **`loodsman-client`** (`io.github.konstantinkhan.loodsman`) — отдельная библиотека: HTTP-клиент Loodsman PDM API v4.
  Класс `LoodsmanApi` с группами эндпоинтов, DTO, сессия. Ничего не знает о доменной модели.
- **`report-loodsman`** (`dev.reportgenerator.loodsman`) — слой DTO → домен: `LoodsmanProductStructureClient`
  реализует `PdmNodeStructureClient` из `report-domain` поверх `LoodsmanApi`, по YAML-конфигу маппинга.
- **`report-server`** (`dev.reportgenerator.server`) — Ktor REST: `POST /specifications/{versionId}` и
  `POST /group-specifications/{versionId}` ([group-specification.md](group-specification.md)) тянут структуру изделия,
  собирают спецификацию (`reports/specification`) и рендерят PDF.

Старый путь сборки (`PdmClient`, модуль `report-pdm`, `LoodsmanKtorPdmClient`, `Pdm2Domain`, а раньше `LoodsmanPdmClient` и
`SpecificationAssembly`) удалён в ветке `refactor/loodsman-api`. Единственный путь к структуре изделия — `PdmNodeStructureClient`.
История миграции — [development-status.md](development-status.md).

Этот документ — не общее описание модуля, а список конкретных грабель API, на которые уже наступили. Каждый пункт стоил
минимум одной сессии отладки.

## loodsman-client

### Что даёт

- `LoodsmanApi(config: LoodsmanConfig, httpClient: HttpClient)` — точка входа, final-класс без интерфейса.
  Эндпоинты сгруппированы по контроллерам Loodsman, см. [группы эндпоинтов](#группы-эндпоинтов) ниже. Плюс `logout()`.
  Сессия скрыта внутри: логин лениво при первом запросе (`SessionHolder`, под mutex), при 401/419 сессия сбрасывается
  и запрос повторяется один раз. Вызывающий код сессией не управляет, кроме `logout()`.
- `LoodsmanConfig(baseUrl, dbName, username, password)` — `toString()` скрывает пароль.
- `LoodsmanApiException(message, cause, status)` — все ошибки HTTP и сети. `status` — код ответа, `null` для сетевых сбоев.
  `isSessionExpired` = 401 или 419.
- `loodsmanHttpClient()` — готовый `HttpClient` на CIO. `HttpClientConfig<*>.installLoodsman()` — настройка для
  собственного `HttpClient`.

### Повторы запросов

`installLoodsman()` ставит `HttpRequestRetry` с политикой из `LoodsmanRetryPolicy`:

- повторяются только GET. POST (login, logout и любые другие) не повторяются никогда;
- причины повтора: сетевой `IOException` (таймаут запроса, соединения или сокета, connection refused) и ответы 502, 503, 504;
- 4xx (в т.ч. 401, 403, 404) и ошибки сериализации не повторяются. 401 обрабатывает `SessionHolder`: перелогин один раз, без повтора внутри клиента;
- до 3 повторов (всего 4 попытки), паузы 1 с, 2 с, 4 с, без jitter. Константы: `LoodsmanRetryPolicy.MAX_RETRIES`, `BASE_DELAY_MS`;
- таймаут запроса (`timeout {}`) отсчитывается заново на каждую попытку;
- после исчерпания попыток бросается то же `LoodsmanApiException`, что и без повторов: сетевой сбой с `status = null`, 5xx с `status`;
- на каждый повтор одна WARN-строка в логгере `io.github.konstantinkhan.loodsman.retry`: метод, URL без query, номер попытки, причина. Сессия, заголовки и пароль не логируются;
- паузу можно подменить через `installLoodsman(retryDelay = ...)`, так сделаны тесты (`LoodsmanRetryTest`).

Порядок плагинов в `installLoodsman()` задан намеренно: `HttpResponseValidator` раньше `HttpRequestRetry` (retry видит сырой 5xx-ответ),
`HttpTimeout` позже `HttpRequestRetry` (таймаут на каждую попытку). При перестановке запускать `LoodsmanRetryTest`.

### Группы эндпоинтов

| Свойство `LoodsmanApi` | Класс | Контроллер Loodsman | Эндпоинты |
|---|---|---|---|
| `auth` | `AuthApi` | `/api/v4/Auth` | `databases()` (без сессии), `isAdmin()` |
| `objectInfo` | `ObjectInfoApi` | `/api/v4/ObjectInfo` | `propObjects(versionIds)`, `propObject(versionId)`, `infoAboutVersion(versionId)`, `linkedObjects(objectIds, linkTypeIds, inverse = false)`, `linkAttributes(linkId)` (`get-link-attributes`, по одной связи), `originalLinkAttributes(linkIds, attrIds = null, mode = 1)` (`get-original-link-attributes`, пачка связей), `replacementVariants(versionId)` (`get-info-about-version-mode-20`: группы замен объекта) |
| `metaData` | `MetaDataApi` | `/api/v4/MetaData` | `typeList()`, `linkList()`, `attributeList(mode)`, `cacheVersion()` |
| `metaDataCustom` | `MetaDataCustomApi` | `/api/v4/MetaDataCustom` | `typesLinks()` (`types-links`: какие типы объектов могут быть связаны каким типом связи и в каком направлении) |

Итого 13 эндпоинтов и `logout()`. Одна группа — один файл. Конструкторы групп `internal`: создать группу снаружи нельзя.
Почему группы, а не плоский интерфейс, — в [design-decisions.md](design-decisions.md#группы-эндпоинтов-вместо-плоского-интерфейса).
До коммита `bd5afc1` был плоский интерфейс `LoodsmanApi` с 9 методами (включая `logout`) и реализация `KtorLoodsmanApi`;
заменено на группы.

**Правило: сессия и заголовок `web-loodsman-session` ставятся только в `SessionClient`.** Группы ходят через
`http.get(...)` из `SessionClient` (`SessionHolder.withSession`, повтор при 401/419). Голого `HttpClient` в группах нет;
исключение — `AuthApi.databases()`, эндпоинт, который отдаётся без сессии. Поэтому эндпоинт с сессией вызвать без неё нельзя.
Внутренний `Auth` оставлен только с `login`/`logout` для `SessionHolder`.

### Пример

```kotlin
val api = LoodsmanApi(LoodsmanConfig(baseUrl, dbName, username, password), loodsmanHttpClient())
try {
    api.objectInfo.propObjects(listOf(versionId))
    api.metaData.typeList()
    api.auth.databases()
} finally {
    api.logout()
}
```

### Как добавить эндпоинт

1. Найти группу по контроллеру Loodsman. Если контроллера ещё нет: создать `<Name>Api.kt` с конструктором
   `internal constructor(http: SessionClient, baseUrl: String)`, полем `blockBaseUrl = "$baseUrl/api/v4/<Controller>"`
   и свойством в `LoodsmanApi`.
2. Добавить метод в группу. Шаблон:
   `suspend fun имя(аргументы): Dto = http.get("$blockBaseUrl/<action>") { parameter("<имя>", значение) }`.
   Не `client.get` напрямую: иначе эндпоинт уйдёт без сессии.
3. DTO — в `dto/`, по конвенции `dto-conventions`.
4. Тест — в `LoodsmanApiTest` на `MockEngine`.

### Подключение из другого проекта

Координаты: `io.github.konstantinkhan:loodsman-client:0.1.0`. Варианты (описаны, в ходе работы не выполнялись):

- **Мультимодульный проект с этим репозиторием:** `include(":loodsman-client")` в `settings.gradle.kts` и
  `implementation(project(":loodsman-client"))`.
- **Composite build:** `includeBuild("путь/к/report-generator")` в `settings.gradle.kts` потребителя. Gradle подставит
  локальный проект вместо координат `io.github.konstantinkhan:loodsman-client`.
- **Локальная Maven-публикация:** выполнить `./gradlew :loodsman-client:publishToMavenLocal` в этом репозитории, в
  потребителе добавить `mavenLocal()` в `repositories` и объявить зависимость по координатам выше.

### Обязательно: `installLoodsman()` для своего HttpClient

Если потребитель создаёт `HttpClient` сам, он обязан вызвать `installLoodsman()`:

```kotlin
val client = HttpClient(CIO) { installLoodsman() }
```

Без неё не работают: `expectSuccess` и `HttpResponseValidator`, поэтому ответы с ошибкой не превращаются в
`LoodsmanApiException` и `isSessionExpired` не срабатывает, значит повторного логина нет; без `ContentNegotiation`
DTO не декодируются; без `HttpCookies` сессия не держится между запросами. `installLoodsman()` также включает
повторы GET ([Повторы запросов](#повторы-запросов)), `HttpTimeout` и логирование Ktor на уровне INFO.

### Зависимости

- `ktor-client-core` — `api`, типы `HttpClient` входят в публичный API.
- `ktor-client-cio` — `implementation`, попадает в runtime-classpath потребителя, потому что `loodsmanHttpClient()`
  строит клиент на CIO. Потребитель со своим engine (OkHttp, Java и т.д.) может исключить CIO из транзитивных
  зависимостей и не вызывать `loodsmanHttpClient()`. Исключение в Gradle:
  `implementation("io.github.konstantinkhan:loodsman-client:0.1.0") { exclude(group = "io.ktor", module = "ktor-client-cio") }`.
- `kotlinx-serialization-json` и `ktor-serialization-kotlinx-json` — `implementation`.
- Логирование: Ktor `Logging` пишет через SLF4J. Привязку (logback, slf4j-simple и т.д.) выбирает потребитель;
  без неё SLF4J выводит предупреждение о NOP-логгере. В `report-loodsman` привязка — logback.

## Авторизация

- Заголовок `web-loodsman-session`, **не** `Authorization`.
- Куки между запросами: `installLoodsman()` ставит `HttpCookies`. Без них сессия не держится.
- `POST /api/v4/Auth/login` → `{ sessionId }`.
- При 401/419 сессия истекла: `SessionHolder` сбрасывает `sessionId`, логинится заново и повторяет запрос один раз
  (`isSessionExpired`). Другие ошибки не повторяются.
- `logout()` закрывает сессию, если она открыта. `report-server` вызывает его при остановке.

## Свойства vs атрибуты — главная ловушка

Loodsman хранит данные об объекте в **двух не связанных источниках**:

- **Свойства** (properties) — `/api/v4/ObjectInfo/get-prop-objects`. Возвращает
  `product`, `type`, `version`, `state`. Дёшево, один объект = одна запись.
- **Атрибуты** (attributes) — `/api/v4/ObjectInfo/get-info-about-version-mode-3`.
  Возвращает список `[{name, value}]` (не keyed map — искать по `name` вручную).

Это разные API, разные данные, и **не всегда одно дублирует другое**.

### Правило ключевого атрибута (то, из-за чего был баг с "Attribute 'Наименование' is missing")

Поле `product` в свойствах — слот «ключевой атрибут», и что он означает, **зависит от типа объекта**. Ключ типа задаётся
`attrName` из `get-type-list` (см. «Метаданные: снимок»). Значение ключа лежит в `product`, а не в списке атрибутов
объекта. Подтверждено на сервере (2026-10-22):

| Тип объекта | `product` содержит | «Наименование» в списке атрибутов |
|---|---|---|
| Сборочный чертеж | Обозначение | Да |
| Комплекс | Обозначение | Да |
| Сборочная единица | Обозначение | Да |
| Деталь | Обозначение | Да |
| Комплект | Обозначение | Да |
| Стандартное изделие | полное обозначение (напр. «Подшипник 411 ГОСТ 520-2011») | Нет |
| Прочее изделие | полное обозначение | Нет |
| Материал по КД | полное обозначение | Нет |

Единое правило чтения атрибута `X` у объекта типа `T` (`readAttribute` в модуле `mapping`): если `X` строго, `==`, равно ключевому атрибуту `T`, значение берётся из `product`; иначе — из списка атрибутов
(`get-info-about-version-mode-3`). Пустое значение — отсутствует. Блока `identity` в YAML нет:
`designation` и `name` — обычные правила `attributes` (имена `Обозначение` и `Наименование`).

Следствия для восьми видов: `designation` берётся из `product` (через ключ), `name` — «Наименование» из списка.
У стандартных и прочих изделий и материалов «Наименование» нет, поэтому `attributes[Name]` = `AttributeValue.Empty`, а обозначение
остаётся в ключевом атрибуте (`attributes[Designation]`); спецификация переносит его в столбец «Наименование» (см. «Правила преобразования в спецификацию»).

Пустой `product` при наличии ключа → `NodeKey.Missing` и `attributes[Designation]` = `AttributeValue.Empty`. Тип без ключевого атрибута → `NodeKey.Missing`.
Ключ узла (`PdmNode.key`) — `NodeKey.Value(attribute, text)`: `attribute` — доменный ключ правила, чьё имя совпало с
ключевым атрибутом вида; если такого правила нет — `AttributeKey.Unmapped(имя ключевого атрибута)`.

Реализовано кодом и конфигом: ключевой атрибут задаёт тип объекта (`attrName`), `designation` и `name` — обычные правила
`attributes` в `loodsman-mapping.yaml`. Корень документа и дочерние объекты читаются одним кодом (`toDomain` и
`readAttribute`), поэтому правило одинаково для всех. Старый баг был в том, что правило реализовали для детей, а для корня забыли.

## `idType` в связях — это тип СВЯЗИ, не тип ОБЪЕКТА

`/api/v4/ObjectInfo/get-linked-objects-for-objects` возвращает список связей:

```
LinkedObjectDto(idLink → linkId, idChild → versionId, idType → linkTypeId, minQuantity, maxQuantity)
```

`idType` здесь — id из `/api/v4/MetaData/get-link-list` (тип **связи**: "Состоит из",
"Документация" и т.д.), а **не** id из `/api/v4/MetaData/get-type-list` (тип
**объекта**: Деталь/СЕ/Стандартное/...). Это два разных ID-пространства с разными
эндпоинтами.

Был баг: код брал `child.idType` (тип связи, значения вроде 60/62/64) и искал его в
карте, построенной из `get-type-list` (типы объектов). Числа иногда совпадали
случайно, из-за чего объект классифицировался как не-Деталь/СЕ и падал на
отсутствующем `Наименование`.

**Правильный источник типа объекта** — `prop.type` из `get-prop-objects` для
конкретного `idChild`. Он запрашивается в каждом уровне обхода, отдельный `get-type-list`
для этого не нужен.

## Виды объектов и связи

Маппинг названия вида Loodsman → `PdmNodeKind` задаёт секция `kinds` в YAML. Сравнение названий — строгое, правило (в) ниже.
Затем `PdmNode.toSpecificationData()` (`ProductNodeSpecification.kt`) раскладывает объекты состава по видам.
Для «Документации» обычной и групповой спецификаций сначала смотрим связь: ниже таблица показывает типичное использование
видов, а общие правила отбора по связи «Документы» описаны после неё.

| Тип Loodsman | `PdmNodeKind` | Раздел спецификации |
|---|---|---|
| Сборочный чертеж | `AssemblyDrawing` (id `ASSEMBLY_DRAWING`) | Документация по «Документы» |
| Спецификация | `Specification` (id `SPECIFICATION`) | Исключается из документации по прямой связи «Документы»; у дочерней СЕ — источник формата |
| Чертеж детали | `DetailDrawing` (id `DETAIL_DRAWING`) | Документация по «Документы» отчётной СЕ; у дочерней детали — источник формата |
| 3D-модель детали | `Unmapped("3D-модель детали")` при `onUnmapped.kind: KEEP` | Документация, если связана через «Документы» с деталью прямого состава |
| Комплекс | `Complex` | — (раздела нет, пропускается) |
| Сборочная единица | `Assembly` | Сборочные единицы (`assemblies`) |
| Деталь | `Part` | Детали (`parts`) |
| Стандартное изделие | `Standard` | Стандартные изделия (`standards`) |
| Прочее изделие | `Other` | Прочие изделия (`others`) |
| Материал по КД | `Material` | Материалы (`materials`) |
| Форма материала | `MaterialForm` (id `MATERIAL_FORM`) | Материалы (`materials`) через материал по «Изготавливается из ...» (см. ниже) |
| Комплект | `Kit` | Комплекты (`kits`), если есть Спецификация и нет назначения; с назначением — примечание в хвосте таблицы; без обоих — блок состава комплекта в разделе «Комплекты» (состав дозапрашивается, см. ниже) |
| Комплект документов | `DocumentSet` (`DOCUMENT_SET`) | Строка раздела «Комплекты» (`kits`), если по «Документы» есть ведомость; без ведомости не выводится и не сравнивается в исполнениях; с непустым «Назначением комплекта» (связь «Состоит из ...») — примечание в хвосте таблицы, без ведомости |
| Ведомость эксплуатационных документов | `OperationalDocumentsList` (`OPERATIONAL_DOCUMENTS_LIST`) | Источник строки комплекта документов: обозначение, «Наименование изделия», «Формат»; сама в разделы не выводится |

Связи: `relations` в YAML — список правил («Состоит из ...» → `COMPOSITION`, «Документы» → `DOCUMENT`,
«Технологическая ДСЕ для» → `TECHNOLOGICAL_PART`; правила — в [«Правила связей»](#правила-связей-relations)). Состав идёт по `COMPOSITION`,
документация обычной и групповой спецификаций — по прямым связям `DOCUMENT` отчётной сборочной единицы и её исполнений
(«Документы», id 1 на проверенном сервере), за исключением прямых «Спецификаций». Дополнительно берутся документы вида
«3D-модель детали» по связям `DOCUMENT` деталей в прямом составе. Этот вид можно не добавлять в `kinds`: при
`onUnmapped.kind: KEEP` он определяется как `Unmapped("3D-модель детали")`, поэтому его наличие не обязательно при старте.
Повторные модели удаляются по `PdmNodeId`. Остальные прямые документы сохраняют прежний отбор; объекты без обозначения и
наименования исключаются. Опциональный атрибут «Код документа» используется для общей сортировки строк
[документации](specification-table-format.md#порядок-строк-внутри-секции).
В блоках комплектов обычной спецификации по-прежнему выводятся только сборочные чертежи. В
[групповой спецификации](group-specification.md#документация) общий список документов всех исполнений объединяется по ID.
Количество у документации не нужно. `TECHNOLOGICAL_PART` в спецификацию не попадает (`ProductNodeSpecification` его не выводит).

**Форма материала и «Изготавливается из ...».** Форма (`MaterialForm`) входит в состав сборочной единицы по `COMPOSITION`
(связь «Состоит из ...», у неё нет атрибутов «Позиция» и «Примечание»). Её материал читается по `MADE_FROM`
(`Relation.MadeFrom`, `MadeFromUsage`): правило `link: "Изготавливается из ..."`, `direction` FORWARD, `from: [Форма материала]`.
Правило `from` ограничивает чтение: по другим видам эта связь не раскрывается. `MADE_FROM` не входит в `requiredRelations`,
поэтому его отсутствие в метаданных ошибкой не считается, но правило с неизвестным именем связи валидатор отклонит.
В запросе спецификации (`specificationQuery`) `MadeFrom` стоит в `relations`, без своего `relationDepth`: форма на уровне 1
(предел состава = 1), её связь «Изготавливается из ...» раскрывается до уровня 2 общим `depth = 2`. Материал попадает
в `MadeFromUsage.target` формы с атрибутами «Обозначение» и «Наименование». Связь материала (положение, количество,
единица, примечание) берётся с внешней связи «Состоит из ...» формы, а не с «Изготавливается из ...».

Обозначение стандартных и прочих изделий в столбец «Обозначение» берётся из отдельного атрибута Loodsman «Обозначение
изделия» (правило `productDesignation` с `byKind: {STANDARD, OTHER}`); «Обозначение» (ключевой атрибут, `product`) идёт в
столбец «Наименование». Список атрибутов объекта (`get-info-about-version-mode-3`) читается только по необходимости
(см. «Что попадает в PdmNode и Usage»).

> **Подтверждено на сервере (2026-11-09).** Атрибут «Обозначение изделия» есть в `get-attribute-list-2` (id 276); так же
> подтверждены остальные атрибуты из `loodsman-mapping.yaml` (в том числе «Наименование изделия», «Вид материала по ЕСКД»,
> «Обозначение стандарта», «Вид изделия», «Типоразмер», «Зона», «Способ применения», «Назначение комплекта»).
> Не подтверждено: принадлежность атрибута конкретному типу («Стандартное изделие», «Прочее изделие») — список атрибутов
> глобальный. Если атрибута нет в списке, `MappingConfigValidator` упадёт при старте с
> `attribute '...' not found in Loodsman`: это и есть проверка.

## Прочее

- Batch-эндпоинты атрибутов (`/objects/by-ids/attributes/...`) возвращают
  `isSuccess=false` — не работают, не использовать. Только single-object запросы
  по одному `idVersion`/`idChild` за раз.
- `get-info-about-version-mode-3` отдаёт атрибуты списком `[{name, value}]`, не
  keyed map — собирать через `associateBy { it.name }` самим.

## Правила преобразования в спецификацию

Правила, которые определяют, что попадает в спецификацию и как. Код: `LoodsmanProductStructureClient`
(загрузка), `ProductNodeSpecification.kt` (`reports/specification`), `mapping/KindMapper.kt` (сравнение названий).
Пример для тестов: `SpecificationPipelineTest` (report-loodsman) фиксирует эти правила.

**(а) Количество.** Источник — поля связи `minQuantity` / `maxQuantity` (`link.fields`), не текстовый атрибут
«Количество». Правило в `TreeAssembler.quantityOf`:

- оба `null` → `Quantity.Missing`;
- ровно одно `null` → `LoodsmanApiException` (половина диапазона — ошибка данных Loodsman);
- `min == max` → `Quantity.Exact`;
- иначе `Quantity.Range`.

В обычной спецификации `Exact` выводится в «Кол.» или, для членов допускаемой замены, в «Примечание»; `Range` даёт
максимум в «Кол.» и примечание `Наиб. кол.` без числа (см. [правила вывода](specification-table-format.md)).
`Missing` — `SpecificationDataException`. У документации ячейка количества всегда пустая.

**(а2) Позиция.** Источник — атрибут связи «Позиция» по правилу `link.attributes.position`. Правило есть, а значения
нет — `Field.Missing` → позиция пустая. Значение в `Field.NotLoaded` в пайплайне не попадает (отсутствие правила или
значения — не ошибка загрузки). Позиция только выводится, порядок строк внутри раздела от неё не зависит — правила порядка в
[specification-table-format.md](specification-table-format.md).

**(а3) Формат и примечания.** Формат сборочной единицы — из документов самой сборочной единицы (первый «Спецификация»
с непустым «Формат»), детали — из «Чертёж детали». Для этого `specificationQuery` читает документы детей корня:
`depth = 2`, состав раскрывается только до детей корня (`relationDepth = {Composition: 1}`), `Format` — атрибут
документа, `Note` — атрибут связи состава. Примечание состава — `LinkAttributeKey.Note`, зона — `LinkAttributeKey.Zone` (атрибут связи «Зона», relation COMPOSITION) из `CompositionUsage.attributes`.
Способ применения — `LinkAttributeKey.ApplicationMethod` (атрибут связи «Способ применения», relation COMPOSITION, ключ `applicationMethod`
в `link.attributes`): читается для членов производственных групп замен, см. [specification-table-format.md](specification-table-format.md) («Производственные группы»).
Назначение комплекта — `LinkAttributeKey.KitPurpose` (атрибут связи «Назначение комплекта», relation COMPOSITION, ключ `kitPurpose`):
комплект с непустым значением не выводится в разделах, а даёт примечание в хвосте таблицы (см. [specification-table-format.md](specification-table-format.md#хвост-таблицы-примечания-комплектов)).
Тот же атрибут читается и для комплекта документов (`DocumentSet`) в связи «Состоит из ...»: `specificationQuery` запрашивает
его для всех связей состава, маппинг — один ключ `kitPurpose` без ограничения по виду узла. Допущение, не проверенное на
живом Loodsman: что атрибут «Назначение комплекта» действительно есть у связи «Состоит из ...» к комплекту документов
(тройка с комплектом документов на сервере не сверялась; в тестах значение задаётся вручную).
Количество комплекта документов — обычное количество связи «Состоит из ...» (`CompositionUsage.quantity`, `quantityOf()`), отдельного
атрибута связи нет: строка раздела «Комплекты» и ключ сравнения исполнений берут его из связи (см. [specification-table-format.md](specification-table-format.md#комплекты-документов)).
Сверка с живым Loodsman (read-only): типы «Комплект документов» (id 16) и «Ведомость эксплуатационных документов» (id 107) есть;
ключевой атрибут «Обозначение»; у ведомости в глобальном списке есть «Обозначение», «Наименование изделия», «Формат»;
связь «Документы» от комплекта документов к ведомости есть.

**Дозапрос состава комплектов.** Запрос дерева спецификации (`specificationQuery`) раскрывает состав на один уровень, поэтому
состав комплекта в дереве корня и исполнений не приходит (документы комплекта приходят). Для каждого комплекта без
назначения и без документа «Спецификация» (в корне и в каждом исполнении) `loadSpecificationStructure`
(`reports/specification/SpecificationQuery.kt`) читает его отдельно: `specificationQuery(kitId, variants = false)` через
`loadTrees` в той же сессии (`loadSession`). Комплект, общий для нескольких исполнений, читается один раз. Прочитанный узел
подставляется копией в `CompositionUsage.target` узла комплекта. Состав комплекта внутри комплекта не читается.
Вывод блоков — [specification-table-format.md](specification-table-format.md#блоки-комплектов-без-спецификации).
Правила записи в колонки «Формат» и «Примечание» (сложный формат `*)`, единица материала первой строкой) — в
[specification-table-format.md](specification-table-format.md#правила-формата-и-примечаний-спецификации).

**(б) Материал.** У материала обозначение (`AttributeKey.Designation`, ключевой атрибут) берётся из `product` (свойство `PRODUCT`),
наименование (`AttributeKey.Name`) — из атрибута «Наименование» (`byKind` для материала нет). В спецификации обозначение **выводится в столбец «Наименование»**,
столбец обозначения пуст. Правило отчёта живёт в конвертере `PdmNode.toSpecificationData()`, а не в маппинге: маппинг отдаёт
доменную модель как есть. Без обозначения у материала — `SpecificationDataException`. Единица измерения только у
материалов в колонке примечаний — [specification-table-format.md](specification-table-format.md).

**(б2) Стандартное и прочее изделие.** Обозначение (`AttributeKey.Designation`, ключевой атрибут, полное обозначение из `product`)
выводится в столбец «Наименование», а обозначение из атрибута «Обозначение изделия» (`AttributeKey.ProductDesignation`,
правило `productDesignation`) — в столбец «Обозначение». Нет «Обозначения изделия» — столбец пуст (ошибки нет); нет или не
загружено «Обозначение» — `SpecificationDataException`. Прежнее правило «наименование из атрибута «Наименование» имеет приоритет»
снято: у этих видов «Наименование» в Loodsman отсутствует. Для остальных видов правило (б) не меняется. Код: `standardDesignationAndName()`.

**(в) Названия строго.** `KindMapper` ищет вид точным совпадением `config.kinds[имя]`: регистр, `ё` и пробелы важны.
Нормализации (lowercase, `ё` → `е`, схлопывание пробелов) нет. Расхождение имени ловит валидация на старте: ошибка
перечисляет доступные имена из Loodsman.

**(б3) Материал через форму.** Форма материала (`MaterialForm`) выводится в раздел «Материалы» по материалу из первого
`MadeFromUsage` формы с видом `Material` (если их несколько, берётся первый). Наименование и обозначение — с узла материала
(через `designationAndName()`), позиция, количество, единица и примечание — с внешней связи формы. Форма без материала
(нет `MadeFromUsage` с видом `Material`) — `SpecificationDataException` с id формы. Код: `materialNode()` в `ProductNodeSpecification.kt`.

**(г) Неизвестные виды.** `PdmNodeKind.Unmapped` (политика `onUnmapped.kind: KEEP` сохраняет такой вид в домене) не
попадает в разделы состава, но может попасть в «Документацию» обычной и групповой спецификаций по связи «Документы».
Связи `UnmappedUsage` не выводятся. Узел с неизвестным видом при `KEEP` остаётся в дереве, но его связи читаются только
по правилам, у которых тип узла входит в `from` (или `from` пуст). Состав («Состоит из ...») имеют
только «Сборочная единица» и «Комплект», поэтому у узла вида вне `from` (например, «Деталь», «Технологическая деталь»)
состав не раскрывается. Если неизвестен вид самого корня, загрузка падает
`LoodsmanApiException` (`Root object ... has unmapped type`).

**(д) Исполнения и переменные данные.** Исполнения корня (`VariantUsage`, связь «Исполнения») — это тот же изделие в другом
исполнении. Элемент состава **общий**, если он есть во **всех** исполнениях, включая основное, с тем же ID объекта и тем же
количеством (`Quantity`). Общие элементы остаются в основной спецификации. Остальные убираются из неё и печатаются в
разделе «Переменные данные для исполнений» под каждым исполнением, где элемент есть; уникальные элементы основного исполнения
— под обозначением корня (первым блоком). Исполнение без уникальных элементов в раздел не попадает. Документация сравнивается
по ID объекта (количества нет). Код: `toSpecificationData()`, `ProductNodeSpecification.kt`; формат раздела — в
[specification-table-format.md](specification-table-format.md#переменные-данные-для-исполнений).

**Корень документа.** Без обозначения — `SpecificationDataException`. Без наименования вместо него выводится
обозначение.

**Источник значений.** Спецификация читает обозначение, наименование и формат из `PdmNode.attributes` (запрос
`specificationQuery` просит эти ключи; примечание состава — атрибут связи `note`): `Text` → значение, `Empty` → отсутствует,
ключа нет → «не загружено». В «Документации» сборочной единицы объекты без обоих обозначения и наименования пропускаются.
У `PdmNode` нет полей `designation`/`name`: читается только `attributes`.

## Конфиг маппинга и PdmNodeStructureClient

`LoodsmanProductStructureClient(api, mapping, concurrency = DEFAULT_CONCURRENCY, metadata)` — адаптер, реализующий интерфейс `PdmNodeStructureClient`
из `report-domain` (`loadTree(StructureQuery): PdmNode`). Возвращает дерево состава изделия в доменной модели
(`PdmNode` + `Usage`), не зависящей от словаря Loodsman. Соответствие названий типов, связей и атрибутов PDM
моделям задаётся конфигом маппинга, а не кодом. Конструктор `internal`, без значения по умолчанию для `mapping`:
создать клиент с непроверенным маппингом снаружи модуля нельзя. Собирает его только `LoodsmanContext.bootstrap`.

## LoodsmanContext: сборка и fail-fast

`LoodsmanContext` (`report-loodsman`) — единственная точка сборки Loodsman-компонентов для приложения: свойства
`client: PdmNodeStructureClient` и `metadata: MetadataCache`. Конструктор закрытый, экземпляр создаётся только через
`LoodsmanContext.bootstrap(api, mapping)`:

1. создаёт `MetadataCache(api) { MappingConfigValidator.validate(mapping, it) }`;
2. вызывает `initialize()`: загрузка снимка и семантическая проверка маппинга;
3. собирает `LoodsmanProductStructureClient(api, mapping, metadata = cache)`.

Гарантии: если метаданные не загрузились или маппинг не совпал с Loodsman, `bootstrap` падает с сообщением, где перечислены
все ошибки проверки (`Metadata validation failed: ...`). Контекст с непроверенным маппингом получить нельзя.
`mapping` передаётся явно: `bootstrap` не читает YAML сам. Загрузка — в вызывающем коде (`report-server` в `Main.kt`:
`MappingConfigLoader.load()`, структурная проверка, затем `bootstrap`).

### Структура YAML конфига маппинга

Ресурс `report-loodsman/src/main/resources/loodsman-mapping.yaml` (актуальная версия, полный файл):

```yaml
kinds:                      # имя типа в PDM -> id вида (точное совпадение, см. правило (в))
  Деталь: PART
  Сборочная единица: ASSEMBLY
  Сборочный чертеж: ASSEMBLY_DRAWING
  Комплекс: COMPLEX
  Стандартное изделие: STANDARD
  Прочее изделие: OTHER
  Материал по КД: MATERIAL
  Комплект: KIT
  Спецификация: SPECIFICATION
  Чертеж детали: DETAIL_DRAWING
  Форма материала: MATERIAL_FORM
  Комплект документов: DOCUMENT_SET
  Ведомость эксплуатационных документов: OPERATIONAL_DOCUMENTS_LIST

relations:                  # правила связей: список (см. «Правила связей»)
  - link: "Состоит из ..."  # прямое имя типа связи в Loodsman
    as: COMPOSITION         # смысл в домене (Relation)
    from: [Сборочная единица, Комплект]
  - link: "Документы"
    as: DOCUMENT
    from: [Сборочная единица, Деталь, Прочее изделие, Комплект, Комплект документов]
  - link: "Технологическая ДСЕ для"
    direction: INVERSE      # по умолчанию FORWARD
    from: [Деталь]          # с каких типов узлов читать; пусто — любые
    as: TECHNOLOGICAL_PART
  - link: "Изготавливается из ..."
    as: MADE_FROM
    from: [Форма материала]

requiredRelations:          # смыслы из relations (поле as), которые должны существовать в метаданных PDM, иначе LoodsmanApiException
  - COMPOSITION
  - DOCUMENT

attributes:                 # атрибуты узла: id ключа модели -> имя атрибута в PDM
  designation:              # обозначение: для типа с ключом «Обозначение» читается из product
  customerIndex:            # индекс заказчика корня: для всех видов; в отчёте только у корня (основная надпись с представителем)
    name: Индекс заказчика
    optional: true          # атрибута может не быть на сервере Loodsman: см. «Необязательные атрибуты» ниже
    name: Обозначение
  name:
    name: Наименование
    byKind:                 # у ведомости эксплуатационных документов наименование другое
      OPERATIONAL_DOCUMENTS_LIST: Наименование изделия
  productDesignation:       # обозначение изделия: только стандартные и прочие изделия, для остальных видов правила нет
    byKind:
      STANDARD: Обозначение изделия
      OTHER: Обозначение изделия
  mass:
    name: Масса
  companyName:              # атрибут есть только у сборочных единиц и деталей: общего name нет
    byKind:
      ASSEMBLY: Наименование предприятия
      PART: Наименование предприятия
  format:                   # формат есть только у спецификации, чертежа детали и сборочного чертежа: общего name нет
    byKind:
      SPECIFICATION: Формат
      DETAIL_DRAWING: Формат
      ASSEMBLY_DRAWING: Формат
      OPERATIONAL_DOCUMENTS_LIST: Формат
  materialKind:             # атрибуты порядка строк спецификации: только для видов из byKind, для остальных значение Empty
    byKind:
      MATERIAL: Вид материала по ЕСКД
  standardDesignation:
    byKind:
      STANDARD: Обозначение стандарта
      OTHER: Обозначение стандарта
  productVariety:
    byKind:
      STANDARD: Вид изделия
      OTHER: Вид изделия
  sizeType:
    byKind:
      STANDARD: Типоразмер
      OTHER: Типоразмер

**Необязательные атрибуты (`optional: true`).** Атрибут может отсутствовать в метаданных конкретного сервера Loodsman.
- Проверка маппинга (`MappingConfigValidator.validate`) не даёт ошибку, если имени нет среди метаданных; обязательные атрибуты проверяются как раньше.
- При старте (`LoodsmanContext.bootstrap`) для каждого отсутствующего optional-атрибута пишется одно предупреждение (`optionalMissing`).
- Запрос атрибутов (`AttributeRequests.attributeRequest`, `availableNames`) такой атрибут не запрашивает; значение узла — NotLoaded.
  Отчёт трактует это как отсутствие: `PdmNode.customerIndex()` даёт null, нижняя ячейка остаётся пустой, отчёт не падает.
- Сейчас `optional: true` стоит только у `customerIndex` («Индекс заказчика»): на сервере без этого атрибута сервис стартует.

properties:                 # поля узла из свойств объекта (get-prop-objects): PRODUCT, VERSION, STATE, TYPE
  version: VERSION
  state: STATE

link:
  fields:                   # поля связи из списка связей (get-linked-objects-for-objects)
    quantityMin: MIN_QUANTITY   # числовые: MIN_QUANTITY, MAX_QUANTITY
    quantityMax: MAX_QUANTITY
    unit: UNIT                  # текстовое: UNIT
  attributes:               # атрибуты связей модели: id ключа модели -> список правил
    position:               # встроенный: без запроса из query (COMPOSITION), попадает в CompositionUsage.position
      - relation: COMPOSITION
        name: Позиция
    note:
      - relation: COMPOSITION
        name: Примечание
    applicationMethod:
      - relation: COMPOSITION
        name: Способ применения
    kitPurpose:
      - relation: COMPOSITION
        name: Назначение комплекта

onUnmapped:
  kind: KEEP
  relation: SKIP
```

**`designation`, `name`** — обычные правила `attributes` (ключи `Registries.attributeKeys`). Чтение — через
`readAttribute` с учётом ключевого атрибута вида (см. «Правило ключевого атрибута»). Блока `identity` нет.

**`attributes`** — узловые атрибуты модели. Каждый ключ (`mass`, `companyName`) обязан быть в `Registries.attributeKeys`.
Правило содержит:
- `name` — имя атрибута в PDM по умолчанию;
- `byKind` — переопределение имени для отдельных видов (id вида -> имя).

Должен быть задан `name` или непустой `byKind`. Если для вида имени нет, значение узла — `AttributeValue.Empty`.

**`link.attributes`** — атрибуты связей модели (ключи `position`, `note` обязаны быть в `Registries.linkAttributeKeys`).
Для каждого ключа — список правил:
- `relation` — id отношения (обязателен);
- `parent`, `child` — множества id видов родителя/ребёнка (пусто = для всех);
- `name` — имя атрибута связи в PDM.

Ключ `position` встроенный: в `StructureQuery.linkAttributes` его указывать нельзя — `LoodsmanApiException`.
Он не запрашивается, а вычисляется при сборке дерева: только для COMPOSITION, по правилу пары видов; значение
ищется среди атрибутов связи и проецируется в типизированное поле `CompositionUsage.position` (в
`Usage.attributes` не дублируется). Нет правила под пару видов или значения → `Field.Missing`; отдельного запроса
ради позиции нет — она читается из тех же `get-link-attributes`, что и остальные атрибуты связи.
Остальные ключи (`note`) загружаются только по запросу. Правило выбирается по специфичности:
оба селектора (3) > только `child` (2) > только `parent` (1) > без селекторов (0). Пересечение одинаково специфичных
правил — ошибка валидации.

### Правила связей (`relations`)

`relations` — список правил. Поля правила:

- `link` — прямое имя типа связи в Loodsman (из `get-link-list`), сравнение строгое;
- `as` — смысл в домене (`Relation`): `COMPOSITION`, `DOCUMENT`, `TECHNOLOGICAL_PART`, `MADE_FROM`, `VARIANT`. Домен направления не знает;
- `direction` — `FORWARD` (по умолчанию) или `INVERSE`. От него зависит параметр `inverse` запроса `linkedObjects`;
- `from` — имена типов Loodsman, с узлов которых читается связь; пусто — любые типы.

Одно имя `link` может быть в двух правилах с разными направлениями. Правила с одинаковыми `link` и `direction`
не должны пересекаться по `from` (пустой `from` пересекается со всем); это проверяет `MappingConfig.validate()`.
Старый формат (map «имя связи: ID») не поддерживается.

**Обход по направлению.** `LinkLoader` для каждого раскрываемого узла выбирает правила, подходящие по его типу (`from`),
группирует их по направлению и делает один запрос `linkedObjects` на группу. Правило, не подошедшее по `from`,
отсеивается до запроса: узел без подходящих правил не получает ни одного вызова `linkedObjects`.

**Фильтр `from`.** Правило применяется только к узлам, чей тип входит в `from`. Узлы вида вне `from` состав
(и любую другую связь с непустым `from`) не раскрывают, даже если политика `onUnmapped.kind: KEEP` оставила их в дереве.
В частности, у «Деталь» и «Технологическая деталь» состава нет: в `from` связи «Состоит из ...» только
«Сборочная единица» и «Комплект».

**Цена ошибки в `from` — тихая.** Дети типов вне списка не загружаются и в `usages` не попадают без единой ошибки.
Пример: `from: [Сборочная единица]` на `COMPOSITION` отсекал бы состав комплектов (сейчас в `from` добавлен «Комплект»;
комплексы и тех. ДСЕ отсечены), а заодно
лишает обход рёбер, через которые раньше находились циклы. Поэтому `from` сужают, только когда типы-носители связи
заведомо известны; типовой случай — `from` на `DOCUMENT` (документы держат сборочные единицы и детали, а запрос
документов у документов — почти всегда пустой). Валидатор проверяет каждый тип из `from`: существование в
метаданных и допустимость направления по `types-links`.
Факт, проверенный на живом Loodsman: при `inverse=true` для объекта X ответ содержит записи с `idParent` = X и
`idChild` = сосед на другом конце связи. Поэтому обход и `TreeAssembler` читают `idChild` как цель и для `INVERSE`:
`Usage.target` — связанный узел; для `INVERSE` это не потомок, а сосед.

Пример: связь id 11 «Технологическая ДСЕ для» (обратное имя «Технологическая ДСЕ»). В самой связи технологическая
деталь (тип 44) — родитель, деталь (тип 60) — ребёнок. От детали связь читается `direction: INVERSE`, `from: [Деталь]`:
в ответе `idParent` = деталь, `idChild` = технологическая деталь. Поэтому в `from` указывается тип детали (60).

**Ограничение.** `types-links` (см. «Метаданные: снимок») не защищает от подъёма по вложенности однотипных узлов:
технологическая сборка 65 ↔ 65 имеет и прямое (1), и обратное (-1) направление. Поэтому `from` задаётся вручную.

**Исполнения (`VARIANT`).** Связь «Исполнения», id 7 (обратное имя «Базовое исполнение»). Правило:
`link: "Исполнения"`, `as: VARIANT`, `direction` FORWARD (от основного исполнения к остальным), `from: [Сборочная единица]`.
`from` подтверждён на живом сервере (2026-11-09): в `types-links` для связи 7 тип «Сборочная единица» (id 59) имеет
направление 1 (пара 59 → 59; есть и -1, а также 59 → 65 с -1), валидатор на старте проходит. Так же направление 1
по связи 7 есть у «Комплекс» (58) и «Комплект» (61), но в `from` они не включены. Если валидатор на старте укажет на `from`,
поправить его по строке `types-links` (direction 1 или 0 для пары тип → связь 7).
В `specificationQuery` связь читается на первом уровне (`relationDepth: {Variant: 1}`): исполнения корня с их документами.
Состав каждого исполнения одним запросом состава не читается (предел `Composition: 1` относится ко всему дереву), поэтому
`loadSpecificationStructure` (`reports/specification`) грузит состав каждого исполнения отдельным `loadTree` с тем же
`specificationQuery`, но без связи «Исполнения» (`specificationQuery(id, variants = false)`), и подставляет его в `VariantUsage`.

### Реестры (Registries)

`Registries` (`mapping/Registries.kt`) содержит словари известных видов, связей и ключей атрибутов:

```kotlin
Registries.itemKinds          // ASSEMBLY, PART, STANDARD, OTHER, MATERIAL, ASSEMBLY_DRAWING, COMPLEX, KIT
Registries.relations          // COMPOSITION, DOCUMENT, TECHNOLOGICAL_PART, MADE_FROM, VARIANT
Registries.attributeKeys      // mass, companyName, designation, productDesignation, name, format, materialKind, standardDesignation, productVariety, sizeType, customerIndex
Registries.linkAttributeKeys  // position, note
```

`MappingConfig.validate()` проверяет, что все ключи в конфиге существуют в реестрах, и что правила каждого ключа
`link.attributes` (включая `position`) не пересекаются по селекторам одинаковой специфичности.

### Политика Unmapped

```yaml
onUnmapped:
  kind: KEEP      # или SKIP, FAIL
  relation: SKIP  # или KEEP, FAIL
```

- **KEEP** — неизвестный тип сохраняется как `PdmNodeKind.Unmapped`; связи узла читаются только по правилам с пустым `from`
  (тип неизвестного узла не может входить в `from`).
- **SKIP** — объект неизвестного типа пропускается (ребёнок не появляется в `usages`). Если неизвестен тип
  самого корня — `LoodsmanApiException`.
- **FAIL** — исключение при неизвестном типе.

Политика `onUnmapped.kind` применяется к видам объектов. Правила связей при загрузке берутся только из `relations`
конфига для отношений из `StructureQuery.relations`. Запрос `Relation.Unmapped` в загрузке не поддерживается:
`LoodsmanApiException` (`Relation ... is not configured in mapping`). Поэтому `onUnmapped.relation` при обходе не
применяется: связи, не описанные в `relations`, не читаются.

### Загрузка конфига

```kotlin
val config = MappingConfigLoader.load()  // LOODSMAN_MAPPING_FILE env или classpath:/loodsman-mapping.yaml
val config = MappingConfigLoader.parse(yamlText)  // из строки
```

Разбор YAML использует полиморфизм по свойству `type` (Kaml `PolymorphismStyle.Property`).

Проверка конфига идёт в две фазы:

1. **Структурная** — при загрузке (`MappingConfigLoader.parse` → `MappingConfig.validate()`): реестры, `link.fields`,
   дубликаты правил связей. Не требует связи с Loodsman.
2. **Семантическая** — против снимка метаданных: `MappingConfigValidator.validate(config, snapshot): List<String>`.
   Собирает все ошибки сразу, не бросает исключений. Формат сообщения: `<путь в конфиге>: <что не так>`, например
   `kinds: type 'X' not found in Loodsman`. Проверяется:
   - ключи `kinds` — среди типов объектов снимка; у каждого типа есть ключевой атрибут, и он среди атрибутов Loodsman
     (`kinds: type 'X' has no key attribute in Loodsman`, `kinds: key attribute 'K' of type 'X' not found among Loodsman attributes`);
   - `relations`: `link` каждого правила — среди связей снимка; каждый тип из `from` — среди типов объектов;
     направление правила допустимо по `types-links` для каждого типа из `from`: `FORWARD` требует `1` или `0`,
     `INVERSE` требует `-1` или `0` (`linkDirections(тип, id связи)`);
   - каждый элемент `requiredRelations` — хотя бы одно имя связи из `relations` (поле `link`) найдено в снимке;
   - атрибуты: `attributes.*.name` и `attributes.*.byKind`, `link.attributes.*[].name`.

   Не проверяются: доменные реестры, `PropField`, `LinkField`, `onUnmapped`, `properties`.

   Фаза 2 подключена в `LoodsmanContext.bootstrap` (см. [выше](#loodsmancontext-сборка-и-fail-fast)):
   `initialize()` падает на старте, `refresh()` возвращает `Failed` и оставляет старый снимок.

### Правила сравнения имён

- **Сравнение строгое, без модификаций.** Имена типов объектов, связей и атрибутов, значения из Loodsman и ключи yaml
  сравниваются через `==` как есть: без `lowercase`, замены `ё` → `е`, схлопывания пробелов и без `trim`. Регистр,
  `ё` и пробелы важны с обеих сторон. Проверки на пустоту (пустая строка, `null`) сохраняются.
- **Ошибка валидации перечисляет доступные имена.** Если тип, связь или `requiredRelations` не найдены, сообщение
  содержит отсортированный список имён из Loodsman (`Available: ...`), чтобы пользователь скопировал точное имя.

### Устройство клиента

`LoodsmanProductStructureClient` — фасад: `loadTree` проверяет запрос, ведёт обход по уровням и проверяет корень;
`loadNode` читает один узел. Остальное — `internal` классы пакета `dev.reportgenerator.loodsman`:

- `AttributeRequests` — правила атрибутов (`ruleOf`), ключевой атрибут вида, `AttributeRequest` для вида.
- `NodeLoader` — свойства и атрибуты объектов: `loadNodes` пачками по 100, `loadNode` для одного узла, `toPdmNode`.
- `LinkLoader` — связи уровня по правилам `relations`: правила отбираются по типу узла (`from`), группируются по направлению;
  запросы `get-linked-objects-for-objects` идут пачками по `LINKS_BATCH_SIZE` = 100 объектов на группу (см. «Сессия загрузки»).
- `LinkAttributeLoader` — атрибуты связей, правило позиции (`positionRuleOf`), ключи связей в реестре (`linkAttributeIdOf`).
- `TreeAssembler` — рекурсивная сборка `PdmNode` с `usages`, атрибуты связей, `quantityOf`.
- `Limiter` — параллельные вызовы с лимитом `concurrency`; один семафор на всю загрузку (`LoadSession`), а не на каждый вызов.
- `LoadSession` и `Memo` — кэш ответов и общий лимит на время одной загрузки (см. «Сессия загрузки»).
- `StructureModels.kt` — `TraversalState` (узлы и связи обхода), `LoadedNode`, `Link`, `LinkAttributesData`.

### Сессия загрузки: кэш, общий лимит, несколько деревьев

Общий контекст — `LoadSession` (`internal`): на время одного вызова загрузки он держит один `Limiter` и кэш ответов Loodsman.
Нигде не живёт дольше сессии: два вызова `loadTree` подряд не делят кэш, каждый открывает свою сессию.

- **Кэш по ключу** (`Memo`): свойства — по id объекта (`get-prop-objects`); атрибуты объекта (`get-info-about-version-mode-3`) —
  по паре «id объекта + запрошенный набор атрибутов» (`AttributesKey`); связи — по «id объекта + отсортированные id типов связей
  + направление» (`LinksKey`); атрибуты связи — по id связи; группы замен — по id объекта. Документы отдельного кэша нет:
  документ — обычный узел, его свойства и связи лежат в тех же ключах.
- **Дедупликация в полёте.** Ключ, который уже грузится, не грузится второй раз: второй вызывающий ждёт тот же `Deferred`.
  Загрузка идёт в scope сессии, а не в контексте вызывающего: отмена одного вызывающего не ломает ждущих. Ошибка не кэшируется:
  запись удаляется, ждущие получают ту же `LoodsmanApiException` с тем же текстом.
- **Общий лимит.** `concurrency` (`DEFAULT_CONCURRENCY = 24`) действует на все запросы сессии вместе, а не на каждое дерево.
  Разрешение держится только на время одного HTTP-запроса; внутри лимита кэш не ждут, поэтому взаимной блокировки нет.
- **`loadTrees(queries)`** грузит деревья параллельно в одной сессии, результат в порядке входа. Сбой одного дерева отменяет
  остальные и пробрасывает его ошибку. `loadTree(query)` — то же для одного запроса.
- **`loadSession { ... }`** открывает сессию явно: вызовы `loadTree` / `loadTrees` внутри делят кэш и лимит. Вложенный
  `loadSession` использует уже открытую сессию. Незавершённые запросы сессии отменяются при выходе из блока.
- **Пакетные связи.** `get-linked-objects-for-objects` принимает список `objectsIds` через запятую. Клиент шлёт пачки
  до `LINKS_BATCH_SIZE` = 100 объектов с одинаковыми типами связей и направлением. Ответ раскладывается по `idParent`
  (всегда = запрошенный объект), порядок связей внутри родителя — как в ответе. Объект без связей получает пустой список.
  Размер 100 взят по аналогии с `get-prop-objects` и не проверялся на живом сервере: при проблемах уменьшить константу.
  Свойства (`get-prop-objects`) по-прежнему идут пачками по 100 и по одной пачке за раз.
- **Спецификация** (`loadSpecificationStructure`) = `loadTreeWithVariants(specificationQuery(root))`. Метод интерфейса
  `PdmNodeStructureClient`: дефолт — корень, затем `loadTrees` исполнений (последовательно, эталон). `LoodsmanProductStructureClient`
  переопределяет его: корень (`loadTreeIn`) и исполнения стартуют параллельно в одной `loadSession`.
  Id исполнений берутся из `variantIdsOf`: один `get-linked-objects-for-objects` по связи «Исполнения» корня и свойства
  детей (для отбора по виду, как в `TreeAssembler`). Это +1 запрос связей и +1 пачка `get-prop-objects` на спецификацию.
  Связь исполнений корня читается дважды: ключ кэша связей включает весь набор типов прямой группы, поэтому запрос корня
  с «Состоит из» и «Документы» кэш не отдаёт. Общие дети корня и исполнений читаются один раз (кэш и in-flight dedupe).
  Тесты: `ParallelStructureLoadTest`, `LoadSessionTest`.

**Оценка запросов.** Для дерева с `U` уникальными узлами на уровне: свойства — ⌈U_уровня/100⌉ вызовов; связи — по одному
вызову на группу (тип связей + направление) на каждые 100 раскрываемых узлов; атрибуты — по одному на узел с запросом атрибутов.
Для спецификации с `V` исполнениями общий кэш заменяет прежнее «корень + V полных деревьев с повторным чтением общих узлов»
на «каждый уникальный узел — один раз». Точное число зависит от структуры; проверяется счётчиками в `LoadSessionTest`.

### Атрибуты связей: пачки

Атрибуты связей читаются пачками, а не по одной связи. Был один `GET /api/v4/ObjectInfo/get-link-attributes?linkId=N`
на каждую связь (175 запросов на спецификацию). Теперь `LinkAttributeLoader` читает `GET /api/v4/ObjectInfo/get-original-link-attributes`:

- `linkIds` — id связей через запятую, пачка по `LINK_ATTRIBUTES_BATCH_SIZE = 30` связей;
- `mode=1` — только обычные атрибуты (служебные не нужны: для позиции и примечания они не используются);
- `attrIds` — id только нужных атрибутов связей: имена правил позиции (`positionRules`) и запрошенных атрибутов
  (`query.linkAttributes` → `mapping.link.attributes`).

Почему так: без `attrIds` сервер отдаёт все обычные атрибуты каждой связи. На пачку из 100 связей ответ получался большим,
и на реальном сервере (изделие 4757) 3 из 9 пачек падали по `HttpRequestTimeoutException` (этап ~60 с). Пачка 30 и фильтр
`attrIds` делают ответ мал: запросов больше, но каждый быстрый и параллельный через `Limiter`.

Как получаются id: `MetadataSnapshot.attributeIds` — карта «имя → список id» из `get-attribute-list-2` (mode 0), собирается
в `MetadataLoader` из того же ответа, что и `attributeNames`. Имя сравнивается строго, как в снимке. Одно имя может принадлежать
атрибутам разных видов, поэтому передаются все id имени. Id считаются один раз на загрузку дерева (`loadLinkAttributes`), не на пачку.

Откат: если ни одно нужное имя не найдено в снимке, `attrIds` не передаётся (читаются все обычные атрибуты), чтобы результат
не потерялся. Если найдены не все имена, передаются найденные: имени, которого нет в справочнике, у связей значений быть не может.
Клиентский фильтр по `attrName` остаётся страховкой и работает в обоих случаях.

Что берётся из ответа: строки сопоставляются по `idLink` (связь), атрибут — по `attrName` (имя из правила в `mapping.link.attributes`),
значение — из `value`. `originalValue` (оригинальная разметка инструмента) не используется. Связь без строк в ответе
получает пустой набор атрибутов: `Usage.attributes` → `Empty`, позиция → `Missing`.

**Ранний старт.** Связь готова, когда загружены оба её конца с видом (`LinkAttributeLoader.bothEndsLoaded`). `loadTreeIn`
ставит атрибуты в очередь после загрузки узлов каждого уровня: пачка формируется из связей, готовых на этом шаге, и уходит
параллельно с обходом следующих уровней. Сборка дерева ждёт все пачки. Отбор (правило позиции, запрошенные атрибуты,
фильтр по виду), раскладка по `linkId` и откат «без `attrIds`» не меняются. Пачки теперь формируются по уровням, а не на всё
дерево: при глубине 2 у каждого дерева спецификации (корень и каждое исполнение) +1 пачка к прежней (две стадии вместо одной).

Пачки идут через общий `Limiter` сессии (`mapPermitted` по пачкам, одна пачка = одно разрешение). Кэш `LoadSession.linkAttributes`
ключуется по `linkId`: пачка заполняет записи для всех своих связей, ждущие по ключу не грузят его повторно. Связи, которым
атрибуты не нужны (нет запрошенного ключа и нет правила позиции), в пачки не попадают.

Оценка: число запросов атрибутов связей = ⌈L / 30⌉, где L — число связей с нужными атрибутами (вместо L запросов).
Для спецификации depth 2 при 175 связях: 6 запросов вместо 175. Ошибка пачки пробрасывается как прежняя `LoodsmanApiException`.

**Предупреждение.** Совпадение `value` из `get-original-link-attributes` со `value` из устаревшего `get-link-attributes`
не проверено: по схеме оба поля названы `value`, но это не гарантирует одинакового формата. Перед выкаткой сверить итоговый PDF спецификации на реальном
объекте со старой сборкой (позиция и примечание у всех связей). Расхождение формата значения (разметка, пробелы, единицы)
означает, что нужно переключить чтение на `originalValue` или на `get-link-attributes-2`, а не править маппинг.

### Алгоритм загрузки структуры

`LoodsmanProductStructureClient.loadTree(query: StructureQuery)`:

1. **Разрешение связей и атрибутов узла.** Для каждого отношения из `query.relations` берутся правила из `relations` конфига;
   для каждого правила ищется id типа связи в `get-link-list` по полю `link` (имя строго, `==`; горизонтальные связи
   тоже попадают в снимок). Отношение без правила — `LoodsmanApiException`. Каждая связь из `requiredRelations`
   конфига обязана быть в метаданных, иначе `LoodsmanApiException`. Для каждого атрибута узла из `query.attributes`
   проверяется наличие конфигурированного правила в `mapping.attributes`, иначе `LoodsmanApiException`.

2. **Обход по уровням (фаза 1).** `depth = 0` — только корень, запросов связей нет. `depth = N` — связи разворачиваются
   у узлов уровней `0..N-1`, дети уровня `N` загружаются (свойства и атрибуты), но их `usages` пусты.
   `depth = Int.MAX_VALUE` — полное дерево: конечность обеспечивают пустой frontier и дедупликация узлов, а не число.
   `query.relationDepth` задаёт отдельный предел по связи: связь `R` раскрывается из узлов уровней
   `0..min(depth, relationDepth[R])-1` — глубже отсечки дети по `R` не запрашиваются вовсе (нет запросов связей,
   свойств и атрибутов), остальные связи продолжают разворачиваться до `depth`. Типичное применение: состав до
   k-го уровня, документы на всех уровнях (`relationDepth = mapOf(Relation.Composition to k)`). Ключ вне
   `query.relations` или значение `< 1` — `LoodsmanApiException`.
   На каждом уровне:
   - свойства всех узлов уровня запрашиваются одним `get-prop-objects` (чанками по 100);
   - тип узла определяется по `type` из свойств (`KindMapper`), а не по обозначению;
   - связи (`get-linked-objects-for-objects`) и узловые атрибуты (`get-info-about-version-mode-3`, один запрос на узел)
     запрашиваются параллельно через `Limiter` (`Semaphore(concurrency)`) — если нужны; связи — по правилам, подходящим
     по типу узла (`from`), один запрос на каждое направление (`FORWARD` / `INVERSE`);
   - следующий уровень — дети, которых ещё нет среди загруженных узлов. Поэтому обход конечен даже при цикле.

3. **Загрузка атрибутов связей (фаза 2).** Стартует по мере готовности, параллельно с обходом (см. «Атрибуты связей: пачки»);
   сборка ждёт все пачки. Если запрошены `query.linkAttributes`
   или есть правило для `position`, для каждой загруженной связи с известными видами обоих концов, у которой правило
   подходит по тройке, читается пачками через `/api/v4/ObjectInfo/get-original-link-attributes` (см. «Атрибуты связей: пачки»).
   Результаты собираются в карту `linkId → атрибуты`.

3b. **Загрузка групп замен (фаза 2b).** Только при `query.replacements = true`. Стартует, когда раскрыты связи состава
   уровней `0..min(replacementDepth, depth - 1)` (`ReplacementLoader.lastLevel`): замены зависят только от этих узлов и связей,
   поэтому для спецификации (`replacementDepth = 0`) старт сразу после раскрытия корня, до обхода детей. Для каждого узла уровней
   `0..min(replacementDepth, depth - 1)`, попавшего в дерево, делается один `get-info-about-version-mode-20`
   (параллельно, через `Limiter`). Узлы на уровне `depth` не запрашиваются: их связи состава не раскрыты, сопоставлять
   замены не с чем. Подробности — раздел «Группы замен».

4. **Кэш.** Свойства, узловые атрибуты и связи хранятся в кэше сессии загрузки (см. «Сессия загрузки»). Узел разворачивается
   один раз на минимальной глубине, повторные вхождения в дерево используют те же данные. Метаданные (типы связей и объектов)
   берутся из `MetadataSource` один раз на `loadTree` (см. раздел «Метаданные: снимок, MetadataCache, обновление»).

5. **Сборка дерева** идёт из кэша рекурсией с остаточной глубиной, используя загруженные атрибуты связей. Цикл
   определяется по текущему пути → `LoodsmanApiException` с путём. Дети, чей тип пропущен политикой `SKIP`, в
   `usages` не попадают. `PdmNode.version` и `PdmNode.state` всегда заполняются из `prop.version`/`prop.state`.

**Стоимость по API:**
- Свойства: батч `get-prop-objects` (один на уровень);
- Узловые атрибуты: один `get-info-about-version-mode-3` на узел (если нужны);
- Связи: один `get-linked-objects-for-objects` на группу (тип связей + направление) и пачку до 100 раскрываемых узлов
  (см. «Сессия загрузки»); только если уровень разрешён `depth`/`relationDepth` и тип узла подошёл по `from`;
  отсечённые по любому из них узлы не стоят ни одного вызова;
- Атрибуты связей: один `get-original-link-attributes` на пачку до 30 связей с `attrIds` нужных атрибутов (если нужны или есть правила позиции).
- Группы замен: один `get-info-about-version-mode-20` на узел уровней `0..min(replacementDepth, depth - 1)` — только при
  `replacements = true`; при `false` запросов нет, `PdmNode.replacements` пуст.

Лишних запросов документов нет: правило `DOCUMENT` ограничено `from` (Сборочная единица, Деталь, Прочее изделие,
Комплект, Комплект документов). Узлы-документы (чертежи, «Спецификация», «Ведомость эксплуатационных документов») в
`from` не входят, их документы не запрашиваются, и вызова на узел-документ нет. Если появится новый тип-носитель
документов, его нужно добавить в `from` этой связи в `loodsman-mapping.yaml`: без этого его документы не будут
загружены.

**Стоимость запроса спецификации (`specificationQuery`, depth 2, состав до детей корня).** Относительно прежнего
запроса с depth 1 добавляются вызовы только за документами детей корня. Пусть N — число детей корня видов «Сборочная
единица», «Деталь», «Прочее изделие» (у них есть правило `DOCUMENT`), D — число документов этих детей:
- связи документов: +N вызовов `get-linked-objects-for-objects` (по одному на ребёнка; стандартные изделия и материалы
  правила `DOCUMENT` не имеют — вызова нет);
- свойства документов: +⌈D/100⌉ батчей `get-prop-objects` (один уровень, чанки по 100);
- атрибуты документов (обозначение, наименование, формат): +D вызовов `get-info-about-version-mode-3`;
- атрибуты связей: +0. У связи состава уже есть правило позиции, поэтому связь читается в пачке `get-original-link-attributes`
  и даёт и «Позицию», и «Примечание»; вызовов: ⌈L/100⌉ на все связи состава, где нужны атрибуты;
- состав детей не раскрывается (`relationDepth`): +0 вызовов связей состава и узлов третьего уровня.
Итого порядок: N + D + ⌈D/100⌉ вызовов. Документы документов не запрашиваются (правило `from` их не включает).

### Критический путь спецификации

Раньше: корень → обход → атрибуты связей и замены корня → исполнения (каждое дерево целиком) — последовательная цепочка.
Теперь: корень, исполнения, атрибуты связей уровней и замены идут одновременно в одной сессии. Критический путь — самое
длинное из деревьев плюс его цепочка уровней; общая очередь ограничена `Limiter` (24). Ориентир прежней загрузки изделия 4757
был ~32 с, из них ~10 с — блок исполнений после корня. Новая оценка на живом сервере не измерена: подтвердить замером
по логу (те же метки «+сек» от первого запроса) до того, как цифра пойдёт в отчёт.

### Что попадает в PdmNode и Usage

- **Обозначение и наименование** — обычные атрибуты `AttributeKey.Designation` и `AttributeKey.Name` в `PdmNode.attributes`,
  запрашиваются через `query.attributes` (чтение `readAttribute`: ключевой атрибут вида берётся из `product`).
  Пустое значение → `AttributeValue.Empty`, не запрошено → ключа нет.
- **Ключ узла** (`PdmNode.key`) — заполняется всегда, если у вида есть ключевой атрибут.
- **Список атрибутов объекта** (`get-info-about-version-mode-3`) запрашивается только если `includeUnmapped` или среди
  запрошенных есть неключевой атрибут вида (`AttributeRequest.needsObjectAttributes()`). Запрос только обозначения
  у вида с ключом «Обозначение» — 0 вызовов; запрос наименования — 1 вызов на объект. Запрос «Обозначения изделия» —
  1 вызов на стандартное и прочее изделие (не ключевой атрибут); у остальных видов правила нет, вызова нет.
- **Version и State** — ВСЕГДА из свойств объекта, источник задаёт блок `properties` (по умолчанию `VERSION` и
  `STATE`). Значение — трим; непустое → `Field.Value(строка)`, пустое или отсутствующее → `Field.Missing`
  (версия у объекта бывает не задана, состояние ожидается всегда, но отсутствие не считается ошибкой загрузки).

### Группы замен (допускаемые замены)

Группы замен узла читаются эндпоинтом `get-info-about-version-mode-20` (`ObjectInfoApi.replacementVariants(versionId)`).
Ответ — плоский массив, по одной строке на каждого члена варианта. Ответ пустой — у узла нет замен.

**Структура строки.** Группа (`idGroupChange`, `groupChangeName`, `groupChangeType`) содержит варианты (`idVariant`,
`variantName`, `basic`: 1 — базовый вариант). Член варианта задан связью `idLink` — это тот же `idLink`, что у обычной
связи состава («Состоит из ...») из `get-linked-objects-for-objects`.

**Тип группы** (`groupChangeType`): `0` — потребитель (`ReplacementType.Consumer`), `1` — производство
(`Production`), `2` — допускаемая замена (`Permissible`). Неизвестный код — `LoodsmanApiException` в `ReplacementLoader`.

**Домен.** `PdmNode.replacements: List<ReplacementGroup>`; `ReplacementGroup(id, name, type, variants, inCurrentConfiguration)`;
`ReplacementVariant(id, name, basic, linkIds, inCurrentConfiguration)`. `linkIds` — id связей состава, которые входят в вариант.
`inCurrentConfiguration` — входит в текущую конфигурацию сессии Loodsman: у группы из `groupInCurrentConf == 1`,
у варианта из `variantInCurrentConf == 1` (значения берутся из первой строки группы/варианта).

**Все члены сохраняются.** `PdmNode.replacements` узла — все группы, как они сгруппированы в `ReplacementLoader.groupsOf`,
включая членов, чей `idLink` не является связью состава корня. Отбор по usages делается в спецификации
(`reports/specification`, `ReplacementNotes.kt`), а не в общем слое: так дерево не теряет данные замен.

**Привязка к usages.** `CompositionUsage.linkId` заполняется всегда при загрузке дерева (значение `Link.linkId`,
`null` — только в тестах и ручных сборках). Член группы сопоставляется с composition usage по `linkId` в спецификации.

**Обход и запрос.** Замены относятся к usages состава, поэтому обход для них идёт только по связям
`Relation.Composition` (документы и прочие связи не раскрываются). `get-info-about-version-mode-20` запрашивается
только для узлов, у которых есть загруженная связь состава в `links[id]` и вид (`kind`) не null. Узел без связей состава
(например, стандартное изделие) или документ не запрашиваются.

`StructureQuery.replacements: Boolean = false` включает загрузку; `StructureQuery.replacementDepth: Int = 0` —
предел уровней, корень — уровень 0. При `replacementDepth = 0` запрашивается только корень (если у него есть состав).
Отрицательное значение, а также `replacementDepth > 0` при `replacements = false` — `LoodsmanApiException`
(проверка в клиенте). Замены не читаются в `loadNode` (одиночный узел не получает флага запроса).

### Состояния значений и доступ к ним

`Field<T>` (позиция, единица, версия, состояние) — sealed-типы с тремя состояниями:
`Value` (значение есть), `Missing` (в PDM пусто), `NotLoaded` (не запрашивалось). `null` в API нет. Доступ —
`orElse(default)`, значение по умолчанию вызывающий указывает явно: `node.version.orElse("—")`.
`Missing` даёт `default`, `NotLoaded` бросает `IllegalStateException`: обращение к незапрошенному значению —
ошибка вызывающего кода, а не пустая ячейка. Адаптер `Field.NotLoaded` не создаёт (позиция, единица, версия и
состояние всегда `Value`/`Missing` — незапрошенными они не бывают), оно остаётся значением по умолчанию у вручную
собранных `PdmNode` в тестах.

Значения атрибутов (`PdmNode.attributes`, `Usage.attributes`) читаются так же: `attributes[ключ].orElse("—")`.
Это функция на `AttributeValue?`: `Text` даёт текст, `Number` — число строкой, `Empty` («запрошено, значения нет»)
и отсутствие ключа («не запрашивалось») дают `default`.

Количество читается так же: `usage.quantity.orElse("—")`. `Exact` даёт число строкой (`1.0`), `Range` — `min–max`
(`4.0–6.0`), `Missing` — `default`, `NotLoaded` бросает `IllegalStateException`. Для вычислений (суммирование по
дереву) вызывающий код разбирает `Quantity` сам и выбирает границу диапазона по смыслу отчёта.
Текст для пустых значений (прочерк, «отсутствует», пустая строка) выбирает отчёт, модель его не хранит.

- **Связанный узел** (`Usage.target`) — поле переименовано из `Usage.child`. Для `FORWARD` это потомок, для `INVERSE` — сосед
  по связи (см. «Правила связей»). `Usage` — `CompositionUsage`, `DocumentUsage`, `TechnologicalPartUsage`, `MadeFromUsage`, `UnmappedUsage`.
  `TechnologicalPartUsage` в спецификацию не попадает.
- **Позиция** (`CompositionUsage.position`) — выбирается по правилам ключа `position` в `mapping.link.attributes` (`select(relation, parentKind, childKind)`).
  Если есть правило, ищется атрибут связи с именем из правила (`attrName`) в ответе `/get-original-link-attributes`. Значение преобразуется
  в `Int`: успешно → `Field.Value(число)`, нет → `Field.Missing`.
- **Атрибуты связи** (`Usage.attributes`) — только ключи из `query.linkAttributes`. Для каждого ключа ищется список
  правил в `mapping.link.attributes[ключ]` и выбирается по специфичности селектора (как для позиции).
  Если есть правило и атрибут найден в `/get-original-link-attributes` → `AttributeValue.Text(значение)`, иначе `Empty`.
- **Количество** (`Usage.quantity`) — поля связи из `link.fields.quantityMin` и `quantityMax`, по правилу (а) выше.
  **Единица** (`Usage.unit`) — поле из `link.fields.unit` (по умолчанию `unit`).
  Валидация конфига: `quantityMin`/`quantityMax` должны быть числовыми полями, `unit` — текстовым.
- **Атрибуты узла** (`PdmNode.attributes`) — только те ключи, что перечислены в `query.attributes`. Каждый ключ
  обязан быть в `mapping.attributes`, источник выбирается из `rule.nameFor(kind)` (с учётом переопределения `byKind`).
  Непустое значение → `AttributeValue.Text`, иначе `Empty`. Не запрошенные ключи отсутствуют.
- `query.includeUnmappedAttributes = true` — остальные непустые атрибуты объекта добавляются как
  `AttributeKey.Unmapped(name)`. Исключаются имена правил вида (`mapping.attributes.*.nameFor(kind)`, с учётом
  `byKind`) и ключевой атрибут вида; сравнение строгое, `==`.

### Откуда что берётся

| Данные | Источник в API | Настройка в конфиге | Куда пишется |
|---|---|---|---|
| Вид объекта | свойство `type` (`get-prop-objects`) | `kinds` | `PdmNode.kind` |
| Версия, состояние | свойства `version`, `state` | `properties` | `PdmNode.version`, `state` |
| Обозначение, наименование | ключевой атрибут типа (`product`) или атрибут объекта | `attributes.designation`, `attributes.name` (только если запрошены) | `PdmNode.attributes`; ключ узла — `PdmNode.key` |
| Индекс заказчика (корень отчёта) | атрибут объекта «Индекс заказчика» | `attributes.customerIndex` (запрашивает `specificationQuery`; пустой или из пробелов — не выводится) | `SpecificationData.customerIndex` / `GroupSpecificationData.customerIndex` -> `doc.customerIndex` (нижняя ячейка представителя заказчика) |
| Обозначение изделия (стандартные и прочие изделия) | атрибут объекта «Обозначение изделия» | `attributes.productDesignation` (только если запрошено; у других видов правила нет) | `PdmNode.attributes` |
| Порядок строк: вид материала по ЕСКД (материалы), обозначение стандарта, вид изделия, типоразмер (стандартные и прочие изделия) | атрибуты объекта «Вид материала по ЕСКД», «Обозначение стандарта», «Вид изделия», «Типоразмер» | `attributes.materialKind`, `standardDesignation`, `productVariety`, `sizeType` (запрашивает `specificationQuery`; у других видов правила нет, значение `Empty`) | `PdmNode.attributes` -> `MaterialItem.materialKind`, `StandardItem` / `OtherItem` `standardDesignation`, `productKind`, `sizeType` |
| Атрибуты узла | атрибуты объекта (`get-info-about-version-mode-3`) | `attributes` (+ `byKind`) | `PdmNode.attributes` |
| Количество | поля связи `minQuantity`, `maxQuantity` | `link.fields.quantityMin`, `quantityMax` | `Usage.quantity` |
| Единица | поле связи `unit` | `link.fields.unit` | `Usage.unit` |
| Позиция | атрибут связи (`get-original-link-attributes`) | `link.attributes.position` | `CompositionUsage.position` |
| Прочие атрибуты связи | атрибуты связи (`get-original-link-attributes`) | `link.attributes.<ключ>` | `Usage.attributes` |
| Тип связи | `idLinkType` + `get-link-list` (имя `link`) | `relations` (`as`, `direction`, `from`) | `Usage.relation` |
| Связанный узел | `idChild` ответа `get-linked-objects-for-objects` | — | `Usage.target` (для `INVERSE` — сосед, не потомок) |

Правило: всё, что приходит вместе с объектом или списком связей (свойства и поля связи), не требует
дополнительных запросов. Атрибуты узла и связи — отдельные запросы, поэтому они настраиваются правилами и
запрашиваются только по необходимости. Всё перечисленное задаётся в `loodsman-mapping.yaml`.

### Env-переменная

**`LOODSMAN_MAPPING_FILE`** (опциональная): путь к файлу конфига маппинга. Если не задана, используется
`classpath:/loodsman-mapping.yaml`. Читается `MappingConfigLoader`, его же использует `report-server`.

## Метаданные: снимок, MetadataCache, обновление

- **Снимок.** `MetadataLoader.load(api)` строит `MetadataSnapshot(linkTypes, objectTypes, attributeNames, version, typeLinks)`.
  Сначала читается версия кэша метаданных `GET /api/v4/MetaData/cache/version` (ответ — голое число int64), затем параллельно
  `get-type-list`, `get-link-list`, `GET /api/v4/MetaData/get-attribute-list-2?mode=0` (`attributeList(mode)`) и
  `GET /api/v4/MetaDataCustom/types-links` (`typesLinks()`). Ошибка любого запроса отменяет остальные. `attributeNames` —
  имена атрибутов как есть, без пустых и `null`.
  - Связи в снимок попадают **все**, фильтра `type == 0` больше нет. Горизонтальные связи (`type=1`: «Взаимозаменяемые»,
    «Чек-лист», «Пакет», «Результат проверки», «Преобразовано», «Удостоверяющий лист») помечены `LinkTypeInfo.horizontal`.
    Имена связей на сервере уникальны.
  - `types-links`: строки `typeId1`, `typeId2`, `idLinkType`, `direction`. `direction`: `1` — прямое, `-1` — только обратное,
    `0` — оба. `MetadataSnapshot.linkDirections(тип, id связи)` возвращает набор направлений для типа объекта.
    Допустимость направления проверяет `MappingConfigValidator` (см. «Структура YAML»).
  - Версия читается **до** данных: если метаданные изменятся во время загрузки, сохранённая версия окажется старой,
    и следующая проверка повторно обновит снимок.
- **Ключевой атрибут типа.** Это `attrName` из `get-type-list`, обрезанный по краям; пустое значение → `null`
  (`ObjectTypeInfo.keyAttribute`). Подтверждено на сервере 2026-10-22: 232 из 266 типов — «Обозначение»; исключения:
  Наименование (14), Обозначение оснастки (9), GID (7), K3Dkey (4); все 8 видов из конфига — «Обозначение».
  Значение ключа физически хранится в свойстве `product` объекта, в списке его атрибутов (`get-info-about-version-mode-3`)
  его нет. Поиск: `MetadataSnapshot.keyAttributeOf(typeName)` — строгое сравнение имени типа (`==`, как у `linkTypeId`);
  `null`, если тип неизвестен или ключ не задан.
- **`MetadataCache`** (`report-loodsman`) — `MetadataSource` с `AtomicReference<MetadataSnapshot?>`. Вторичный конструктор
  `MetadataCache(api, validate)` требует `validate` явно, значения по умолчанию нет:
  - `initialize()` — первая загрузка на старте `report-server`. Ошибка загрузки или непрошедшая `validate` проверка
    пробрасывается, сервер не стартует (fail-fast).
  - `snapshot()` — без обращения к Loodsman. Кидает `IllegalStateException`, если кэш не инициализирован.
  - `refresh(force = false): RefreshResult` — вызовы сериализованы `Mutex`. Сначала читается версия: если она совпала с текущей
    и `force = false`, результат `Unchanged(version)` без загрузки. Иначе загружается снимок и проверяется `validate`;
    пустой список ошибок — снимок подменяется целиком (`Updated(oldVersion, newVersion)`). Ошибка любого шага
    (включая запрос версии и `validate`) — результат `Failed(cause)`: старый снимок остаётся, ошибка пишется в лог.
    `CancellationException` не перехватывается.
- **Эндпоинт** `POST /admin/metadata/refresh?force=true|false` (по умолчанию `false`) в `report-server`:
  - `200 {"status":"updated"|"unchanged","version":N}`;
  - при `Failed` — `502 {"error":"<причина>"}`, старый снимок остаётся;
  - каждый вызов логируется на INFO с результатом, без учётных данных.
  - Аутентификации нет: решение владельца. Эндпоинт доступен всем, кто достучится до `report-server`.
- **Клиент** `LoodsmanProductStructureClient` получает `MetadataSource` параметром без значения по умолчанию. Снимок
  берётся один раз на `loadTree`: смена снимка в кэше во время обхода на уже начатый обход не влияет.
- **Длительность (живые замеры, 2026-10-22):**
  - старт (`initialize()`, полная загрузка) — ~37 с;
  - `get-type-list` — до ~50 с в неудачный момент; таймаут запроса `TYPE_LIST_REQUEST_TIMEOUT_MS` в `MetaDataApi` = 180 с
    (при 60 с второй подряд `force`-refresh падал по клиентскому таймауту);
  - `force`-refresh (полная загрузка) — ~52 с;
  - обычный `refresh` при той же версии — ~1 с (только `cache/version`).
- **Версия метаданных (живая проверка, 2026-10-23):** `cache/version` растёт при изменении метаданных. После правки метаданных
  в тестовой базе версия изменилась с 54990 на 54991, при этом `get-attribute-list-2` вернул 487 атрибутов вместо 486
  (типы и связи по числу и `attrName` не менялись). Это один замер: связь версии с правками типов и связей не
  проверялась, поэтому `force=true` остаётся запасным путём обновления.
  - `MetadataLoader` пишет на INFO время каждого запроса (`version`, `types`, `links`, `attributes`, мс) и итог:
    время загрузки и число элементов (`objectTypes`, `linkTypes`, `attributeNames`).
- **Требование к контейнеру:** `healthcheck` / `startupProbe` должны ждать не меньше **90 с** после старта, иначе
  оркестратор убьёт процесс до завершения первой загрузки метаданных.

## Конфигурация и запуск

### report-server

Обязательные env-переменные (без них сервер не стартует — fail fast с понятным
сообщением, см. `AppConfig`): `LOODSMAN_BASE_URL`, `LOODSMAN_DB_NAME`,
`LOODSMAN_USERNAME`, `LOODSMAN_PASSWORD`. Опциональные: `REPORT_OUTPUT_DIR`
(default `/data/reports`), `SERVER_PORT` (default `8080`), `LOODSMAN_MAPPING_FILE` (см. выше).

При остановке сервера вызывается `logout()` у `LoodsmanApi`. Ошибка logout только логируется и не мешает остановке;
`CancellationException` пробрасывается.

### Проверка на удалённом ЛОЦМАН через REST

Для проверки отчёта запустите `report-server` локально, а в `.env` укажите данные **удалённого API ЛОЦМАН**. На удалённом сервере ничего разворачивать не нужно: отчёт читает структуру изделия, не изменяя данные PDM. Нужна учётная запись с доступом на чтение базы и изделия. Не переносите значения из `.env` в вики, чат или коммиты; пример ключей — `.env.example`. В `LOODSMAN_BASE_URL` указывается базовый адрес без `/api/v4`; если схема опущена, `report-server` подставит `https://`.

1. Перед запуском проверьте доступность именно REST: `GET <baseUrl>/api/v4/Auth/databases` не требует авторизации ЛОЦМАН. HTTP 200 подтверждает доступность метода, но не правильность логина и пароля. Если запрос не дошёл до HTTP (например, тайм-аут TCP на 443), сначала проверьте URL, сеть или VPN, затем повторите запрос. Методы и DTO можно сверить в MCP `knowledge`, например поиском по путям `/api/v4/Auth/databases` и `/api/v4/Auth/login`.
2. При старте локальный сервис сам вызывает `POST /api/v4/Auth/login` и загружает метаданные. Сессионный заголовок `web-loodsman-session` и cookies ведёт `loodsman-client`. Пароль и сессию вручную в `curl` для генерации PDF не передавайте.
3. После ответа `GET /health` от **локального** сервиса вызовите на нём `POST /specifications/{versionId}`. Это маршрут генератора отчётов, не ЛОЦМАН. В ответе JSON с `id` и абсолютным путём `path` на машине генератора. PDF скачивается с того же сервиса через `GET /reports/{id}`.

Рабочий пример команд и показа PDF — [«Как показать результат в PDF»](running-the-project.md#как-показать-результат-в-pdf). Для проверки переноса использовалась версия `4757` («Рессорное подвешивание», `АГ52.289.047`): на странице 4, позиция 25, `ТУ 6-05-234-72` переходит на следующую строку целиком. Оба PDF («до» и «после») содержат 7 страниц.

### HTTP-статусы маршрута спецификации

`POST /specifications/{versionId}` и `POST /group-specifications/{versionId}` (параметр `customerRepresentative`, по умолчанию `true`;
одни и те же коды). Маппинг ошибок — `StatusPages`
в `Routing.kt`:

| Ситуация | HTTP |
|---|---|
| `versionId` не целое число | 400 |
| `LoodsmanApiException`: Loodsman недоступен, объект не найден, сессия не восстановилась, ошибка метаданных или конфига маппинга | 502 |
| `SpecificationDataException`: нет обозначения у корня, отсутствие количества у позиции, и т.п. | 502 |
| `IOException` сверх `LoodsmanApiException` | 502 |
| Прочее | 500, тело `internal error` |

Причина 502 из `SpecificationDataException` — данные изделия в PDM, а не баг сервера: до миграции такие ошибки тоже давали 502.

## Тесты

- `loodsman-client` — тесты на Ktor `MockEngine` (`ktor-client-mock`): проверяется поведение без сети. `LoodsmanApiTest`
  покрывает группы эндпоинтов, сессию и повтор при 401/419.
- `report-loodsman`:
  - `LoodsmanLoadNodeTest` — восемь видов на синтетических объектах с реальным YAML, пустой `product`;
  - `LoodsmanProductStructureClientTest` — `loadTree` и `loadNode` дают одинаковые `key`, `designation`, `name`;
  - `SpecificationPipelineTest` — регрессионный тест конвейера: структура → спецификация. Фиксирует правила прежней сборки
    (материал и столбец «Наименование», ё, стандартные и прочие изделия, документы). Если правило меняется намеренно,
    тест обновляется вместе с правилом.

## См. также

- `loodsman-client/src/main/kotlin/io/github/konstantinkhan/loodsman/` — клиент (`LoodsmanApi`, группы `AuthApi` / `ObjectInfoApi` /
  `MetaDataApi`, `SessionClient`, `SessionHolder`, DTO)
- `report-loodsman/src/main/kotlin/dev/reportgenerator/loodsman/` — `LoodsmanProductStructureClient.kt` и вспомогательные
  классы обхода (`NodeLoader`, `LinkLoader`, `LinkAttributeLoader`, `TreeAssembler`, `AttributeRequests`, `Limiter`,
  `StructureModels.kt`), `mapping/` (`KindMapper`, `RelationMapper`, `Registries`, `MappingConfig`)
- `reports/specification/src/main/kotlin/dev/reportgenerator/reports/specification/` — `SpecificationQuery.kt`,
  `ProductNodeSpecification.kt` (правила отчёта)
- [development-status.md](development-status.md) — статус интеграции по коммитам
- [design-decisions.md](design-decisions.md#решения-ветки-refactorloodsman-api) — почему слои устроены так
- [known-gaps.md](known-gaps.md#loodsman-интеграция-ветка-refactorloodsman-api) — что осталось недоделанным
- [specification-table-format.md](specification-table-format.md) — как колонки
  таблицы спецификации устроены на уровне рендеринга
