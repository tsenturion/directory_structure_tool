import json
import os
import stat
import sys

from .config import STATE_FILE


def load_state(state_file=STATE_FILE):
    """Загружает состояние прошлых запусков."""
    try:
        with open(state_file, "r", encoding="utf-8") as state_file_obj:
            state = json.load(state_file_obj)
        if isinstance(state, dict):
            return state
    except (OSError, json.JSONDecodeError):
        pass
    return {}


def save_state(state, state_file=STATE_FILE):
    """Сохраняет состояние прошлых запусков."""
    with open(state_file, "w", encoding="utf-8") as state_file_obj:
        json.dump(state, state_file_obj, ensure_ascii=False, indent=2)


def archive_cache_key(archive_path, platform_name=None):
    """Возвращает ключ архива с учетом регистрозависимости файловой системы."""
    resolved_path = os.path.abspath(archive_path)
    platform_name = sys.platform if platform_name is None else platform_name
    if platform_name.startswith("win"):
        return resolved_path.casefold()
    return resolved_path


def get_archive_signature(archive_path):
    """Возвращает признаки архива, по которым видно, менялся ли файл."""
    archive_stat = os.stat(archive_path)
    return {
        "path": os.path.abspath(archive_path),
        "size": archive_stat.st_size,
        "mtime_ns": archive_stat.st_mtime_ns,
    }


def _result_directory_id(path):
    """Отличает папку распаковки от новой папки по тому же пути."""
    info = os.stat(path)
    if not stat.S_ISDIR(info.st_mode):
        return None
    return [info.st_dev, info.st_ino, getattr(info, "st_birthtime_ns", info.st_ctime_ns)]


def get_cached_archive_result(state, archive_path):
    """Повторно использует только подтверждённую распаковку неизменённого архива."""
    archive_info = state.get("archives", {}).get(archive_cache_key(archive_path))
    if not isinstance(archive_info, dict):
        return None

    result_dir = archive_info.get("result_dir")
    # Старые записи могли привязать чужую папку по одному лишь совпадению имени.
    result_id = archive_info.get("result_dir_id")
    if not result_dir or not result_id:
        return None

    try:
        signature = get_archive_signature(archive_path)
        if (
            archive_info.get("size") == signature["size"]
            and archive_info.get("mtime_ns") == signature["mtime_ns"]
            and result_id == _result_directory_id(result_dir)
        ):
            return result_dir
    except OSError:
        return None
    return None


def remember_archive_result(state, archive_path, result_dir):
    """Запоминает, куда был распакован конкретный архив."""
    signature = get_archive_signature(archive_path)
    signature["result_dir"] = os.path.abspath(result_dir)
    signature["result_dir_id"] = _result_directory_id(result_dir)
    state.setdefault("archives", {})[archive_cache_key(archive_path)] = signature
    state["last_archive_path"] = signature["path"]
    state["last_archive_result_dir"] = signature["result_dir"]


def get_last_report_path(state):
    """Возвращает последний путь, по которому успешно строился отчет."""
    last_path = state.get("last_report_path")
    if last_path and os.path.isdir(last_path):
        return last_path
    return None
