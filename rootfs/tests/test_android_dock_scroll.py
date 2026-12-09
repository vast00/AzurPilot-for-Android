"""验证船坞改完筛选后滚回顶部、跳过缺失目标及延迟接线。

Checks that the dock scrolls back to the top after filter changes, skips missing targets, and hooks lazily.
"""

import importlib.util
from pathlib import Path
import sys
from types import SimpleNamespace as Namespace
import unittest
from unittest.mock import Mock, patch

SPEC = importlib.util.spec_from_file_location(
    'android_dock_scroll', Path(__file__).parents[1] / 'overlays/android_dock_scroll.py'
)
adapter = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(adapter)


class DockScrollAdapterTest(unittest.TestCase):
    """覆盖对齐时机与兼容性。 / Covers alignment timing and compatibility."""

    def fixture(self, appear=True, at_top=False, dragged=1, names=adapter.SETTERS):
        """提供只暴露上游船坞契约的模块。 / Provides the upstream dock contract."""
        calls = []

        class Dock:
            pass

        def make(name):
            if name == 'dock_filter_set':
                def setter(self, sort='level', index='all', faction='all', rarity='all',
                           extra='no_limit', wait_loading=True, reset_index=False):
                    calls.append(name)
            else:
                def setter(self, enable=True, wait_loading=True):
                    calls.append(name)
            return setter

        for name in names:
            setattr(Dock, name, make(name))
        Dock.handle_dock_cards_loading = lambda self, skip_first_screenshot=True: calls.append('loading')
        scroll = Mock()
        scroll.appear.return_value = appear
        scroll.at_top.return_value = at_top
        scroll.set_top.side_effect = lambda main: calls.append('set_top') or dragged
        module = Namespace(Dock=Dock, DOCK_SCROLL=scroll, logger=Mock())
        adapter.patch_ap_module(module)
        dock = Dock()
        dock.device = Namespace(screenshot=Mock())
        return module, dock, scroll, calls

    def test_filter_change_scrolls_to_top_then_waits_for_cards(self):
        _, dock, scroll, calls = self.fixture()
        dock.dock_filter_set(index='cv', rarity='common')
        self.assertEqual(calls, ['dock_filter_set', 'set_top', 'loading'])
        scroll.set_top.assert_called_once_with(main=dock)

    def test_batched_settings_align_once_at_the_end(self):
        _, dock, scroll, calls = self.fixture()
        dock.dock_favourite_set(False, wait_loading=False)
        dock.dock_sort_method_dsc_set(True, wait_loading=False)
        dock.dock_filter_set()
        self.assertEqual(calls, ['dock_favourite_set', 'dock_sort_method_dsc_set',
                                 'dock_filter_set', 'set_top', 'loading'])

    def test_sort_retry_with_default_wait_aligns(self):
        _, dock, _, calls = self.fixture()
        dock.dock_sort_method_dsc_set(False)
        self.assertEqual(calls, ['dock_sort_method_dsc_set', 'set_top', 'loading'])

    def test_list_at_top_or_without_scrollbar_is_left_alone(self):
        for appear, at_top in ((True, True), (False, False)):
            with self.subTest(appear=appear, at_top=at_top):
                _, dock, scroll, calls = self.fixture(appear=appear, at_top=at_top)
                dock.dock_filter_set()
                self.assertEqual(calls, ['dock_filter_set'])
                scroll.set_top.assert_not_called()

    def test_no_drag_skips_reloading(self):
        _, dock, _, calls = self.fixture(dragged=0)
        dock.dock_filter_set()
        self.assertEqual(calls, ['dock_filter_set', 'set_top'])

    def test_patch_is_idempotent(self):
        module, dock, _, calls = self.fixture()
        adapter.patch_ap_module(module)
        dock.dock_filter_set()
        self.assertEqual(calls.count('set_top'), 1)

    def test_missing_targets_are_skipped_without_breaking_import(self):
        module, dock, _, calls = self.fixture(names=('dock_filter_set',))
        self.assertTrue(module.logger.warning.called)
        dock.dock_filter_set()
        self.assertEqual(calls, ['dock_filter_set', 'set_top', 'loading'])
        bare = Namespace(logger=Mock())
        adapter.patch_ap_module(bare)
        bare.logger.warning.assert_called_once()

    def test_install_patches_loaded_module_and_hooks_once(self):
        module, _, _, _ = self.fixture()
        with patch.dict(sys.modules, {adapter.TARGET: module}), \
                patch.object(sys, 'meta_path', list(sys.meta_path)):
            adapter.install()
            adapter.install()
            self.assertEqual(sum(getattr(f, '_android_dock_scroll_adapter', False)
                                 for f in sys.meta_path), 1)

    def test_lazy_loader_patches_only_the_dock_module(self):
        loader = Mock()
        loader.create_module.return_value = None
        finder = adapter._Finder()
        with patch.object(adapter.importlib.machinery.PathFinder, 'find_spec') as find:
            self.assertIsNone(finder.find_spec('module.retire.scanner', None))
            find.assert_not_called()
            find.return_value = Namespace(loader=loader)
            found = finder.find_spec(adapter.TARGET, ['runtime'])
            module = Namespace()
            with patch.object(adapter, 'patch_ap_module') as connect:
                found.loader.exec_module(module)
                loader.exec_module.assert_called_once_with(module)
                connect.assert_called_once_with(module)


if __name__ == '__main__':
    unittest.main()
