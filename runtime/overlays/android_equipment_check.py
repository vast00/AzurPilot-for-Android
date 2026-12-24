"""紧急委托导入装备码前核对「导入结果」：缺装备就不导入，停用紧急委托。

装备码页面有三排格子：船上当前装备、装备码里写的装备、「导入结果」（实际能穿上的装备）。上游只看
第二排，装备码填对了就点导入，仓库里没有这件装备也照样当成功，换上的船就少装备出击。
这里在上游确认预览之后、点导入之前，逐格对比第二排和第三排：
- 第二排有装备的格子，第三排都有装备：照常导入；
- 有任何一格对不上：清空重填一次再看，仍然对不上就不导入，存截图、写明缺第几格，停用紧急委托；
- 看不清（始终得不到稳定结果）也按对不上处理。
两排都空的格子属于装备码本来就没写，不算缺。只看有没有装备，看不出游戏是否换成了别的装备。

Checks the "import result" row before GemsFarming applies an equipment code. The page shows the
ship's current gear, the gear written in the code, and the import result (gear that can actually be
equipped). Upstream only looks at the code row, so missing gear is still treated as success. After
upstream accepts the preview and before import is clicked, this compares the two rows slot by slot:
import only when every slot the code fills is also filled in the result; otherwise clear and enter
the code once more, and if it still does not match (or cannot be read), skip the import, save a
screenshot naming the slots, and disable the task. It tells filled from empty, not which gear.
"""

import functools
import importlib.abc
import importlib.machinery
import inspect
import sys
import time

PATCH_NAME = '装备检查'
TARGET = 'module.campaign.gems_farming'
COMMANDS = ('gems_farming',)
TASK = 'GemsFarming'
HANDLER = 'GemsEquipmentHandler'

# 「导入结果」在装备码内容那一排下方的距离（1280x720）/ Offset of the result row below the code row.
RESULT_ROW_OFFSET = 136
# 连续读到相同结果的次数与等待上限 / Identical consecutive reads required, and the time limit.
STABLE_READS = 3
READ_TIMEOUT = 6


def result_slot_occupied(self, button):
    """判断「导入结果」对应格子是否有装备：把画面上移一排，用上游识别第二排的同一个函数判断。

    Whether the result-row slot holds gear: shifts the frame up by one row and asks the same upstream
    function that reads the code row, so both rows are judged alike.
    """
    image = self.device.image
    self.device.image = image[RESULT_ROW_OFFSET:]
    try:
        return bool(self._code_preview_slot_occupied(button))
    finally:
        self.device.image = image


def missing_slots(self, buttons):
    """等画面稳定后返回缺装备的格子序号（从 1 开始）；全部对得上返回空列表，看不清返回 None。

    Returns the 1-based slots missing gear once the screen is stable, [] when all match, and None
    when no stable reading is available.
    """
    previous, same = None, 0
    deadline = time.monotonic() + READ_TIMEOUT
    while time.monotonic() < deadline:
        self.device.screenshot()
        wanted = tuple(bool(self._code_preview_slot_occupied(button)) for button in buttons)
        got = tuple(result_slot_occupied(self, button) for button in buttons)
        same = same + 1 if (wanted, got) == previous else 1
        previous = (wanted, got)
        if same >= STABLE_READS and any(wanted):
            return [i + 1 for i, (need, have) in enumerate(zip(wanted, got)) if need and not have]
    return None


def _save_screenshot(self, logger):
    """把当前画面存到错误日志目录，返回路径；失败只告警。 / Saves the frame, only warns on failure."""
    try:
        from pathlib import Path

        from module.base.utils import save_image

        folder = Path(f'./log/error/{self.config.config_name}/{int(time.time() * 1000)}')
        folder.mkdir(parents=True, exist_ok=True)
        file = folder / 'equipment_missing.png'
        save_image(self.device.image, str(file))
        return str(file)
    except Exception as error:
        logger.warning(f'[装备检查] 截图保存失败: {error}')
        return None


def stop_task(self, logger, reason):
    """停用当前任务并回主页面，然后结束任务。 / Disables the task, returns home, and ends it."""
    logger.critical(f'[装备检查] {reason}，不导入装备，停用紧急委托')
    file = _save_screenshot(self, logger)
    if file:
        logger.critical(f'[装备检查] 截图: {file}')
    logger.critical('[装备检查] 原舰装备已卸下，请补齐装备后重新开启紧急委托')
    self.config.Scheduler_Enable = False
    try:
        self._code_exit()
        self.ui_goto_main()
    except Exception as error:
        # 离开装备码页面失败不影响停用，后续任务会自己处理页面。
        # Failing to leave the page does not undo the stop; the next task recovers the page itself.
        logger.warning(f'[装备检查] 返回主页面失败: {error}')
    self.config.task_stop()


