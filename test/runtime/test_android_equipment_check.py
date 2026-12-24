"""验证导入装备码前的核对：对得上才导入，缺装备重填一次后停用任务，两排用同一判断。

Checks the pre-import comparison: import only on a match, stop after one retry, one judge for both rows.
"""

import importlib.util
from pathlib import Path
import sys
from types import ModuleType, SimpleNamespace as Namespace
import unittest
from unittest.mock import Mock, patch

SPEC = importlib.util.spec_from_file_location(
    'android_equipment_check',
    Path(__file__).resolve().parents[2] / 'runtime/overlays/android_equipment_check.py'
)
check = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(check)

BUTTONS = list(range(5))


class TaskEnd(Exception):
    pass


class EquipmentCheckTest(unittest.TestCase):
    """用按行编号的假画面覆盖核对流程。 / Drives the check with fake frames indexed by row."""

    def setUp(self):
        self.enterContext(patch.object(check, 'READ_TIMEOUT', 0.05))
        equipment = ModuleType('module.equipment.equipment_code')
        equipment.EQUIPMENT_PREVIEW_OCCUPIED = BUTTONS
        self.enterContext(patch.dict(sys.modules, {
            'module': ModuleType('module'), 'module.equipment': ModuleType('module.equipment'),
            'module.equipment.equipment_code': equipment,
        }))
        self.enterContext(patch.object(check, '_save_screenshot', return_value='shot.png'))
        self.entered = entered = []

        class GemsEquipmentHandler:
            def _code_input(self, code):
                entered.append(code)
                self.frames = self.pages.pop(0) if len(self.pages) > 1 else self.pages[0]
                return True

            def _code_preview_clear(self):
                return True

            def _code_preview_slot_occupied(self, button):
                return self.device.image[0][button]

        check.patch_ap_module(Namespace(GemsEquipmentHandler=GemsEquipmentHandler, logger=Mock()))
        self.handler = GemsEquipmentHandler()
        self.handler._code_exit = Mock()
        self.handler.ui_goto_main = Mock()
        self.handler.config = Namespace(task=Namespace(command='GemsFarming'), Scheduler_Enable=True,
                                        task_stop=Mock(side_effect=TaskEnd))

    def enter(self, *pages):
        """每个 page 是一次填码后的帧列表，帧为 (装备码排, 导入结果排)。 / Frames per code entry."""
        handler = self.handler
        handler.pages = [list(page) for page in pages]

        def screenshot():
            code, result = handler.frames.pop(0) if len(handler.frames) > 1 else handler.frames[0]
            # 第 0 行是装备码，偏移 RESULT_ROW_OFFSET 行是导入结果。
            handler.device.image = [code] + [None] * (check.RESULT_ROW_OFFSET - 1) + [result]

        handler.device = Namespace(image=None, screenshot=screenshot)
        return handler._code_input('code')

    def test_matching_rows_import(self):
        row = (0, 1, 0, 1, 1)
        self.assertTrue(self.enter([(row, row)]))
        self.assertEqual(self.entered, ['code'])
        self.assertTrue(self.handler.config.Scheduler_Enable)

    def test_missing_gear_retries_once_then_disables_the_task(self):
        with self.assertRaises(TaskEnd):
            self.enter([((1, 1, 1, 1, 1), (0, 1, 1, 0, 0))])
        self.assertEqual(self.entered, ['code', 'code'])
        self.assertFalse(self.handler.config.Scheduler_Enable)
        self.handler.ui_goto_main.assert_called_once()

    def test_retry_that_matches_imports(self):
        row = (1, 1, 1, 1, 1)
        self.assertTrue(self.enter([(row, (0,) * 5)], [(row, row)]))
        self.assertTrue(self.handler.config.Scheduler_Enable)

    def test_unstable_reading_stops(self):
        row = (1, 1, 1, 1, 1)
        with self.assertRaises(TaskEnd):
            self.enter([(row, row), (row, (0,) * 5)] * 200000)
        self.assertFalse(self.handler.config.Scheduler_Enable)

    def test_leaving_the_page_failing_still_stops(self):
        self.handler._code_exit.side_effect = RuntimeError('stuck')
        with self.assertRaises(TaskEnd):
            self.enter([((1,) * 5, (0,) * 5)])
        self.assertFalse(self.handler.config.Scheduler_Enable)

    def test_other_tasks_are_not_checked(self):
        self.handler.config.task.command = 'ThreeOilLowCost'
        self.assertTrue(self.enter([((1,) * 5, (0,) * 5)]))
        self.assertTrue(self.handler.config.Scheduler_Enable)

    def test_frame_is_restored_after_reading_the_result_row(self):
        frame = [(1,) * 5] + [None] * (check.RESULT_ROW_OFFSET - 1) + [(0,) * 5]
        self.handler.device = Namespace(image=frame)
        self.assertFalse(check.result_slot_occupied(self.handler, 0))
        self.assertIs(self.handler.device.image, frame)


if __name__ == '__main__':
    unittest.main()
