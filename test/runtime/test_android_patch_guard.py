"""验证 fork 补丁失效就停：停用相关任务、全局补丁停止调度器、入口缺失时启动失败。

Checks that a fork patch not in effect stops its tasks, the scheduler, or the scheduler start.
"""

import importlib.util
from pathlib import Path
from types import SimpleNamespace as Namespace
import unittest
from unittest.mock import Mock

SPEC = importlib.util.spec_from_file_location(
    'android_patch_guard', Path(__file__).resolve().parents[2] / 'runtime/overlays/android_patch_guard.py'
)
guard = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(guard)


class PatchGuardTest(unittest.TestCase):
    """覆盖任务开始前的核对。 / Covers the check before each task."""

    def setUp(self):
        guard.CHECKS.clear()
        guard.FAILED.clear()
        self.calls = calls = []

        class AzurLaneAutoScript:
            def __init__(self):
                self.config = Namespace(Scheduler_Enable=True)

            def run(self, command, skip_first_screenshot=False):
                calls.append(command)
                return 'ran'

        self.module = Namespace(AzurLaneAutoScript=AzurLaneAutoScript, logger=Mock())
        guard.patch_ap_module(self.module)
        guard.patch_ap_module(self.module)
        self.script = AzurLaneAutoScript()

    def test_effective_patch_lets_the_task_run(self):
        guard.register('p', ('gems_farming',), lambda command, config: [])
        self.assertEqual(self.script.run('gems_farming'), 'ran')
        self.assertEqual(self.calls, ['gems_farming'])

    def test_task_patch_not_in_effect_disables_only_that_task(self):
        guard.register('p', ('gems_farming',), lambda command, config: ['没有挂上'])
        self.assertTrue(self.script.run('gems_farming'))
        self.assertFalse(self.script.config.Scheduler_Enable)
        self.assertEqual(self.calls, [])
        self.script.config.Scheduler_Enable = True
        self.assertEqual(self.script.run('commission'), 'ran')
        self.assertTrue(self.script.config.Scheduler_Enable)

    def test_patch_for_every_task_stops_the_scheduler(self):
        guard.register('p', None, lambda command, config: ['没有挂上'])
        with self.assertRaises(SystemExit) as stop:
            self.script.run('commission')
        self.assertEqual(stop.exception.code, 1)
        self.assertEqual(self.calls, [])

    def test_failing_verifier_counts_as_not_in_effect(self):
        guard.register('p', ('gems_farming',), Mock(side_effect=ImportError('gone')))
        self.assertTrue(self.script.run('gems_farming'))
        self.assertFalse(self.script.config.Scheduler_Enable)

    def test_failed_install_stops_its_task(self):
        guard.fail('p', ('gems_farming',), 'boom')
        self.assertTrue(self.script.run('gems_farming'))
        self.assertFalse(self.script.config.Scheduler_Enable)
        self.assertEqual(self.calls, [])

    def test_missing_task_entry_fails_the_start(self):
        with self.assertRaises(RuntimeError):
            guard.patch_ap_module(Namespace(AzurLaneAutoScript=type('A', (), {}), logger=Mock()))


if __name__ == '__main__':
    unittest.main()
