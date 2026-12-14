"""验证只在选船扫描前强制回顶：设置与清空筛选不滑动、每次选船只拖一次、排序改变后再回顶、
未对齐时放弃本次识别、跳过缺失目标及延迟接线。

Checks the forced scroll only before pick scans: settings and filter resets never scroll, one drag
per pick, another after a sort change, skipped scans while misaligned, skipped targets and lazy hooks.
"""

import importlib.util
from pathlib import Path
import sys
from types import SimpleNamespace as Namespace
import unittest
from unittest.mock import Mock, patch

SPEC = importlib.util.spec_from_file_location(
    'android_dock_scroll', Path(__file__).resolve().parents[2] / 'runtime/overlays/android_dock_scroll.py'
)
adapter = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(adapter)


class PickScrollTest(unittest.TestCase):
    """覆盖选船期间的回顶时机。 / Covers when the dock scrolls during picks."""

    def setUp(self):
        adapter.SELECTION.update(main=None, pending=False, ok=True, offset=None, busy=False)
        self.calls = []
        calls = self.calls

        class Dock:
            def dock_favourite_set(self, enable=True, wait_loading=True):
                calls.append('favourite')

            def dock_sort_method_dsc_set(self, enable=True, wait_loading=True):
                calls.append('sort')

            def dock_filter_set(self, sort='level', index='all', faction='all', rarity='all',
                                extra='no_limit', wait_loading=True, reset_index=False):
                calls.append('filter')

            def handle_dock_cards_loading(self, skip_first_screenshot=True):
                # 上游等待加载时会自己扫描；回顶期间的这类扫描不能再触发回顶。
                ShipScanner().scan('loading')
                calls.append('loading')

        class ShipScanner:
            def scan(self, image, cached=False, output=False):
                calls.append(('scan', image))
                return ['ship']

        class DockScanner:
            def __init__(self):
                self.scanner = ShipScanner()

        class FleetSelectionMixin:
            def get_common_rarity_cv(self, lv=31, emotion=16):
                self.dock_favourite_set(False, wait_loading=False)
                self.dock_sort_method_dsc_set(False, wait_loading=False)
                self.dock_filter_set(index='cv')
                first = ShipScanner().scan(self.device.image)
                # 同一次选船内等心情的重复扫描 / repeated scans within one pick
                ShipScanner().scan(self.device.image)
                return first

        class GemsFarming(Dock, FleetSelectionMixin):
            def get_common_rarity_dd(self, emotion=16):
                self.dock_filter_set(index='dd')
                ships = ShipScanner().scan(self.device.image)
                # 「倒序」重试 / the descending retry
                self.dock_sort_method_dsc_set(False)
                return ships + ShipScanner().scan(self.device.image)

            def _dock_reset(self):
                self.dock_filter_set(wait_loading=False)
                self.dock_sort_method_dsc_set(wait_loading=False)

        scroll = Mock()
        scroll.appear.return_value = True
        scroll.at_top.return_value = True
        self.scroll = scroll
        logger = Mock()
        self.dock_module = Namespace(__name__=adapter.DOCK_TARGET, Dock=Dock, DOCK_SCROLL=scroll, logger=logger)
        self.scanner_module = Namespace(__name__=adapter.SCANNER_TARGET, ShipScanner=ShipScanner,
                                        DockScanner=DockScanner, logger=logger)
        self.selection_module = Namespace(__name__=adapter.SELECTION_TARGET,
                                          FleetSelectionMixin=FleetSelectionMixin, logger=logger)
        self.gems_module = Namespace(__name__=adapter.GEMS_TARGET, GemsFarming=GemsFarming, logger=logger)
        for module in (self.dock_module, self.scanner_module, self.selection_module, self.gems_module):
            adapter.patch_ap_module(module)
        self.modules = patch.dict(sys.modules, {adapter.DOCK_TARGET: self.dock_module})
        self.modules.start()
        self.addCleanup(self.modules.stop)
        self.logger = logger
        self.GemsFarming = GemsFarming
        self.DockScanner = DockScanner
        self.ShipScanner = ShipScanner
        farm = GemsFarming()
        farm.device = Namespace(screenshot=Mock(), image='frame',
                                android_drag_hold=Mock(side_effect=lambda *a, **k: calls.append('hold')),
                                drag=Mock(side_effect=lambda *a, **k: calls.append('drag')))
        self.farm = farm

    def test_settings_and_filter_reset_never_scroll(self):
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.farm._dock_reset()
            self.farm.dock_favourite_set(False)
            self.farm.dock_sort_method_dsc_set(True)
            self.farm.dock_filter_set(index='cv')
            self.ShipScanner().scan('outside a pick')
        self.assertNotIn('hold', self.calls)
        self.scroll.set_top.assert_not_called()

    def test_flagship_pick_scrolls_once_before_its_scans(self):
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.assertEqual(self.farm.get_common_rarity_cv(), ['ship'])
        self.assertEqual(self.calls.count('hold'), 1)
        # 设置在前、回顶其次、选船扫描在后 / settings, then the scroll, then the pick scans
        first_hold = self.calls.index('hold')
        self.assertLess(self.calls.index('filter'), first_hold)
        self.assertLess(first_hold, self.calls.index(('scan', 'frame')))
        self.assertEqual(self.calls.count(('scan', 'frame')), 2)
        self.logger.info.assert_any_call('[船坞] 卡片已对齐（偏移 0 px）')

    def test_sort_change_within_a_pick_scrolls_again(self):
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.farm.get_common_rarity_dd()
        self.assertEqual(self.calls.count('hold'), 2)

    def test_loading_scans_while_scrolling_do_not_recurse(self):
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.farm.get_common_rarity_cv()
        self.assertEqual(self.calls.count(('scan', 'loading')), 1)

    def test_scrollbar_far_from_top_is_dragged_first(self):
        self.scroll.at_top.return_value = False
        self.scroll.set_top.side_effect = lambda main: self.calls.append('set_top')
        with patch.object(adapter, 'measure_offset', return_value=2):
            self.farm.get_common_rarity_cv()
        self.assertLess(self.calls.index('set_top'), self.calls.index('hold'))

    def test_misaligned_retries_until_aligned(self):
        with patch.object(adapter, 'measure_offset', side_effect=[-41, -41, 1]):
            self.assertEqual(self.farm.get_common_rarity_cv(), ['ship'])
        self.assertEqual(self.calls.count('hold'), 3)

    def test_gives_up_and_skips_the_pick_scans(self):
        with patch.object(adapter, 'measure_offset', return_value=-41):
            self.assertEqual(self.farm.get_common_rarity_cv(), [])
        self.assertEqual(self.calls.count('hold'), adapter.ALIGN_ATTEMPTS)
        self.assertNotIn(('scan', 'frame'), self.calls)
        # 下一次选船重新判断 / the next pick checks again
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.assertEqual(self.farm.get_common_rarity_cv(), ['ship'])

    def test_state_is_cleared_after_a_pick(self):
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.farm.get_common_rarity_cv()
        self.assertIsNone(adapter.SELECTION['main'])
        self.assertFalse(adapter.SELECTION['pending'])

    def test_failure_never_breaks_the_pick(self):
        self.farm.device.android_drag_hold.side_effect = RuntimeError('gesture cancelled')
        self.assertEqual(self.farm.get_common_rarity_cv(), [])
        self.assertIsNone(adapter.SELECTION['main'])

    def test_backend_without_hold_uses_upstream_drag_with_hold(self):
        del self.farm.device.android_drag_hold
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.farm.get_common_rarity_cv()
        self.assertEqual(self.farm.device.drag.call_args.kwargs['hold_duration'], adapter.HOLD_SECONDS)

    def test_dock_scanner_inner_scanner_is_exempt(self):
        # 跨页扫描即使发生在选船期间也不触发回顶 / paged scans never trigger the scroll
        adapter.SELECTION.update(main=self.farm, pending=True)
        self.assertEqual(self.DockScanner().scanner.scan('page'), ['ship'])
        self.assertNotIn('hold', self.calls)

    def test_patches_are_idempotent(self):
        for module in (self.dock_module, self.scanner_module, self.selection_module, self.gems_module):
            adapter.patch_ap_module(module)
        with patch.object(adapter, 'measure_offset', return_value=0):
            self.farm.get_common_rarity_cv()
        self.assertEqual(self.calls.count('hold'), 1)

    def test_missing_targets_are_skipped_without_breaking_import(self):
        logger = Mock()
        adapter.patch_picker(Namespace(__name__=adapter.GEMS_TARGET, GemsFarming=object, logger=logger),
                             'GemsFarming', 'get_common_rarity_dd')
        adapter.patch_dock(Namespace(Dock=None, logger=logger))
        adapter.patch_scanner(Namespace(ShipScanner=None, logger=logger))
        self.assertEqual(logger.warning.call_count, 3)

    def test_no_grid_shifting_remains(self):
        source = Path(adapter.__file__).read_text(encoding='utf-8')
        for removed in ('detect_offset', 'grid_offset', '_android_grid_offset', '.move(('):
            self.assertNotIn(removed, source)

    def test_install_patches_loaded_modules_and_hooks_once(self):
        with patch.dict(sys.modules, {adapter.SCANNER_TARGET: self.scanner_module}), \
                patch.object(sys, 'meta_path', list(sys.meta_path)):
            adapter.install()
            adapter.install()
            self.assertEqual(sum(getattr(f, '_android_dock_scroll_adapter', False)
                                 for f in sys.meta_path), 1)

    def test_lazy_loader_patches_only_target_modules(self):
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


if __name__ == '__main__':
    unittest.main()
