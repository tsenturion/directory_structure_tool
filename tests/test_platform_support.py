import os
import tempfile
import unittest
from unittest.mock import Mock, patch

from directory_structure_tool import archives, clipboard
from directory_structure_tool.config import default_downloads_dir
from directory_structure_tool.state import archive_cache_key


class PlatformSupportTests(unittest.TestCase):
    def test_linux_downloads_dir_uses_xdg_user_dirs(self):
        with tempfile.TemporaryDirectory() as home:
            config_dir = os.path.join(home, ".config")
            os.makedirs(config_dir)
            with open(os.path.join(config_dir, "user-dirs.dirs"), "w", encoding="utf-8") as file:
                file.write('XDG_DOWNLOAD_DIR="$HOME/Загрузки"\n')

            result = default_downloads_dir(env={}, home=home, platform_name="linux")

        self.assertEqual(result, os.path.join(home, "Загрузки"))

    def test_downloads_dir_allows_environment_override(self):
        with tempfile.TemporaryDirectory() as home:
            result = default_downloads_dir(
                env={"DIRECTORY_STRUCTURE_DOWNLOADS_DIR": "$HOME/incoming"},
                home=home,
                platform_name="linux",
            )

        self.assertEqual(result, os.path.join(home, "incoming"))

    def test_linux_clipboard_uses_available_wayland_command(self):
        completed = Mock(returncode=0)
        with (
            patch.object(clipboard.os, "name", "posix"),
            patch.object(clipboard.sys, "platform", "linux"),
            patch.object(clipboard.shutil, "which", side_effect=lambda name: "/usr/bin/wl-copy" if name == "wl-copy" else None),
            patch.object(clipboard, "run_hidden", return_value=completed) as run,
        ):
            self.assertTrue(clipboard.copy_text_to_clipboard("текст"))

        run.assert_called_once()
        self.assertEqual(run.call_args.args[0], ["/usr/bin/wl-copy"])
        self.assertEqual(run.call_args.kwargs["input"], "текст")

    def test_linux_rar_extractor_finds_unrar_without_exe_suffix(self):
        with (
            patch.object(archives.os, "name", "posix"),
            patch.object(archives.shutil, "which", side_effect=lambda name: "/usr/bin/unrar" if name == "unrar" else None),
            patch.object(archives.os.path, "isfile", return_value=True),
        ):
            self.assertEqual(archives.find_rar_extractor(), os.path.abspath("/usr/bin/unrar"))

    def test_archive_cache_key_preserves_case_on_linux(self):
        upper = archive_cache_key("Project/Work.ZIP", platform_name="linux")
        lower = archive_cache_key("project/work.zip", platform_name="linux")

        self.assertNotEqual(upper, lower)

    def test_archive_cache_key_ignores_case_on_windows(self):
        upper = archive_cache_key("Project/Work.ZIP", platform_name="win32")
        lower = archive_cache_key("project/work.zip", platform_name="win32")

        self.assertEqual(upper, lower)


if __name__ == "__main__":
    unittest.main()
