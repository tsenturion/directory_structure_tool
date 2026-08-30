import os
import re
import sys


def _expand_user_dir(value, home):
    value = value.strip().strip('"').strip("'")
    value = value.replace("${HOME}", home).replace("$HOME", home)
    return os.path.abspath(os.path.expanduser(value))


def default_downloads_dir(env=None, home=None, platform_name=None):
    """Возвращает системную папку загрузок для текущей платформы."""
    env = os.environ if env is None else env
    home = os.path.expanduser("~") if home is None else home
    platform_name = sys.platform if platform_name is None else platform_name

    configured = env.get("DIRECTORY_STRUCTURE_DOWNLOADS_DIR")
    if configured:
        return _expand_user_dir(configured, home)

    if platform_name.startswith("linux"):
        config_home = env.get("XDG_CONFIG_HOME") or os.path.join(home, ".config")
        user_dirs_path = os.path.join(config_home, "user-dirs.dirs")
        try:
            with open(user_dirs_path, "r", encoding="utf-8") as user_dirs:
                for line in user_dirs:
                    match = re.match(r'^\s*XDG_DOWNLOAD_DIR\s*=\s*(.+?)\s*$', line)
                    if match:
                        return _expand_user_dir(match.group(1), home)
        except OSError:
            pass

    return os.path.abspath(os.path.join(home, "Downloads"))


IGNORED_DIRS = {
    '.git',
    'bin',
    '__pycache__',
    '.idea',
    '.pytest_cache',
    '.venv',
    'node_modules',
    'l',
    'obj',
    'dist',
    #'stages',
    #'chunking_stages',
    #'embedding_stages',
    #'agent_app',
    'rag_data_prep.egg-info',
    'data',
    #'playbooks',
    'mlruns',
    'artifacts',
    '.ruff_cache',
    '.hypothesis'
}

IGNORED_FILE_EXTENSIONS = {'.user'}
IGNORED_FILES = {
    'package-lock.json',
    'uv.lock',
    '.DS_Store',
    '.directory_structure_state.json',
    '00-network-check.yaml',
    'k8s_full_cleanup.yaml'
}
# При True файлы и папки, исключенные правилами .gitignore, не попадают в отчет.
RESPECT_GITIGNORE = True
#NAMES_ONLY_DIRS = {'swaggerui'}
NAMES_ONLY_DIRS = {}
# Хардкод-настройки запуска
OUTPUT_FILENAME = "directory_structure.txt"
PACKAGE_DIR = os.path.dirname(os.path.abspath(__file__))
SCRIPT_DIR = os.path.dirname(PACKAGE_DIR)
STATE_FILE = os.path.join(SCRIPT_DIR, ".directory_structure_state.json")
DOWNLOADS_DIR = default_downloads_dir()
REPOSITORY_CACHE_DIR = os.path.join(SCRIPT_DIR, ".directory_structure_repos")
ARCHIVE_EXTENSIONS = {'.zip', '.rar', '.7z'}
TEXT_ENCODINGS = ("utf-8-sig", "utf-16", "cp1251")
BINARY_CHECK_BYTES = 4096
