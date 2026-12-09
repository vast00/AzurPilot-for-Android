"""船坞列表强制回顶：每批筛选、排序、收藏设置后把列表拖回顶部，并核对卡片是否与写死网格对齐。

上游 ShipScanner 和卡片点击使用写死的 CARD_GRIDS（首行顶边 y=76、行距 227），不检测卡片实际位置。
实测选旗舰、清空筛选后的选前排页面，卡片整体上移约 40 像素，首行顶部被标题栏遮住，等级、心情全部
读错；此时行数少、滚动条滑块很长，40 像素只让滑块动 1–2 像素，上游判断为「已在顶部」不会拖动。
这里在每批设置结束（wait_loading=True）后：
1. 滚动条明显不在顶部时，先用上游 DOCK_SCROLL.set_top 拖滚动条回顶部（长列表时滑块短、读数准）；
2. 不论滚动条读数，在卡片区按住向下拖内容并在终点停住再松手，利用列表顶端回弹回到真正的顶部；
3. 截图找第一条卡片行顶边，与写死网格比较；偏差超过容差就重拖，最多 3 次；
4. 仍未对齐时记录状态，随后的 ShipScanner 扫描直接返回空结果，宁可这次不选船也不按错位读数选错船。
不平移任何网格。跨页的 DockScanner 自带重新定位，不受影响。缺少目标时只告警跳过，
仅在 Android 运行时安装延迟导入钩子，不改写热更源码。

Dock force-to-top: after each batch of dock filter, sort or favourite settings, drags the list back
to the top and checks the cards line up with the hard-coded grid.

Upstream's ShipScanner and card taps use the hard-coded CARD_GRIDS (first row top at y=76, row
pitch 227) without locating the cards. On the flagship picker, and the vanguard picker after the
filter is cleared, the cards sit about 40 pixels too high and every level and morale reads wrong;
with few rows the scrollbar thumb is long, so 40 pixels barely move it and upstream thinks the list
is already at the top. After each batch of settings (wait_loading=True) this (1) drags the
scrollbar to the top first when it clearly is not, (2) always drags the content down on the card
area and holds before release so the list settles at its real top, (3) finds the first card row's
top edge and compares it with the grid, retrying up to three times, and (4) when still misaligned,
makes the next ShipScanner scans return nothing so no ship is picked from misread cards. No grid is
ever moved; DockScanner keeps repositioning on its own. Missing targets only warn; installs lazy
import hooks only in the Android runtime.
"""

import functools
import importlib.abc
import importlib.machinery
import inspect
import sys
import time

DOCK_TARGET = 'module.retire.dock'
SCANNER_TARGET = 'module.retire.scanner'
TARGETS = (DOCK_TARGET, SCANNER_TARGET)
SETTERS = ('dock_favourite_set', 'dock_sort_method_dsc_set', 'dock_filter_set')

# 写死网格的几何（1280x720）/ Geometry of the hard-coded grid at 1280x720.
GRID_TOP = 76
ROW_PITCH = 227
# 卡片区可见范围：上为标题栏下沿，下为底部选择栏上沿 / Visible card area between header and bottom bar.
VISIBLE_TOP = 56
VISIBLE_BOTTOM = 625
# 取第 2–7 列做行统计，避开首列可能出现的「离队」卡 / Columns 2-7, skipping a possible "remove" card.
SCAN_X = (258, 1240)
GAP_STD = 20
MIN_GAP_ROWS = 6
MIN_CARD_ROWS = 10
# 对齐容差与重试次数 / Alignment tolerance and retries.
ALIGN_TOLERANCE = 6
ALIGN_ATTEMPTS = 3
# 在卡片区从上往下拖内容，终点停住再松手，避免惯性甩动 / Drag content down on the cards, hold before release.
DRAG_FROM = (700, 230)
DRAG_TO = (700, 600)
DRAG_SECONDS = 0.35
HOLD_SECONDS = 0.5
# 未对齐状态只影响紧随其后的扫描 / A misalignment only gates scans that follow shortly after.
GATE_SECONDS = 120

# 最近一次核对结果 / The latest alignment check.
ALIGNMENT = {'ok': True, 'offset': None, 'time': 0.0}


def _warn(module, message):
    logger = getattr(module, 'logger', None)
    if logger is not None:
        logger.warning(message)
    else:
        print(f'[azurpilot] {message}', file=sys.stderr)


