"""验证主屏桥的路由：截图与手势、带停顿的拖动、装备码请求分流及新版上游的 displayId 读取。

Verifies primary-bridge routing: capture and gestures, hold-capable drags, equipment-code request
routing, and the displayId read made by newer upstream while waiting for the equipment preview.
"""

import importlib.util
from io import BytesIO
import json
import os
from pathlib import Path
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import MagicMock, Mock, patch

try:
    import numpy as np
    HAS_NUMPY = True
except ImportError:
    HAS_NUMPY = False

SPEC = importlib.util.spec_from_file_location(
    'android_primary_display',
    Path(__file__).resolve().parents[2] / 'runtime/overlays/android_primary_display.py',
)
adapter = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(adapter)
CODE = 'MC8wLzAvMC8wXDA='


class PrimaryDisplayTest(unittest.TestCase):
    """验证运行时收到的图像、手势路由及可恢复错误。

    Verifies runtime image layout, gesture routing, and recoverable errors.
    """

    def setUp(self):
        self.game = 'com.bilibili.azurlane'
        self.errors = SimpleNamespace(
            GameNotRunningError=type('GameNotRunningError', (Exception,), {}),
            ScriptError=type('ScriptError', (Exception,), {}),
            RequestHumanTakeover=type('RequestHumanTakeover', (Exception,), {}),
        )
        patches = [
            patch.dict(sys.modules, {
                'module.exception': self.errors,
                'module.config.server': SimpleNamespace(DICT_PACKAGE_TO_ACTIVITY={self.game: 'game.Main'}),
            }),
            patch.dict(os.environ, {adapter.SOCKET_ENV: 'test.primary.v1'}),
        ]
        for override in patches:
            override.start()
            self.addCleanup(override.stop)

    def _backend(self, address=adapter.LOCAL_VIRTUAL_BRIDGE, display_id=True):
        methods = [
            'screenshot_azurpilot_android', 'click_azurpilot_android', 'swipe_azurpilot_android',
            'long_click_azurpilot_android', 'app_start_azurpilot_android',
            'app_stop_azurpilot_android', 'app_current_azurpilot_android', 'azurpilot_android_shell',
            '_azurpilot_android_call_ok',
        ]
        original = Mock(return_value='original bridge')
        attributes = dict.fromkeys(methods, original)
        if display_id:
            errors = self.errors

            # 与上游一致：经特权桥 ping 取虚拟屏 displayId，小于 1 视为未就绪。
            # Matches upstream: pings the privileged bridge, below 1 means not ready.
            def virtual_display_id(self):
                response = self._azurpilot_android_call_ok({'method': 'ping'})
                value = response.get('displayId')
                if not isinstance(value, int) or value < 1:
                    raise errors.ScriptError(f'virtual display not ready: {value!r}')
                return value

            attributes['azurpilot_android_display_id'] = property(virtual_display_id)
        backend = type('AzurPilotAndroid', (), attributes)
        adapter.patch_ap_module(SimpleNamespace(AzurPilotAndroid=backend))
        device = backend()
        device.azurpilot_android_addr = address
        device.package = self.game
        return device, original

    @unittest.skipUnless(HAS_NUMPY, 'Requires numpy')
    def test_primary_frames_are_rgb_and_controls_bypass_virtual_device(self):
        device, original = self._backend()
        raw = bytes((9, 25, 210)) * (1280 * 720)
        with patch.object(adapter, 'call', side_effect=[
            ({'primary': True}, None), ({}, raw), ({}, None), ({}, None), ({}, None), ({}, None),
        ]) as host:
            frame = device.screenshot_azurpilot_android()
            device.click_azurpilot_android(1279, 719)
            device.long_click_azurpilot_android(0, 0, 0.5)
            device.app_start_azurpilot_android(wait=False)
            device.app_stop_azurpilot_android()
            self.assertFalse(device.azurpilot_android_shell('unavailable')['ok'])
        self.assertEqual(frame.shape, (720, 1280, 3))
        self.assertTrue(frame.flags.c_contiguous)
        np.testing.assert_array_equal(frame[-1, -1], [210, 25, 9])
        self.assertEqual([c.args[0] for c in host.call_args_list],
                         ['ping', 'screencap', 'click', 'swipe', 'app_start', 'app_stop'])
        self.assertEqual(host.call_args_list[3].kwargs['duration'], 500)
        self.assertEqual(host.call_args_list[4].kwargs, {'package': self.game, 'activity': 'game.Main'})
        original.assert_not_called()

    def test_wrong_focus_is_recoverable_without_switching_to_virtual(self):
        device, original = self._backend()
        with patch.object(adapter, 'call', side_effect=[
            ({'primary': True}, None), adapter.PrimaryDisplayError('game not focused', 'game_not_foreground'),
        ]):
            with self.assertRaises(self.errors.GameNotRunningError):
                device.click_azurpilot_android(10, 10)
        original.assert_not_called()

    def test_virtual_and_remote_backends_keep_original_controls(self):
        local, _ = self._backend()
        remote, _ = self._backend('192.0.2.1:22301')
        with patch.object(adapter, 'call', return_value=({'primary': False}, None)) as host:
            self.assertEqual(local.click_azurpilot_android(9, 9), 'original bridge')
            self.assertEqual(local.screenshot_azurpilot_android(), 'original bridge')
            self.assertEqual(remote.screenshot_azurpilot_android(), 'original bridge')
            host.assert_called_once_with('ping')

    def test_drag_hold_uses_primary_bridge_and_keeps_swipe_unchanged(self):
        device, original = self._backend()
        with patch.object(adapter, 'call', side_effect=[({'primary': True}, None), ({}, None), ({}, None)]) as host:
            device.android_drag_hold((700, 230), (700, 600), duration=0.35, hold=0.5)
            device.swipe_azurpilot_android((1, 2), (3, 4), 0.2)
        drag = host.call_args_list[1]
        self.assertEqual(drag.args[0], 'drag')
        self.assertEqual({k: drag.kwargs[k] for k in ('package', 'x1', 'y1', 'x2', 'y2', 'duration', 'hold')},
                         {'package': self.game, 'x1': 700, 'y1': 230, 'x2': 700, 'y2': 600,
                          'duration': 350, 'hold': 500})
        self.assertEqual(host.call_args_list[2].args[0], 'swipe')
        self.assertNotIn('hold', host.call_args_list[2].kwargs)
        original.assert_not_called()

    def test_drag_hold_falls_back_to_upstream_drag_outside_primary(self):
        device, _ = self._backend('192.0.2.1:22301')
        device.drag = Mock()
        with patch.object(adapter, 'call') as host:
            device.android_drag_hold((700, 230), (700, 600), duration=0.35, hold=0.5)
            host.assert_not_called()
        self.assertEqual(device.drag.call_args.kwargs['hold_duration'], 0.5)
        self.assertEqual(device.drag.call_args.kwargs['swipe_duration'], 0.35)

    def test_primary_equipment_input_and_capability_use_primary_bridge(self):
        device, original = self._backend()
        with patch.object(adapter, 'call', side_effect=[
            ({'primary': True}, None),
            ({'ok': True, 'primary': True, 'capabilities': {'equipmentCode': True}}, None),
            ({'ok': True}, None),
        ]) as host:
            ping = device._azurpilot_android_call_ok({'method': 'ping'})
            device._azurpilot_android_call_ok({'method': 'equipment_code_input', 'code': CODE, 'enter': True})
        self.assertTrue(ping['capabilities']['equipmentCode'])
        self.assertEqual(host.call_args_list[1].args, ('ping',))
        self.assertEqual(host.call_args_list[1].kwargs, {'package': self.game})
        self.assertEqual(host.call_args_list[2].args, ('equipment_code_input',))
        self.assertEqual(host.call_args_list[2].kwargs, {'package': self.game, 'code': CODE, 'enter': True})
        original.assert_not_called()

    def test_primary_clipboard_read_stays_privileged_and_fails_softly(self):
        device, original = self._backend()
        original.side_effect = [{'ok': True, 'code': CODE}, self.errors.RequestHumanTakeover()]
        with patch.object(adapter, 'call', return_value=({'primary': True}, None)):
            self.assertEqual(device._azurpilot_android_call_ok({'method': 'equipment_code_read'})['code'], CODE)
            with self.assertRaises(self.errors.ScriptError):
                device._azurpilot_android_call_ok({'method': 'equipment_code_read'})
            original.side_effect = None
            original.return_value = 'original bridge'
            self.assertEqual(device._azurpilot_android_call_ok({'method': 'screencap'}), 'original bridge')

    def test_virtual_mode_keeps_privileged_equipment_calls(self):
        device, original = self._backend()
        with patch.object(adapter, 'call', return_value=({'primary': False}, None)) as host:
            self.assertEqual(device._azurpilot_android_call_ok({'method': 'ping'}), 'original bridge')
            self.assertEqual(device._azurpilot_android_call_ok(
                {'method': 'equipment_code_input', 'code': CODE}), 'original bridge')
        host.assert_called_once_with('ping')
        self.assertEqual(original.call_count, 2)

    def test_primary_preview_wait_reads_display_id_and_enter_without_failing(self):
        # 新版上游 _code_wait_preview_loaded 的调用顺序：读 displayId，再经 shell 补发回车。
        # Newer upstream _code_wait_preview_loaded: reads the displayId, then resends Enter over shell.
        device, original = self._backend()
        with patch.object(adapter, 'call', return_value=({'ok': True, 'primary': True}, None)) as host:
            display_id = device.azurpilot_android_display_id
            result = device.azurpilot_android_shell(f'input -d {display_id} keyevent KEYCODE_ENTER', timeout=3)
        self.assertEqual(display_id, adapter.PRIMARY_DISPLAY_ID)
        self.assertFalse(result['ok'])
        host.assert_called_once_with('ping')
        original.assert_not_called()

    def test_virtual_mode_display_id_still_comes_from_privileged_bridge(self):
        device, original = self._backend()
        original.return_value = {'ok': True, 'displayId': 7}
        with patch.object(adapter, 'call', return_value=({'primary': False}, None)):
            self.assertEqual(device.azurpilot_android_display_id, 7)
            original.return_value = {'ok': True, 'displayId': -1}
            with self.assertRaises(self.errors.ScriptError):
                _ = device.azurpilot_android_display_id
        self.assertEqual(original.call_args.args[1], {'method': 'ping'})

    def test_remote_display_id_never_touches_primary_bridge(self):
        device, original = self._backend('192.0.2.1:22301')
        original.return_value = {'ok': True, 'displayId': 3}
        with patch.object(adapter, 'call') as host:
            self.assertEqual(device.azurpilot_android_display_id, 3)
        host.assert_not_called()

    def test_backend_without_display_id_is_left_alone(self):
        device, _ = self._backend(display_id=False)
        self.assertFalse(hasattr(type(device), 'azurpilot_android_display_id'))

    def test_truncated_frame_fails_before_reshape(self):
        sock = MagicMock()
        sock.__enter__.return_value = sock
        reply = {'ok': True, 'width': 1280, 'height': 720, 'channels': 3, 'length': 1280 * 720 * 3}
        sock.makefile.return_value = BytesIO(json.dumps(reply).encode() + b'\nshort')
        with patch.object(adapter.socket, 'AF_UNIX', 1, create=True), patch.object(
            adapter.socket, 'socket', return_value=sock
        ):
            with self.assertRaises(adapter.PrimaryDisplayError):
                adapter.call('screencap', package=self.game)


if __name__ == '__main__':
    unittest.main()
