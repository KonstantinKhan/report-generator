# Как собрать, протестировать, запустить

## Требования

- JDK 21 (используется как toolchain для всех модулей)
- Gradle не обязателен отдельно — есть wrapper (`./gradlew`)

## Сборка и тесты

```bash
./gradlew build                       # весь проект, 13 модулей, 387 тестов (на 2026-10-08, 0 падений)
./gradlew test --continue -q          # только тесты, не останавливаясь на первом упавшем модуле
./gradlew :report-template:test       # тесты одного модуля (149)
./gradlew :reports:specification:test # golden- и parity-тесты спецификации (45)
./gradlew :report-cli:test            # TemplateMain: смоук --data, контракт, пагинация потока (13)
```

Число тестов по модулям считается из `*/build/test-results/test/*.xml` после прогона; цифры в [index.md](index.md) и
[development-status.md](development-status.md) взяты оттуда. Тесты `report-cli` и `reports/specification` раскладывают
несколько страниц, а `PdfBoxTextMeasurer` заново разбирает TTF на каждый `measure()`, поэтому в их `build.gradle.kts`
стоит `maxHeapSize = "4g"`: не убирайте и не уменьшайте, иначе тесты падают с `OutOfMemoryError`.

## Сгенерировать спецификацию на встроенных тестовых данных

```bash
./gradlew :report-cli:run --args="output"
```

Пишет `report-cli/output/specification.svg` и `.pdf` — реальная спецификация из зашитой в `Main.kt` тестовой фикстуры.
Если аргумент не передан — пишет в `output/` относительно рабочей директории Gradle-таска.

**Важно:** после правки любого файла — если результат не поменялся, сначала проверь `stat`/`ls -la` на сгенерированный
файл и на изменённый исходник. Реальный случай из практики: пользователь поменял размер шрифта в `Styles.kt`, посмотрел на
PDF — visually показалось, что не изменилось. Причина была банальной: PDF был сгенерирован ДО правки (`report-cli:run` после
правки не перезапускали).

## Как показать результат в PDF

Порядок показа: сначала PDF на тестовых данных, затем на реальных. Для изменений в раскладке сравнивайте **«до» и «после» на одних данных**, указывайте страницу, позицию и что изменилось. Каталог `output/` игнорируется Git; не коммитьте PDF с данными ЛОЦМАН.

### Тестовые данные: перенос нормативных обозначений

Из корня репозитория:

```bash
OUT="$PWD/output/normative-wrap"
GOLDEN_PDF_DIR="$OUT" ./gradlew :reports:specification:test \
  --tests '*NormativeReferenceLayoutTest' --rerun-tasks
```

Тест проверяет разбивку строк и сохраняет `test-before.pdf` и `test-after.pdf`: «до» строится на той же фикстуре с выключенным правилом переноса. В PDF есть все четыре граничных примера (`ГОСТ`, `ГОСТ Р`, `ТУ`, `СТО`) и контрольная короткая строка, которая не переносится.

### Реальные данные: удалённый ЛОЦМАН

