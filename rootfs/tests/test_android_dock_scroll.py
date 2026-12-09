"""验证船坞每批设置后强制回顶、核对卡片对齐、未对齐时放弃本次识别、跳过缺失目标及延迟接线。

Checks the forced scroll-to-top after dock settings, the alignment check, skipped scans while
misaligned, skipped targets and lazy hooks.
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


class DockForceTopTest(unittest.TestCase):
    """覆盖强制回顶、核对与重试。 / Covers the forced scroll, check and retries."""

    def setUp(self):
        adapter.ALIGNMENT.update(ok=True, offset=None, time=0.0)

    def fixture(self, appear=True, at_top=True, names=adapter.SETTERS, hold=True):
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
        scroll.set_top.side_effect = lambda main: calls.append('set_top') or True
        module = Namespace(Dock=Dock, DOCK_SCROLL=scroll, logger=Mock())
        adapter.patch_ap_module(module)
        dock = Dock()
        device = Namespace(screenshot=Mock(), image='frame', drag=Mock(side_effect=lambda *a, **k: calls.append('drag')))
        if hold:
            device.android_drag_hold = Mock(side_effect=lambda *a, **k: calls.append('hold'))
        dock.device = device
        return module, dock, scroll, calls

    def test_drag_is_forced_even_when_scrollbar_reads_top(self):
        # 实测滚动条读数 0.00 时卡片仍上移 40 像素，必须照样拖动。
        _, dock, scroll, calls = self.fixture(at_top=True)
        with patch.object(adapter, 'measure_offset', return_value=0):
            dock.dock_filter_set(index='cv', rarity='common')
        self.assertEqual(calls, ['dock_filter_set', 'hold', 'loading'])
        scroll.set_top.assert_not_called()
        dock.device.android_drag_hold.assert_called_once_with(
            adapter.DRAG_FROM, adapter.DRAG_TO, duration=adapter.DRAG_SECONDS, hold=adapter.HOLD_SECONDS)
        self.assertTrue(adapter.ALIGNMENT['ok'])

    def test_long_list_uses_scrollbar_first_then_forces_drag(self):
        _, dock, scroll, calls = self.fixture(at_top=False)
        with patch.object(adapter, 'measure_offset', return_value=2):
            dock.dock_filter_set()
        self.assertEqual(calls, ['dock_filter_set', 'set_top', 'hold', 'loading'])

    def test_misaligned_retries_until_aligned(self):
        module, dock, _, calls = self.fixture()
        with patch.object(adapter, 'measure_offset', side_effect=[-41, -41, 1]):
            dock.dock_sort_method_dsc_set(False)
        self.assertEqual(calls.count('hold'), 3)
        self.assertTrue(adapter.ALIGNMENT['ok'])
        module.logger.info.assert_any_call('[船坞] 卡片已对齐（偏移 1 px）')

    def test_gives_up_after_attempts_and_gates_scans(self):
        module, dock, _, calls = self.fixture()
        with patch.object(adapter, 'measure_offset', return_value=-41):
            dock.dock_filter_set()
        self.assertEqual(calls.count('hold'), adapter.ALIGN_ATTEMPTS)
        self.assertFalse(adapter.ALIGNMENT['ok'])
        self.assertEqual(adapter.ALIGNMENT['offset'], -41)
        self.assertTrue(adapter.misaligned_recently())

    def test_gate_expires(self):
        adapter.ALIGNMENT.update(ok=False, offset=-41, time=100.0)
        self.assertTrue(adapter.misaligned_recently(now=100.0 + adapter.GATE_SECONDS))
        self.assertFalse(adapter.misaligned_recently(now=101.0 + adapter.GATE_SECONDS))

    def test_empty_list_counts_as_aligned(self):
        _, dock, _, calls = self.fixture(appear=False)
        with patch.object(adapter, 'measure_offset', return_value=None):
            dock.dock_favourite_set(False)
        self.assertEqual(calls.count('hold'), 1)
        self.assertTrue(adapter.ALIGNMENT['ok'])

    def test_batched_settings_force_once_at_the_end(self):
        _, dock, _, calls = self.fixture()
        with patch.object(adapter, 'measure_offset', return_value=0):
            dock.dock_favourite_set(False, wait_loading=False)
            dock.dock_sort_method_dsc_set(True, wait_loading=False)
            dock.dock_filter_set(index='dd', wait_loading=True)
        self.assertEqual(calls.count('hold'), 1)

    def test_backend_without_hold_uses_upstream_drag_with_hold(self):
        _, dock, _, calls = self.fixture(hold=False)
        with patch.object(adapter, 'measure_offset', return_value=0):
            dock.dock_filter_set()
        self.assertIn('drag', calls)
        self.assertEqual(dock.device.drag.call_args.kwargs['hold_duration'], adapter.HOLD_SECONDS)

    def test_failure_never_breaks_the_setter(self):
        module, dock, _, calls = self.fixture()
        dock.device.android_drag_hold.side_effect = RuntimeError('gesture cancelled')
        dock.dock_filter_set()
        self.assertEqual(calls, ['dock_filter_set'])
        self.assertFalse(adapter.ALIGNMENT['ok'])

    def test_patch_is_idempotent(self):
        module, dock, _, calls = self.fixture()
        adapter.patch_ap_module(module)
        with patch.object(adapter, 'measure_offset', return_value=0):
            dock.dock_filter_set()
        self.assertEqual(calls.count('hold'), 1)

    def test_missing_targets_are_skipped_without_breaking_import(self):
        module, dock, _, calls = self.fixture(names=('dock_filter_set',))
        self.assertTrue(module.Dock._android_dock_scroll_adapter)
        self.assertEqual(module.logger.warning.call_count, 2)
        adapter.patch_dock(Namespace(Dock=None, DOCK_SCROLL=None, logger=Mock()))

    def test_install_patches_loaded_module_and_hooks_once(self):
        module, _, _, _ = self.fixture()
        with patch.dict(sys.modules, {adapter.DOCK_TARGET: module}), \
                patch.object(sys, 'meta_path', list(sys.meta_path)):
            adapter.install()
            adapter.install()
            self.assertEqual(sum(getattr(f, '_android_dock_scroll_adapter', False)
                                 for f in sys.meta_path), 1)

    def test_lazy_loader_patches_only_dock_and_scanner_modules(self):
        finder = adapter._Finder()
        with patch.object(adapter.importlib.machinery.PathFinder, 'find_spec') as find:
            self.assertIsNone(finder.find_spec('module.retire.retirement', None))
            find.assert_not_called()
            for target in adapter.TARGETS:
                loader = Mock()
                loader.create_module.return_value = None
                find.return_value = Namespace(loader=loader)
                spec = finder.find_spec(target, ['runtime'])
                with patch.object(adapter, 'patch_ap_module') as connect:
                    spec.loader.exec_module('module')
                    connect.assert_called_once_with('module')


class CardPhaseTest(unittest.TestCase):
    """核对卡片行顶边相对写死网格的偏移。 / Checks the card-row offset measurement."""

    @staticmethod
    def stds(card_tops, height=adapter.VISIBLE_BOTTOM - adapter.VISIBLE_TOP, card_height=207):
        rows = [5.0] * height
        for top in card_tops:
            for y in range(top, top + card_height):
                if adapter.VISIBLE_TOP <= y < adapter.VISIBLE_BOTTOM:
                    rows[y - adapter.VISIBLE_TOP] = 60.0
        return rows

    def test_aligned_grid_reads_zero(self):
        self.assertEqual(adapter.card_phase(self.stds([76, 303])), 0)

    def test_offset_up_is_detected(self):
        self.assertEqual(adapter.card_phase(self.stds([35, 262, 489])), -41)

    def test_blank_page_has_no_offset(self):
        self.assertIsNone(adapter.card_phase([5.0] * 569))

    def test_alignment_tolerance(self):
        self.assertTrue(adapter.is_aligned(None))
        self.assertTrue(adapter.is_aligned(adapter.ALIGN_TOLERANCE))
        self.assertFalse(adapter.is_aligned(-41))


class ScannerGateTest(unittest.TestCase):
    """未对齐时扫描返回空，且不平移网格。 / Scans return nothing while misaligned, grids never move."""

    def setUp(self):
        adapter.ALIGNMENT.update(ok=True, offset=None, time=0.0)

    def fixture(self):
        class ShipScanner:
            def __init__(self):
                self.move = Mock()

            def scan(self, image, cached=False, output=False):
                return ['ship']

        class DockScanner:
            def __init__(self):
                self.scanner = ShipScanner()

        module = Namespace(ShipScanner=ShipScanner, DockScanner=DockScanner, logger=Mock())
        adapter.patch_scanner(module)
        return module

    def test_scans_pass_through_when_aligned(self):
        module = self.fixture()
        scanner = module.ShipScanner()
        self.assertEqual(scanner.scan('image'), ['ship'])
        scanner.move.assert_not_called()

    def test_scans_are_skipped_while_misaligned(self):
        module = self.fixture()
        adapter.ALIGNMENT.update(ok=False, offset=-41, time=adapter.time.monotonic())
        scanner = module.ShipScanner()
        self.assertEqual(scanner.scan('image'), [])
        scanner.move.assert_not_called()

    def test_dock_scanner_inner_scanner_is_exempt(self):
        module = self.fixture()
        adapter.ALIGNMENT.update(ok=False, offset=-41, time=adapter.time.monotonic())
        self.assertEqual(module.DockScanner().scanner.scan('image'), ['ship'])

    def test_no_grid_shifting_remains(self):
        source = Path(adapter.__file__).read_text(encoding='utf-8')
        for removed in ('detect_offset', 'grid_offset', '_android_grid_offset', '.move(('):
            self.assertNotIn(removed, source)

    def test_scanner_patch_is_idempotent_and_skips_missing_targets(self):
        module = self.fixture()
        scan = module.ShipScanner.scan
        adapter.patch_scanner(module)
        self.assertIs(module.ShipScanner.scan, scan)
        adapter.patch_scanner(Namespace(ShipScanner=None, logger=Mock()))


if __name__ == '__main__':
    unittest.main()
