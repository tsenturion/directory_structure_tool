import os
import shutil
import tempfile
import time
import zipfile
from datetime import datetime

from .config import ARCHIVE_EXTENSIONS, DOWNLOADS_DIR, IGNORED_DIRS
from .paths import format_elapsed_ago, is_subpath
from .state import get_cached_archive_result, remember_archive_result
from .subprocess_utils import run_hidden


def format_archive_download_time(archive_path):
    """Возвращает дату архива и сколько времени прошло с последнего изменения."""
    modified_at = os.path.getmtime(archive_path)
    modified_text = datetime.fromtimestamp(modified_at).strftime("%d.%m.%Y %H:%M:%S")
    elapsed_text = format_elapsed_ago(time.time() - modified_at)
    return f"{modified_text}, {elapsed_text}"


def find_latest_archive(downloads_dir=DOWNLOADS_DIR):
    """Возвращает самый новый поддерживаемый архив из папки загрузок."""
    if not os.path.isdir(downloads_dir):
        return None

    archive_paths = []
    with os.scandir(downloads_dir) as entries:
        for entry in entries:
            _, ext = os.path.splitext(entry.name)
            if entry.is_file() and ext.casefold() in ARCHIVE_EXTENSIONS:
                archive_paths.append(entry.path)

    if not archive_paths:
        return None
    return max(archive_paths, key=lambda path: (os.path.getmtime(path), os.path.getctime(path)))


def make_unique_directory_path(base_dir, preferred_name):
    """Подбирает имя папки без конфликта с существующим файлом или папкой."""
    candidate = os.path.join(base_dir, preferred_name)
    if not os.path.lexists(candidate):
        return candidate

    for index in range(1, 1000):
        candidate = os.path.join(base_dir, f"{preferred_name}_{index}")
        if not os.path.lexists(candidate):
            return candidate

    raise RuntimeError(f"Не удалось подобрать свободное имя папки для: {preferred_name}")


def normalize_archive_member_parts(name):
    """Преобразует имя из архива в безопасные части относительного пути."""
    name = name.replace("\\", "/")
    if "\x00" in name:
        return None

    parts = []
    for part in name.split("/"):
        if part in ("", "."):
            continue
        if part == ".." or ":" in part:
            return None
        parts.append(part)
    return parts


def archive_path_is_ignored(parts):
    """Проверяет, находится ли элемент архива внутри исключенного каталога."""
    ignored_names = {name.casefold() for name in IGNORED_DIRS}
    return any(part.casefold() in ignored_names for part in parts)


def extract_zip_to_dir(archive_path, target_dir):
    """Безопасно распаковывает zip в указанную папку."""
    target_abs = os.path.abspath(target_dir)
    with zipfile.ZipFile(archive_path) as archive:
        for member in archive.infolist():
            parts = normalize_archive_member_parts(member.filename)
            if not parts:
                continue
            if archive_path_is_ignored(parts):
                continue

            target_path = os.path.abspath(os.path.join(target_abs, *parts))
            if not is_subpath(target_path, target_abs):
                raise RuntimeError(f"Небезопасный путь внутри архива: {member.filename}")

            if member.is_dir():
                os.makedirs(target_path, exist_ok=True)
                continue

            os.makedirs(os.path.dirname(target_path), exist_ok=True)
            with archive.open(member) as source, open(target_path, "wb") as target:
                shutil.copyfileobj(source, target)


def extract_archive_to_dir(archive_path, target_dir):
    """Распаковывает поддерживаемый архив в указанную папку."""
    _, archive_ext = os.path.splitext(archive_path)
    archive_ext = archive_ext.casefold()

    if archive_ext == ".zip":
        extract_zip_to_dir(archive_path, target_dir)
    elif archive_ext == ".rar":
        extract_rar_to_dir(archive_path, target_dir)
    elif archive_ext == ".7z":
        extract_7z_to_dir(archive_path, target_dir)
    else:
        raise RuntimeError(f"Неподдерживаемый тип архива: {archive_ext}")


def require_py7zr():
    try:
        import py7zr
    except ImportError as e:
        raise RuntimeError("Для .7z нужен пакет py7zr.") from e
    return py7zr


def extract_7z_to_dir(archive_path, target_dir):
    """Безопасно распаковывает 7z в указанную папку."""
    py7zr = require_py7zr()
    target_abs = os.path.abspath(target_dir)
    safe_targets = []
    with py7zr.SevenZipFile(archive_path, mode="r") as archive:
        for member in archive.list():
            filename = getattr(member, "filename", "")
            parts = normalize_archive_member_parts(filename)
            if parts is None:
                raise RuntimeError(f"Небезопасный путь внутри архива: {filename}")
            if not parts:
                continue
            if archive_path_is_ignored(parts):
                continue

            target_path = os.path.abspath(os.path.join(target_abs, *parts))
            if not is_subpath(target_path, target_abs):
                raise RuntimeError(f"Небезопасный путь внутри архива: {filename}")
            safe_targets.append(filename)

        if safe_targets:
            archive.extract(path=target_abs, targets=safe_targets)