def patch_ap_module(module):
    """给紧急委托的装备码填写加上导入前核对；缺目标时不挂，由 verify 报告。可重复调用。

    Adds the pre-import check to GemsFarming's code input; leaves missing targets to verify().
    """
    handler = getattr(module, HANDLER, None)
    original = getattr(handler, '_code_input', None)
    if not callable(original) or getattr(original, '_android_equipment_check', False):
        return

    @functools.wraps(original)
    def code_input(self, code):
        if not original(self, code):
            return False
        if self.config.task.command != TASK:
            return True
        from module.equipment.equipment_code import EQUIPMENT_PREVIEW_OCCUPIED

        missing = missing_slots(self, EQUIPMENT_PREVIEW_OCCUPIED)
        if missing != []:
            module.logger.warning(f'[装备检查] 导入结果与装备码不一致（{describe(missing)}），重新填写一次')
            if self._code_preview_clear() and original(self, code):
                missing = missing_slots(self, EQUIPMENT_PREVIEW_OCCUPIED)
        if missing != []:
            stop_task(self, module.logger, describe(missing))
        module.logger.info('[装备检查] 导入结果与装备码一致')
        return True

    code_input._android_equipment_check = True
    handler._code_input = code_input


def describe(missing):
    """缺格说明 / Describes the missing slots."""
    if missing is None:
        return '看不清导入结果'
    return '缺少第 ' + '、'.join(str(slot) for slot in missing) + ' 格装备'


def verify(command, config=None):
    """核对检查是否挂在上游真正会走到的路径上。 / Verifies the check sits on the path upstream uses."""
    if config is not None and 'equip' not in f'{config.GemsFarming_ChangeFlagship} {config.GemsFarming_ChangeVanguard}':
        return []
    module = importlib.import_module(TARGET)
    equipment = importlib.import_module('module.equipment.equipment_code')
    farming = getattr(module, 'GemsFarming', None)
    found = []
    if not getattr(getattr(farming, '_code_input', None), '_android_equipment_check', False):
        found.append('紧急委托填写装备码的函数 _code_input 没有挂上检查')
    for name in ('_code_preview_clear', '_code_preview_slot_occupied', 'ui_goto_main'):
        if not callable(getattr(farming, name, None)):
            found.append(f'缺少 {name}')
    buttons = getattr(equipment, 'EQUIPMENT_PREVIEW_OCCUPIED', None)
    if not buttons or len(buttons) != 5:
        found.append('装备预览格子 EQUIPMENT_PREVIEW_OCCUPIED 不是 5 格')
    apply = getattr(farming, '_code_apply', None)
    names = getattr(getattr(inspect.unwrap(apply), '__code__', None), 'co_names', ()) if apply else ()
    if '_code_input' not in names or '_code_confirm' not in names:
        found.append('应用装备码的流程 _code_apply 已改变')
    return found


class _Loader(importlib.abc.Loader):
    def __init__(self, original):
        self.original = original

    def create_module(self, spec):
        return self.original.create_module(spec)

    def exec_module(self, module):
        self.original.exec_module(module)
        patch_ap_module(module)


class _Finder(importlib.abc.MetaPathFinder):
    """与船坞补丁拦截同一个模块，因此向后面的查找器取 spec，两个补丁都会挂上。

    Shares its module with the dock overlay, so it asks the finders after it and both patches apply.
    """

    _android_equipment_check = True

    def find_spec(self, fullname, path, target=None):
        if fullname != TARGET:
            return None
        for finder in sys.meta_path[sys.meta_path.index(self) + 1:]:
            find = getattr(finder, 'find_spec', None)
            spec = find(fullname, path, target) if find else None
            if spec is not None:
                if spec.loader:
                    spec.loader = _Loader(spec.loader)
                return spec
        return None


def install():
    """延迟安装；重复安装无副作用。 / Installs lazily and idempotently."""
    module = sys.modules.get(TARGET)
    if module is not None:
        patch_ap_module(module)
    if not any(getattr(finder, '_android_equipment_check', False) for finder in sys.meta_path):
        sys.meta_path.insert(0, _Finder())
