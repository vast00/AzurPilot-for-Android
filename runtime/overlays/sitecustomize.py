"""仅在 AzurPilot for Android 运行时启用进程、设备、装备码、更新与时间兼容层。

本文件被放入 venv 的 site-packages 或 PYTHONPATH 根目录，由 site 机制自动加载；
必须通过 AZURPILOT_ANDROID=1 门控，防止影响非宿主或构建机解释器。OCR 已在构建期由
runtime/prepare.py 切至 KServe HTTP 推理，不再加载旧式本地 Tensor 代理。

Enables process, device, equipment-code, NTP, config, and update compatibility layers inside
the AzurPilot for Android runtime. Gated on AZURPILOT_ANDROID=1. OCR is wired at build time via
runtime/prepare.py (KServe HTTP), so legacy local tensor proxies are not loaded here.
"""

import os
import sys

if os.environ.get("AZURPILOT_ANDROID") == "1":
    from android_process_compat import install as install_process_compat

    install_process_compat()

    from android_equipment import install as install_equipment

    install_equipment()

    try:
        import android_patch_guard as patch_guard

        patch_guard.install()
    except Exception as error:
        # 核对机制装不上就无法确认 fork 补丁有效：禁止导入调度器入口，宁可启动失败也不带病运行。
        # Without the guard the fork's patches cannot be confirmed: block the scheduler entry.
        print(f'[azurpilot] android_patch_guard unavailable, scheduler blocked: {error}', file=sys.stderr)
        sys.modules['alas'] = None
    else:
        # fork 自己的补丁：装不上或没生效时由 patch_guard 停用相关任务。
        # The fork's own patches: the guard stops the tasks that need one that is not in effect.
        try:
            import android_dock_scroll

            android_dock_scroll.install()
            patch_guard.register(android_dock_scroll.PATCH_NAME, android_dock_scroll.COMMANDS,
                                 android_dock_scroll.verify)
        except Exception as error:
            patch_guard.fail('船坞回顶', ('gems_farming', 'three_oil_low_cost', 'ambush11'), error)

        try:
            import android_equipment_check

            android_equipment_check.install()
            patch_guard.register(android_equipment_check.PATCH_NAME, android_equipment_check.COMMANDS,
                                 android_equipment_check.verify)
        except Exception as error:
            patch_guard.fail('装备检查', ('gems_farming',), error)

        try:
            import android_primary_display

            patch_guard.register(android_primary_display.PATCH_NAME, None, android_primary_display.verify)
        except Exception as error:
            patch_guard.fail('主屏通道', None, error)

    from android_device import install as install_device

    install_device()

    from android_app_launch import install as install_app_launch

    install_app_launch()

    from android_capture import install as install_capture

    install_capture()

    from android_touch import install as install_touch

    install_touch()

    try:
        from android_ntp import install as install_ntp

        install_ntp()
    except ImportError as error:
        print(f'[azurpilot] android_ntp overlay unavailable, skipped: {error}', file=sys.stderr)

    try:
        from android_config_compat import install as install_config_compat

        install_config_compat()
    except ImportError as error:
        print(f'[azurpilot] android_config_compat overlay unavailable, skipped: {error}', file=sys.stderr)