def card_phase(row_std, y0=VISIBLE_TOP):
    """从逐行标准差找第一条「空白行→卡片」顶边，返回相对写死网格的偏移，找不到返回 None。

    Finds the first gap-to-card top edge in per-row standard deviations and returns its offset from
    the hard-coded grid in (-ROW_PITCH/2, ROW_PITCH/2], or None when none is found.

    Args:
        row_std (Sequence[float]): 自 y0 起每一行的灰度标准差 / per-row std starting at y0.
        y0 (int): 第一行对应的屏幕 y 坐标 / screen y of the first row.
    """
    gap_run = 0
    for index, value in enumerate(row_std):
        if value < GAP_STD:
            gap_run += 1
            continue
        if gap_run >= MIN_GAP_ROWS:
            following = row_std[index:index + MIN_CARD_ROWS]
            if len(following) == MIN_CARD_ROWS and all(v >= GAP_STD for v in following):
                phase = (y0 + index - GRID_TOP) % ROW_PITCH
                return phase - ROW_PITCH if phase > ROW_PITCH // 2 else phase
        gap_run = 0
    return None


def row_std(image):
    """截图卡片区逐行灰度标准差 / Per-row grayscale std of the card area."""
    import numpy as np

    area = np.asarray(image)[VISIBLE_TOP:VISIBLE_BOTTOM, SCAN_X[0]:SCAN_X[1]]
    gray = area.mean(axis=2) if area.ndim == 3 else area
    return np.std(gray, axis=1).tolist()


def measure_offset(image):
    """卡片相对写死网格的偏移；看不到卡片时返回 None / Card offset from the grid, None without cards."""
    return card_phase(row_std(image))


def is_aligned(offset):
    """看不到卡片（空列表）视为对齐 / No visible cards counts as aligned."""
    return offset is None or abs(offset) <= ALIGN_TOLERANCE


def _drag_down(device):
    """按住向下拖内容并停住再松手；主屏走带停顿的拖动，其他后端走上游 drag。

    Drags the content down and holds before release; primary mode uses its hold-capable drag,
    other backends use upstream drag.
    """
    hold = getattr(device, 'android_drag_hold', None)
    if callable(hold):
        hold(DRAG_FROM, DRAG_TO, duration=DRAG_SECONDS, hold=HOLD_SECONDS)
    else:
        device.drag(DRAG_FROM, DRAG_TO, segments=1, shake=(0, 0), point_random=(0, 0, 0, 0),
                    shake_random=(0, 0, 0, 0), swipe_duration=DRAG_SECONDS, hold_duration=HOLD_SECONDS,
                    name='DOCK_TOP')


def force_top(self, module, scroll):
    """把船坞列表强制拖回顶部并核对对齐，最多重拖 ALIGN_ATTEMPTS 次；返回是否已对齐。

    Forces the dock list back to the top and checks alignment, retrying up to ALIGN_ATTEMPTS times;
    returns whether the cards line up.
    """
    logger = module.logger
    # 用新截图判断：筛选刚确认，旧截图可能还是切换前的列表。
    self.device.screenshot()
    if scroll.appear(main=self) and not scroll.at_top(main=self):
        # 长列表时滑块短、读数准，先拖滚动条把大段距离收回来。
        scroll.set_top(main=self)
    offset = None
    for attempt in range(1, ALIGN_ATTEMPTS + 1):
        logger.info(f'[船坞] 强制滚到顶部（第 {attempt} 次）')
        _drag_down(self.device)
        loading = getattr(self, 'handle_dock_cards_loading', None)
        if callable(loading):
            loading(skip_first_screenshot=False)
        else:
            self.device.screenshot()
        offset = measure_offset(self.device.image)
        if is_aligned(offset):
            logger.info(f'[船坞] 卡片已对齐（偏移 {offset or 0} px）')
            ALIGNMENT.update(ok=True, offset=offset, time=time.monotonic())
            return True
        logger.warning(f'[船坞] 卡片未对齐（偏移 {offset} px），重新拖动')
    logger.warning(f'[船坞] 卡片未对齐（偏移 {offset} px），本次不识别舰船，避免按错位读数选船')
    ALIGNMENT.update(ok=False, offset=offset, time=time.monotonic())
    return False


