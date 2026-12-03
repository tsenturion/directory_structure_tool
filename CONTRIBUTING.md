# Разработка

## Устройство проекта

- `directory_structure.py` и `python -m directory_structure_tool` запускают одну и ту же консольную утилиту.
- `directory_structure_tool/` содержит подготовку источников, формирование отчёта, состояние консольного режима и работу с буфером обмена.
- `tests/` содержит тесты Python. `android/work-report/` содержит самостоятельный Kotlin-модуль, который подключает Neto.

## Использование из Python

Из корня репозитория после установки зависимостей используйте публичные функции пакета:

```python
from directory_structure_tool import generate_report_text

report = generate_report_text("materials", names_only_mode=True)
print(report)
```

`generate_report_text(source)` принимает путь к папке, отдельному файлу, архиву или URL репозитория. По умолчанию в отчёт входит содержимое текстовых файлов. Функция возвращает строку, не сохраняет результат в `directory_structure.txt` и не копирует его в буфер обмена. При необходимости используйте отдельно `copy_text_to_clipboard(report)`.

Консольный режим определяет папку загрузок из настроек системы. На Linux сначала используется `XDG_DOWNLOAD_DIR`, иначе `~/Downloads`. Для явного выбора папки задайте переменную среды `DIRECTORY_STRUCTURE_DOWNLOADS_DIR`.

## Проверки Python

```text
python -m pip install -r requirements.txt
python -m unittest -v tests.test_core.ReportTests
```

Для изменений платформенной логики есть `tests.test_platform_support` и `tests.test_subprocess_utils`. В GitHub Actions настроена быстрая проверка на Windows и Linux. Она не включает сборку Android.

## Модуль для Neto

В `android/work-report/` находятся Kotlin-реализация формата отчёта и исходники нативных интеграций. `generateSingleFileReport` читает одиночный файл UTF-8. `generateDirectoryReport` учитывает `.gitignore` и читает текст в UTF-8, UTF-16 с BOM и CP1251.

`ZipReportWorkspace` обрабатывает архивы в приватном рабочем каталоге. Базовые лимиты: 16 МиБ на архив, 32 МиБ на распакованные файлы, 1000 записей, 15 секунд и 256 КиБ на отчёт. Рабочий каталог операции очищается при завершении, а `recover` удаляет каталоги прерванных операций.

Тесты модуля запускаются с JDK 17 из каталога `android` в [Neto](https://github.com/tsenturion/neto), где модуль подключён через подмодуль Git:

```text
./gradlew :work-report:test
```

В Windows используйте `.\gradlew.bat :work-report:test`.

## Изменения и сообщения об ошибках

Для ошибки достаточно указать систему, тип источника и шаги воспроизведения. Если нужен пример отчёта или архива, приложите небольшой обезличенный пример. Для изменения кода добавьте или обновите тест затронутого сценария и укажите в пул-реквесте, что проверили.