def get_winrar_registry_paths():
    """Ищет пути WinRAR/UnRAR в реестре Windows."""
    if os.name != "nt":
        return []

    try:
        import winreg
    except ImportError:
        return []

    paths = []
    key_names = (
        r"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\UnRAR.exe",
        r"SOFTWARE\Microsoft\Windows\CurrentVersion\App Paths\WinRAR.exe",
    )
    roots = (winreg.HKEY_CURRENT_USER, winreg.HKEY_LOCAL_MACHINE)

    for root in roots:
        for key_name in key_names:
            try:
                with winreg.OpenKey(root, key_name) as key:
                    for value_name in ("", "Path"):
                        try:
                            value, _ = winreg.QueryValueEx(key, value_name)
                        except FileNotFoundError:
                            continue
                        if value:
                            paths.append(value)
            except FileNotFoundError:
                continue

    return paths


def add_rar_candidates(candidates, path):
    """Добавляет исполняемые файлы WinRAR из папки или рядом с найденным файлом."""
    if not path:
        return

    path = os.path.abspath(path)
    base_dir = path if os.path.isdir(path) else os.path.dirname(path)
    for exe_name in ("UnRAR.exe", "Rar.exe", "WinRAR.exe"):
        candidates.append(os.path.join(base_dir, exe_name))
    if os.path.isfile(path):
        candidates.append(path)


def find_rar_extractor():
    """Находит консольный распаковщик rar, предпочитая UnRAR."""
    candidates = []

    executable_names = (
        "unrar",
        "rar",
        "UnRAR.exe",
        "unrar.exe",
        "Rar.exe",
        "rar.exe",
        "WinRAR.exe",
        "winrar.exe",
    )
    for exe_name in executable_names:
        found = shutil.which(exe_name)
        if found:
            candidates.append(found)

    if os.name == "nt":
        for registry_path in get_winrar_registry_paths():
            add_rar_candidates(candidates, registry_path)

        for common_dir in (
            r"C:\Program Files\WinRAR",
            r"C:\Program Files (x86)\WinRAR",
        ):
            add_rar_candidates(candidates, common_dir)

    seen = set()
    for candidate in candidates:
        candidate = os.path.abspath(candidate)
        key = os.path.normcase(candidate)
        if key in seen:
            continue
        seen.add(key)
        if os.path.isfile(candidate):
            return candidate

    return None


def extract_rar_to_dir(archive_path, target_dir):
    """Распаковывает rar через UnRAR/WinRAR."""
    extractor = find_rar_extractor()
    if not extractor:
        raise RuntimeError("Для .rar не найден консольный UnRAR, RAR или WinRAR.")

    exe_name = os.path.basename(extractor).casefold()
    command = [extractor, "x", "-o+", "-y"]
    if exe_name == "winrar.exe":
        command.insert(2, "-ibck")
    command.extend([archive_path, target_dir + os.sep])

    result = run_hidden(
        command,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=300
    )
    if result.returncode != 0:
        output = (result.stderr or result.stdout or "").strip()
        if output:
            output = output.splitlines()[-1]
        raise RuntimeError(f"Ошибка распаковки rar: {output or f'код {result.returncode}'}")


def extract_archive_to_report_folder(archive_path):
    """Распаковывает архив так, чтобы итоговая папка не имела лишнего вложенного уровня."""
    archive_path = os.path.abspath(archive_path)
    downloads_dir = os.path.dirname(archive_path)
    archive_name = os.path.basename(archive_path)
    archive_stem, archive_ext = os.path.splitext(archive_name)
    archive_ext = archive_ext.casefold()

    if archive_ext not in ARCHIVE_EXTENSIONS:
        raise RuntimeError(f"Неподдерживаемый тип архива: {archive_ext}")

    staging_dir = tempfile.mkdtemp(prefix="__directory_structure_extract_", dir=downloads_dir)
    try:
        extract_archive_to_dir(archive_path, staging_dir)

        top_entries = os.listdir(staging_dir)
        if len(top_entries) == 1 and os.path.isdir(os.path.join(staging_dir, top_entries[0])):
            result_name = top_entries[0]
            source_dir = os.path.join(staging_dir, result_name)
            print(f"В архиве найдена корневая папка: {result_name}")
        else:
            result_name = archive_stem
            source_dir = staging_dir

        result_dir = make_unique_directory_path(downloads_dir, result_name)
        if os.path.basename(result_dir) != result_name:
            print(f"Имя «{result_name}» уже занято, распаковываю в отдельную папку.")
        os.rename(source_dir, result_dir)
        return result_dir
    finally:
        if os.path.isdir(staging_dir) and is_subpath(staging_dir, downloads_dir):
            shutil.rmtree(staging_dir)


def resolve_archive_path(archive_path, state):
    """Возвращает папку архива, распаковывая только при отсутствии актуального кеша."""
    cached_dir = get_cached_archive_result(state, archive_path)
    if cached_dir:
        print(f"Архив уже распаковывался, использую папку: {cached_dir}")
        return cached_dir

    print(f"Распаковываю архив: {os.path.basename(archive_path)}")
    result_dir = extract_archive_to_report_folder(archive_path)
    remember_archive_result(state, archive_path, result_dir)
    print(f"Архив распакован в папку: {result_dir}")
    return result_dir
