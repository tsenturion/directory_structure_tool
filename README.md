# Directory Structure Tool

Утилита для генерации текстового отчета по структуре папки, архива или git-репозитория.

```bash
python directory_structure.py
```

или:

```bash
python -m directory_structure_tool
```

Поддерживаются URL репозиториев GitHub, GitLab, GitVerse, GitFlic и SourceCraft.
Для приватных репозиториев используйте уже настроенные git credentials или URL с токеном.

Поддерживаемые архивы: `.zip`, `.rar`, `.7z`.
Для `.rar` нужен установленный UnRAR/RAR/WinRAR, для `.7z` нужен Python-пакет `py7zr`.

Утилита работает в Windows и Linux. В Linux системная папка загрузок определяется через `~/.config/user-dirs.dirs`, а при отсутствии настройки используется `~/Downloads`. Путь можно переопределить переменной `DIRECTORY_STRUCTURE_DOWNLOADS_DIR`.

Для копирования отчета в буфер обмена Linux используется первый найденный инструмент: `wl-copy` (Wayland), `xclip` или `xsel` (X11). Отсутствие этих инструментов не мешает созданию файла отчета.

Установка зависимостей:

```bash
python -m pip install -r requirements.txt
```

## Структура

- `directory_structure.py` - ручная точка запуска.
- `directory_structure_tool/` - пакет с логикой утилиты и публичным API.
- `android/work-report/` — Kotlin-модуль для Neto. `generateSingleFileReport` строит отчёт об одиночном файле UTF-8. `generateDirectoryReport` принимает локальный каталог, учитывает `.gitignore` и читает текст в UTF-8, UTF-16 с BOM и CP1251. В дереве обрабатываются обычные каталоги и файлы. Тесты модуля запускаются из каталога `android` в Neto командой `./gradlew :work-report:test`.
- `ZipReportWorkspace` готовит такой же отчёт по ZIP в приватном каталоге приложения. По умолчанию лимиты составляют 16 МиБ на архив, 32 МиБ на распакованные файлы, 1000 записей или созданных файлов и папок, 15 секунд обработки и 256 КиБ на отчёт UTF-8. Каталог операции очищается при завершении, а `recover` убирает каталоги прерванных операций.
- `tests/` - базовые unit-тесты; тест `.7z` выполняется, если установлен `py7zr`.

## Проверка

```bash
python -m unittest discover
```