Что нужно для доступа и какие REST-методы используются — [интеграция с ЛОЦМАН](loodsman-integration.md#проверка-на-удалённом-лоцман-через-rest). Из корня репозитория, в первом терминале (Bash):

```bash
# Загрузить только четыре ключа из .env в формате KEY=VALUE без кавычек, не выполняя файл как скрипт.
while IFS='=' read -r key value || [ -n "$key" ]; do
  case "$key" in
    LOODSMAN_BASE_URL|LOODSMAN_DB_NAME|LOODSMAN_USERNAME|LOODSMAN_PASSWORD)
      export "$key=${value%$'\r'}" ;;
  esac
done < .env

# Не выводить тело ответа; проверяем только статус REST.
BASE_URL="$LOODSMAN_BASE_URL"
case "$BASE_URL" in
  http://*|https://*) ;;
  *) BASE_URL="https://$BASE_URL" ;;
esac
curl -fsS --connect-timeout 5 --max-time 10 -o /dev/null -w 'ЛОЦМАН HTTP %{http_code}\n' \
  "${BASE_URL%/}/api/v4/Auth/databases"

export REPORT_OUTPUT_DIR="$PWD/output/normative-wrap/server-files"
export SERVER_PORT=18080
./gradlew :report-server:run
```

Запускайте сервис в доверенной сети: локальный маршрут генерации использует учётные данные из окружения. Во втором терминале (Bash; для разбора JSON нужен `jq`) после готовности сервиса:

```bash
BASE=http://127.0.0.1:18080
OUT="$PWD/output/normative-wrap"
mkdir -p "$OUT"
curl -fsS "$BASE/health" &&
  response=$(curl -fsS --max-time 120 -X POST "$BASE/specifications/4757") &&
  id=$(printf '%s\n' "$response" | jq -er '.id') &&
  curl -fsS "$BASE/reports/$id" -o "$OUT/real-4757-after.pdf"
```

Для PDF «до» повторите запрос к сборке без изменения, с тем же `versionId` и параметрами, сохранив ответ как `real-4757-before.pdf`. Остановите сервис после проверки (`Ctrl+C` в первом терминале).

### Открыть и сравнить PDF

На macOS открывайте файлы напрямую, а не только отправляйте пользователю ссылки, которые интерфейс может не открыть:

```bash
OUT="$PWD/output/normative-wrap"
open -a Preview "$OUT/test-before.pdf" "$OUT/test-after.pdf"
open -a Preview "$OUT/real-4757-before.pdf" "$OUT/real-4757-after.pdf"
```

В интерфейсе без рабочего стола приложите PDF, если поддерживаются вложения; иначе укажите абсолютные пути и покажите PNG-фрагмент нужного места. `pdfinfo` проверяет число страниц, `pdftotext -layout` помогает найти изменившуюся строку, а `pdftoppm` выводит страницу для визуального сравнения:

```bash
pdftoppm -f 4 -l 4 -r 150 -png -singlefile "$OUT/real-4757-after.pdf" "$OUT/real-4757-after-page4"
open -a Preview "$OUT/real-4757-after-page4.png"
```

Контроль на реальных данных: на странице 4, позиция 25 («Пенополиуретан ППУ 202-1»), `ТУ 6-05-234-72` должно быть на следующей строке целиком. Число страниц в этой проверке осталось 7.

### Проверить раздел «Документация» на данных ЛОЦМАН

Запустите сервис и скачайте PDF, как в [примере выше](#реальные-данные-удалённый-лоцман). Вместо `4757` используйте
`versionId` сборочной единицы, у которой есть несколько объектов по прямой связи «Документы». Сверьте раздел PDF со
списком этих объектов и их атрибутом «Код документа» в ЛОЦМАН:

- выводятся разные виды прямых документов, кроме прямых «Спецификаций»; документы дочерних сборок не переносятся в раздел;
- «3D-модели детали» из документов деталей прямого состава включаются в документацию; совпадающие `PdmNodeId` не дублируются;
- `И2` подходит под `И*` и идёт раньше `И1` и `ИМ`, у которых есть собственные места в списке;
- неизвестный и пустой коды не исключают документ: такие строки идут в конце, по обозначению или наименованию;
- у изделия с исполнениями общий набор документации остаётся в основной части, остальные строки распределяются по блокам исполнений.

Правила: [порядок строк в спецификации](specification-table-format.md#порядок-строк-внутри-секции).
Автотесты проверяют в том числе загрузку кодов на имитации API ЛОЦМАН:
`./gradlew :reports:specification:test :report-loodsman:test`.

## Отрисовать свой YAML-шаблон: `runTemplate`

```bash
./gradlew :report-cli:runTemplate -q -Pargs="путь/к/шаблону.yaml output --pages 2 --data данные.yaml"
```

Точка входа `report-cli/.../TemplateMain.kt`, задача Gradle `runTemplate` (рабочая папка `report-cli/`).

| Аргумент | Смысл |
|---|---|
| `[шаблон.yaml]` | путь к YAML; без аргументов берётся встроенный `sheet-frame.yaml` (ресурс) |
| `[папка]` | куда писать результат, по умолчанию `output` |
| `--pages N` | число страниц (>= 1, по умолчанию 1); страница 1 строится как `first`, остальные как `rest`. Если в шаблоне есть `flow` с `table:`, число страниц даёт пагинация, `--pages` игнорируется |
| `--data файл.yaml` | типизированные данные (`doc:`, `item:`), схема выводится из файла; без флага берутся демо-данные (`doc.designation`, `doc.name`, `doc.mass`, `doc.issued`, `doc.approvedBy`) |

Результат: `<name>-page-N.svg` на каждую страницу и `<name>.pdf`, `name` это поле `name:` из YAML (пусто: `template`).
Абсолютные пути печатаются строками `wrote ...`. Ошибка шаблона или контракта: список `путь: сообщение` в stderr, код выхода 1,
файлы не пишутся; ошибки аргументов и данных (`data file not found`, нет значения для bind) это `error: ...`, тоже код 1.

**Грабли**

- **Рабочая папка.** Через Gradle относительные пути (шаблон, папка вывода, `--data`) считаются от `report-cli/`, а при запуске
  `main` из IDE от корня репозитория (или от того, что задано в конфигурации запуска). Папка `output` попадёт в разные места;
  надёжнее передавать абсолютные пути. Папки вывода `report-cli/output/` и `/output/` в `.gitignore`.
- **Пробелы.** `-Pargs` режется по пробелам: путь с пробелом не пройдёт.
- **Шаблон боевого движка не подменить.** Шаблоны из `report-cli/.../templates/` боевой движок спецификации не читает: он
  использует только `report-ir/src/main/resources/templates/gost-spec.yaml`.
- **Id слотов.** В `runTemplate` блоки `stamp`, `leftMargin` и др. свободные имена (привязка к слотам включена только на
  пути спецификации), `reserves` работает у любого блока.

**Шаблоны практикума.** `report-cli/src/main/resources/templates/tutorial/` (`01-sheet.yaml` ... `10-complete.yaml`, шаги 9а-9ж
таблицы потока `09*-*.yaml`, данные `*-data.yaml`) и `tutorial/errors/` (намеренно сломанные шаблоны `01`-`28` для проверки
текстов ошибок): разбор в [template-guide.md](template-guide.md). Ещё: `purchased-list.yaml` (+ `purchased-list-data.yaml`,
группы, итоги), `table-demo.yaml`, `sheet-frame.yaml`. Справка по полям: [template-yaml.md](template-yaml.md).

## Golden-эталоны: как они работают и как с ними обращаться

Три семейства эталонов:

| Где | Что хранит | Тесты |
|---|---|---|
| `report-render-svg/src/test/resources/snapshots/simple-table.svg` | SVG-текст | `SvgSnapshotTest` |
| `report-render-pdf/src/test/resources/snapshots/simple-table.png` | растеризация PDF | `PdfRendererTest` |
| `reports/specification/src/test/resources/golden/*.txt` | текстовый дамп Layout IR (одна строка на элемент, длины в сотых мм) | `StaticBlocksGoldenTest` (спецификация, 9 эталонов), `TotalsGoldenTest`, `LineNumbersGoldenTest`, `StylesAndBreaksGoldenTest`, `MultiHeaderGoldenTest`, `RemainderGoldenTest` |

Все самозагружаются: если файла эталона нет, тест создаёт его и проходит, иначе сравнивает байт-в-байт:

```kotlin
val golden = File("src/test/resources/golden/$name.txt")
if (!golden.exists()) golden.writeText(actual)
assertEquals(golden.readText(), actual, "golden mismatch: $name")
```

**Правила (строго)**

1. **Не пересоздавать эталон вслепую.** Упавший golden это сигнал, а не помеха. Сначала `git diff`/сравнение: изменились ли
   только те строки, которые вы хотели изменить (пример: правило нижней границы добавило ровно 70 строк `Line` в 8 файлов
   `spec-*.txt` и ничего не убрало). Любая другая разница это регрессия.
2. Эталон нужно сверять с **ручным расчётом** (в новых тестах геометрия проверяется ещё и явными assert-ами с числами,
   посчитанными вручную), иначе при пересоздании тест проходит тривиально: сравнивает файл с самим собой.
3. Только после этого удалить файл эталона, прогнать тест, **открыть** пересозданный эталон и закоммитить его вместе с кодом.
4. Эталоны `spec-*` относятся к боевому `gost-spec.yaml`: правка этого YAML меняет их побайтно.
5. Для визуальной проверки PDF спецификации есть переменная окружения `GOLDEN_PDF_DIR`:
   `GOLDEN_PDF_DIR=/tmp/pdfs ./gradlew :reports:specification:test --tests '*StaticBlocksGoldenTest'` кладёт `<name>.pdf` рядом
   (контрольные PDF лежат в `reports/specification/src/test/resources/golden/pdf/`). Растеризация: `pdftoppm -r 150 -png файл.pdf out`.
6. Каталог `reports/` больше не в `.gitignore` (коммит `e588fac`), новые эталоны добавляются обычным `git add`.

Пересоздание старых SVG/PNG снапшотов (только после ручной проверки, что изменение законно):

```bash
rm report-render-svg/src/test/resources/snapshots/simple-table.svg
rm report-render-pdf/src/test/resources/snapshots/simple-table.png
./gradlew :report-render-svg:test :report-render-pdf:test
```

Единственная реальная проверка корректности пересозданного эталона это осмотр результата (PDF через `Read`, SVG текстом).

## Проверка архитектурных границ

Перед коммитом любых правок в `report-layout-ir` или рендереры — грепом,
не на глаз:

```bash
grep -rn "import dev.reportgenerator.ir" report-layout-ir/src/main/
grep -rn "import dev.reportgenerator.ir\." report-render-svg/src/main/ report-render-pdf/src/main/
```

Оба должны быть пустыми (`exit code 1`). Дополнительные проверки направлений зависимостей (в том числе `report-template`)
и зачем это важно: [architecture.md](architecture.md).