def patch_dock(module):
    """为船坞设置接入「强制回顶并核对」；缺少目标时跳过，重复调用无副作用。

    Adds the force-to-top check to dock settings; skips missing targets and is idempotent.
    """
    dock = getattr(module, 'Dock', None)
    scroll = getattr(module, 'DOCK_SCROLL', None)
    if dock is None or scroll is None:
        _warn(module, 'Android 船坞滚动适配与当前源码不匹配（缺少 Dock 或 DOCK_SCROLL），已跳过')
        return
    if getattr(dock, '_android_dock_scroll_adapter', False):
        return

    def ensure_top(self):
        try:
            return force_top(self, module, scroll)
        except Exception as error:
            # 回顶失败不能打断上游流程；记为未对齐，让随后的扫描放弃本次选船。
            module.logger.warning(f'[船坞] 强制滚到顶部失败: {error}')
            ALIGNMENT.update(ok=False, offset=None, time=time.monotonic())
            return False

    def wrap(original):
        signature = inspect.signature(original)

        @functools.wraps(original)
        def setter(self, *args, **kwargs):
            result = original(self, *args, **kwargs)
            try:
                bound = signature.bind(self, *args, **kwargs)
                bound.apply_defaults()
                wait_loading = bound.arguments.get('wait_loading', True)
            except TypeError:
                wait_loading = True
            # wait_loading=False 是连续设置中的一步，等这一批最后一次设置再回顶，避免重复拖动。
            if wait_loading:
                ensure_top(self)
            return result
        return setter

    for name in SETTERS:
        original = getattr(dock, name, None)
        if not callable(original):
            _warn(module, f'Android 船坞滚动适配跳过 {name}：当前源码没有此方法')
            continue
        setattr(dock, name, wrap(original))
    dock._android_dock_ensure_top = ensure_top
    dock._android_dock_scroll_adapter = True


def misaligned_recently(now=None):
    """最近一次核对未对齐且仍在有效期内 / The latest check failed and is still recent."""
    now = time.monotonic() if now is None else now
    return not ALIGNMENT['ok'] and now - ALIGNMENT['time'] <= GATE_SECONDS


def patch_scanner(module):
    """未对齐时让 ShipScanner 扫描返回空结果；不平移网格，DockScanner 内部扫描器除外，可重复调用。

    Makes ShipScanner scans return nothing while misaligned, without moving any grid; DockScanner's
    inner scanner is exempt; idempotent.
    """
    scanner_cls = getattr(module, 'ShipScanner', None)
    if scanner_cls is None or not callable(getattr(scanner_cls, 'scan', None)):
        _warn(module, 'Android 船坞对齐检查与当前源码不匹配（缺少 ShipScanner.scan），已跳过')
        return
    if getattr(scanner_cls, '_android_dock_align_adapter', False):
        return
    logger = getattr(module, 'logger', None)
    original_scan = scanner_cls.scan

    @functools.wraps(original_scan)
    def scan(self, image, *args, **kwargs):
        if not getattr(self, '_android_no_align', False) and misaligned_recently():
            if logger is not None:
                logger.warning(f'[船坞] 卡片未对齐（偏移 {ALIGNMENT["offset"]} px），跳过本次识别')
            return []
        return original_scan(self, image, *args, **kwargs)

    scanner_cls.scan = scan
    scanner_cls._android_dock_align_adapter = True

    dock_scanner = getattr(module, 'DockScanner', None)
    init = getattr(dock_scanner, '__init__', None)
    if dock_scanner is not None and callable(init):
        @functools.wraps(init)
        def dock_scanner_init(self, *args, **kwargs):
            init(self, *args, **kwargs)
            inner = getattr(self, 'scanner', None)
            if inner is not None:
                # 跨页扫描自己按空白行重新定位，不受回顶核对影响。
                inner._android_no_align = True
        dock_scanner.__init__ = dock_scanner_init


def patch_ap_module(module):
    """按模块名接线 / Patches by module name."""
    name = getattr(module, '__name__', '')
    if name == SCANNER_TARGET or hasattr(module, 'ShipScanner'):
        patch_scanner(module)
    if name == DOCK_TARGET or (hasattr(module, 'Dock') and hasattr(module, 'DOCK_SCROLL')):
        patch_dock(module)


class _Loader(importlib.abc.Loader):
    """在上游模块完成初始化后接线。 / Connects after upstream module initialization."""

    def __init__(self, original):
        self.original = original

    def create_module(self, spec):
        return self.original.create_module(spec)

    def exec_module(self, module):
        self.original.exec_module(module)
        patch_ap_module(module)


class _Finder(importlib.abc.MetaPathFinder):
    """只拦截船坞与扫描模块。 / Intercepts only the dock and scanner modules."""

    _android_dock_scroll_adapter = True

    def find_spec(self, fullname, path, target=None):
        if fullname not in TARGETS:
            return None
        spec = importlib.machinery.PathFinder.find_spec(fullname, path)
        if spec and spec.loader:
            spec.loader = _Loader(spec.loader)
        return spec


def install():
    """延迟接入船坞回顶；已导入时立即接线，重复安装无副作用。

    Lazily connects the dock force-to-top, patching already imported modules idempotently.
    """
    for target in TARGETS:
        module = sys.modules.get(target)
        if module is not None:
            patch_ap_module(module)
    if not any(getattr(finder, '_android_dock_scroll_adapter', False) for finder in sys.meta_path):
        sys.meta_path.insert(0, _Finder())
