"""验证船坞改完筛选后滚回顶部、扫描前按截图对齐卡片网格、跳过缺失目标及延迟接线。

Checks scroll-to-top after filter changes, card grid alignment before scans, skipped targets and lazy hooks.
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
        bare = Namespace(__name__=adapter.DOCK_TARGET, logger=Mock())
        adapter.patch_ap_module(bare)
        bare.logger.warning.assert_called_once()

    def test_install_patches_loaded_module_and_hooks_once(self):
        module, _, _, _ = self.fixture()
        with patch.dict(sys.modules, {adapter.DOCK_TARGET: module}), \
                patch.object(sys, 'meta_path', list(sys.meta_path)):
            adapter.install()
            adapter.install()
            self.assertEqual(sum(getattr(f, '_android_dock_scroll_adapter', False)
                                 for f in sys.meta_path), 1)

    def test_lazy_loader_patches_only_dock_and_scanner_modules(self):
        loader = Mock()
        loader.create_module.return_value = None
        finder = adapter._Finder()
        with patch.object(adapter.importlib.machinery.PathFinder, 'find_spec') as find:
            self.assertIsNone(finder.find_spec('module.device.device', None))
            find.assert_not_called()
            find.side_effect = lambda *args: Namespace(loader=loader)
            self.assertIsNotNone(finder.find_spec(adapter.SCANNER_TARGET, ['runtime']))
            found = finder.find_spec(adapter.DOCK_TARGET, ['runtime'])
            module = Namespace()
            with patch.object(adapter, 'patch_ap_module') as connect:
                found.loader.exec_module(module)
                loader.exec_module.assert_called_once_with(module)
                connect.assert_called_once_with(module)


def synthetic_std(offset, rows=3, empty_after=None):
    """按写死网格加偏移构造逐行标准差：卡片行高、空白行低。 / Synthetic per-row std for cards at an offset."""
    height = adapter.VISIBLE_BOTTOM - adapter.VISIBLE_TOP
    std = [5.0] * height
    for row in range(-1, rows + 1):
        if empty_after is not None and row >= empty_after:
            break
        top = adapter.GRID_TOP + offset + row * adapter.ROW_PITCH
        for y in range(top, top + 204):
            if adapter.VISIBLE_TOP <= y < adapter.VISIBLE_BOTTOM:
                std[y - adapter.VISIBLE_TOP] = 60.0
    return std


class DockGridAlignmentTest(unittest.TestCase):
    """覆盖卡片网格偏移检测与扫描器平移。 / Covers grid offset detection and scanner shifting."""

    def test_phase_matches_card_offset(self):
        for offset in (0, -40, -41, 30, 100, -100):
            with self.subTest(offset=offset):
                self.assertEqual(adapter.card_phase(synthetic_std(offset)), offset)

    def test_single_row_page_reads_zero(self):
        self.assertEqual(adapter.card_phase(synthetic_std(0, empty_after=1)), 0)

    def test_blank_page_has_no_phase(self):
        self.assertIsNone(adapter.card_phase([5.0] * 400))

    def test_offset_keeps_both_rows_visible(self):
        # 首行顶边被标题栏遮住时改用下一行，两行属性条都在可见范围内。
        self.assertEqual(adapter.grid_offset(-41), -41 + adapter.ROW_PITCH)
        self.assertEqual(adapter.grid_offset(0), 0)
        self.assertEqual(adapter.grid_offset(30), 30)
        for phase in range(-113, 114):
            offset = adapter.grid_offset(phase)
            top = adapter.GRID_TOP + offset
            self.assertGreaterEqual(top, adapter.VISIBLE_TOP)
            self.assertLessEqual(top + adapter.ROW_PITCH + adapter.CARD_STRIP, adapter.VISIBLE_BOTTOM)

    def test_detect_offset_on_image(self):
        try:
            import numpy as np
        except ImportError:
            self.skipTest('numpy unavailable')
        for offset, expected in ((0, 0), (-40, 187), (30, 30)):
            with self.subTest(offset=offset):
                image = np.full((720, 1280, 3), 40, dtype=np.uint8)
                rng = np.random.default_rng(offset + 100)
                for row in range(-1, 4):
                    top = adapter.GRID_TOP + offset + row * adapter.ROW_PITCH
                    for column in range(7):
                        x = int(93 + column * (164 + 2 / 3))
                        y0, y1 = max(top, 0), min(top + 204, 720)
                        if y1 > y0:
                            image[y0:y1, x:x + 138] = rng.integers(0, 255, (y1 - y0, 138, 3))
                self.assertEqual(adapter.detect_offset(image), expected)

    def scanner_module(self):
        moves = []

        class ShipScanner:
            def __init__(self):
                self.grids_moved = 0

            def scan(self, image, cached=False, output=True):
                return ('scanned', self.grids_moved)

            def move(self, vector):
                moves.append(vector)
                self.grids_moved += vector[1]

        class DockScanner:
            def __init__(self):
                self.scanner = ShipScanner()

        module = Namespace(__name__=adapter.SCANNER_TARGET, ShipScanner=ShipScanner,
                           DockScanner=DockScanner, logger=Mock())
        adapter.patch_ap_module(module)
        return module, moves

    def test_scanner_moves_by_delta_and_returns_to_zero(self):
        module, moves = self.scanner_module()
        scanner = module.ShipScanner()
        with patch.object(adapter, 'detect_offset', side_effect=[187, 187, 0]):
            self.assertEqual(scanner.scan('img'), ('scanned', 187))
            self.assertEqual(scanner.scan('img'), ('scanned', 187))
            self.assertEqual(scanner.scan('img'), ('scanned', 0))
        self.assertEqual(moves, [(0, 187), (0, -187)])

    def test_dock_scanner_inner_scanner_is_not_aligned(self):
        module, moves = self.scanner_module()
        dock_scanner = module.DockScanner()
        with patch.object(adapter, 'detect_offset', return_value=187) as detect:
            dock_scanner.scanner.scan('img')
            detect.assert_not_called()
        self.assertEqual(moves, [])

    def test_detection_error_keeps_position(self):
        module, moves = self.scanner_module()
        scanner = module.ShipScanner()
        with patch.object(adapter, 'detect_offset', side_effect=RuntimeError('bad image')):
            self.assertEqual(scanner.scan('img'), ('scanned', 0))
        self.assertEqual(moves, [])
        module.logger.warning.assert_called()

    def test_scanner_patch_is_idempotent_and_skips_missing_targets(self):
        module, moves = self.scanner_module()
        adapter.patch_ap_module(module)
        scanner = module.ShipScanner()
        with patch.object(adapter, 'detect_offset', return_value=30):
            scanner.scan('img')
        self.assertEqual(moves, [(0, 30)])
        bare = Namespace(__name__=adapter.SCANNER_TARGET, logger=Mock(), ShipScanner=type('S', (), {}))
        adapter.patch_ap_module(bare)
        bare.logger.warning.assert_called_once()


if __name__ == '__main__':
    unittest.main()
