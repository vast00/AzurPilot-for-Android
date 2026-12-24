"""选船前船坞强制回顶：只在紧急委托选船的扫描前把列表拖回顶部，并核对卡片是否与写死网格对齐。

上游 ShipScanner 和卡片点击使用写死的 CARD_GRIDS（首行顶边 y=76、行距 227），不检测卡片实际位置。
实测选旗舰、清空筛选后的选前排页面，卡片整体上移约 40 像素，首行顶部被标题栏遮住，等级、心情全部
读错；此时行数少、滚动条滑块很长，40 像素只让滑块动 1–2 像素，上游判断为「已在顶部」不会拖动。
这里只接管「选船」：选前排（get_common_rarity_dd）、选旗舰（get_common_rarity_cv）期间，
第一次扫描前，以及期间排序或筛选改变（如「倒序」重试）后的下一次扫描前：
1. 滚动条明显不在顶部时，先用上游 DOCK_SCROLL.set_top 拖滚动条回顶部；
2. 不论滚动条读数，在卡片区按住向下拖内容并在终点停住再松手，利用列表顶端回弹回到真正的顶部；
3. 截图找第一条卡片行顶边，与写死网格比较；偏差超过容差就重拖，最多 3 次；
4. 仍未对齐时，本次选船的扫描都返回空结果，宁可这次不选船也不按错位读数选错船。
清空筛选（_dock_reset）、单纯的收藏、排序、筛选设置都不滑动；同一次选船内没有改变排序或筛选的
重复扫描（如等心情）不再重复拖动。不平移任何网格；跨页的 DockScanner 不受影响。缺少目标时不挂，
由 verify 报告给 android_patch_guard 停用相关任务；仅在 Android 运行时安装延迟导入钩子，不改写热更源码。

Dock force-to-top before picking ships: only while GemsFarming picks a vanguard
(get_common_rarity_dd) or a flagship (get_common_rarity_cv), before the first scan and before the
next scan after a sort or filter change within that pick (e.g. the descending retry), this drags
the list back to the top and checks the cards line up with the hard-coded grid (first row top at
y=76, row pitch 227). It (1) drags the scrollbar to the top first when it clearly is not, (2) always
drags the content down on the card area and holds before release, (3) finds the first card row's
top edge and compares it with the grid, retrying up to three times, and (4) when still misaligned,
makes the scans of that pick return nothing so no ship is picked from misread cards. Clearing the
filter (_dock_reset) and plain favourite, sort or filter settings never scroll, and repeated scans
within one pick without a sort or filter change do not drag again. No grid is ever moved;
DockScanner is untouched. Missing targets are left unpatched and reported by verify() so
android_patch_guard disables the tasks that need them; installs lazy import hooks only in the
Android runtime.
"""

import functools
import importlib
import importlib.abc
import importlib.machinery
import sys

PATCH_NAME = '船坞回顶'
# 会选船的任务 / Tasks that pick ships.
COMMANDS = ('gems_farming', 'three_oil_low_cost', 'ambush11')
DOCK_TARGET = 'module.retire.dock'
SCANNER_TARGET = 'module.retire.scanner'
SELECTION_TARGET = 'module.campaign.fleet_selection'
GEMS_TARGET = 'module.campaign.gems_farming'
TARGETS = (DOCK_TARGET, SCANNER_TARGET, SELECTION_TARGET, GEMS_TARGET)
# 改变列表内容的船坞设置：选船期间调用后，下一次扫描前重新回顶 / Settings that change the list.
SETTERS = ('dock_favourite_set', 'dock_sort_method_dsc_set', 'dock_filter_set')
# 选船入口：所属类与方法 / Ship-picking entry points: owner class and method.
PICKERS = {SELECTION_TARGET: ('FleetSelectionMixin', 'get_common_rarity_cv'),
           GEMS_TARGET: ('GemsFarming', 'get_common_rarity_dd')}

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

# 当前选船的状态：main 为选船对象，pending 表示下一次扫描前需要回顶，ok 为本次核对结果，
# busy 防止回顶时等待加载的内部扫描再次触发。
# State of the current pick: the picker, whether the next scan must scroll first, the latest
# check result, and a guard against the loading scans made while scrolling.
SELECTION = {'main': None, 'pending': False, 'ok': True, 'offset': None, 'busy': False}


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
            SELECTION['offset'] = offset
            return True
        logger.warning(f'[船坞] 卡片未对齐（偏移 {offset} px），重新拖动')
    logger.warning(f'[船坞] 卡片未对齐（偏移 {offset} px），本次不识别舰船，避免按错位读数选船')
    SELECTION['offset'] = offset
    return False


def _dock_scroll():
    """取上游 DOCK_SCROLL；船坞模块未加载时返回 None / Upstream DOCK_SCROLL, None before the dock loads."""
    module = sys.modules.get(DOCK_TARGET)
    return getattr(module, 'DOCK_SCROLL', None)


def align_before_scan(logger_module):
    """选船期间需要时回顶并核对，返回本次选船能否识别 / Scrolls and checks when needed during a pick."""
    main = SELECTION['main']
    if main is None or SELECTION['busy'] or not SELECTION['pending']:
        return SELECTION['ok']
    SELECTION['pending'] = False
    scroll = _dock_scroll()
    if scroll is None:
        return SELECTION['ok']
    SELECTION['busy'] = True
    try:
        SELECTION['ok'] = force_top(main, logger_module, scroll)
    except Exception as error:
        # 回顶失败不能打断上游流程；记为未对齐，让本次选船放弃识别。
        logger_module.logger.warning(f'[船坞] 强制滚到顶部失败: {error}')
        SELECTION['ok'] = False
    finally:
        SELECTION['busy'] = False
    return SELECTION['ok']


def patch_picker(module, owner_name, method_name):
    """选船入口：进入时登记选船对象并要求首次扫描前回顶，结束后清空；可重复调用。

    Marks a pick: registers the picker, requires a scroll before its first scan, clears afterwards.
    """
    owner = getattr(module, owner_name, None)
    original = getattr(owner, method_name, None) if owner is not None else None
    if not callable(original):
        _warn(module, f'Android 船坞选船回顶跳过 {owner_name}.{method_name}：当前源码没有此方法')
        return
    if getattr(original, '_android_dock_pick', False):
        return

    @functools.wraps(original)
    def picker(self, *args, **kwargs):
        previous = dict(SELECTION)
        SELECTION.update(main=self, pending=True, ok=True, offset=None, busy=False)
        try:
            return original(self, *args, **kwargs)
        finally:
            SELECTION.clear()
            SELECTION.update(previous)

    picker._android_dock_pick = True
    setattr(owner, method_name, picker)


def patch_dock(module):
    """船坞设置只在选船期间标记「下一次扫描前回顶」，本身从不滑动；可重复调用。

    Dock settings only mark a pending scroll during a pick and never scroll themselves; idempotent.
    """
    dock = getattr(module, 'Dock', None)
    if dock is None:
        _warn(module, 'Android 船坞滚动适配与当前源码不匹配（缺少 Dock），已跳过')
        return
    if getattr(dock, '_android_dock_scroll_adapter', False):
        return

    def wrap(original):
        @functools.wraps(original)
        def setter(self, *args, **kwargs):
            result = original(self, *args, **kwargs)
            if SELECTION['main'] is self:
                SELECTION['pending'] = True
            return result
        setter._android_dock_setter = True
        return setter

    for name in SETTERS:
        original = getattr(dock, name, None)
        if not callable(original):
            _warn(module, f'Android 船坞滚动适配跳过 {name}：当前源码没有此方法')
            continue
        setattr(dock, name, wrap(original))
    dock._android_dock_scroll_adapter = True


def patch_scanner(module):
    """选船扫描前按需回顶；未对齐时本次选船的扫描返回空结果。DockScanner 内部扫描器除外，可重复调用。

    Scrolls before pick scans when needed and returns nothing while misaligned; DockScanner's inner
    scanner is exempt; idempotent.
    """
    scanner_cls = getattr(module, 'ShipScanner', None)
    if scanner_cls is None or not callable(getattr(scanner_cls, 'scan', None)):
        _warn(module, 'Android 船坞对齐检查与当前源码不匹配（缺少 ShipScanner.scan），已跳过')
        return
    if getattr(scanner_cls, '_android_dock_align_adapter', False):
        return
    original_scan = scanner_cls.scan

    @functools.wraps(original_scan)
    def scan(self, image, *args, **kwargs):
        if getattr(self, '_android_no_align', False) or SELECTION['main'] is None or SELECTION['busy']:
            return original_scan(self, image, *args, **kwargs)
        main = SELECTION['main']
        if not align_before_scan(module):
            module.logger.warning(f'[船坞] 卡片未对齐（偏移 {SELECTION["offset"]} px），跳过本次识别')
            return []
        # 回顶后用新画面识别 / Use the fresh frame after scrolling.
        fresh = getattr(getattr(main, 'device', None), 'image', None)
        return original_scan(self, fresh if fresh is not None else image, *args, **kwargs)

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
                # 跨页扫描自己按空白行重新定位，不参与选船回顶。
                inner._android_no_align = True
        dock_scanner.__init__ = dock_scanner_init


def verify(command, config=None):
    """核对回顶所需的各处是否都挂上，返回问题列表。 / Lists every part of the patch that is not in effect."""
    found = []
    dock_module = importlib.import_module(DOCK_TARGET)
    if getattr(dock_module, 'DOCK_SCROLL', None) is None:
        found.append('缺少 DOCK_SCROLL')
    dock = getattr(dock_module, 'Dock', None)
    found.extend(f'Dock.{name} 没有挂上' for name in SETTERS
                 if not getattr(getattr(dock, name, None), '_android_dock_setter', False))
    scanner = getattr(importlib.import_module(SCANNER_TARGET), 'ShipScanner', None)
    if not getattr(scanner, '_android_dock_align_adapter', False):
        found.append('ShipScanner.scan 没有挂上')
    pickers = [(SELECTION_TARGET, 'FleetSelectionMixin', 'get_common_rarity_cv')]
    if command != 'ambush11':
        pickers += [(GEMS_TARGET, 'GemsFarming', 'get_common_rarity_cv'),
                    (GEMS_TARGET, 'GemsFarming', 'get_common_rarity_dd')]
    for target, owner, method in pickers:
        picker = getattr(getattr(importlib.import_module(target), owner, None), method, None)
        if not getattr(picker, '_android_dock_pick', False):
            found.append(f'{owner}.{method} 没有挂上')
    return found


def patch_ap_module(module):
    """按模块名接线 / Patches by module name."""
    name = getattr(module, '__name__', '')
    if name == SCANNER_TARGET or (not name and hasattr(module, 'ShipScanner')):
        patch_scanner(module)
    if name == DOCK_TARGET or (not name and hasattr(module, 'Dock')):
        patch_dock(module)
    for target, (owner, method) in PICKERS.items():
        if name == target or (not name and hasattr(module, owner)):
            patch_picker(module, owner, method)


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
    """只拦截船坞、扫描与选船模块。 / Intercepts only the dock, scanner and picking modules."""

    _android_dock_scroll_adapter = True

    def find_spec(self, fullname, path, target=None):
        if fullname not in TARGETS:
            return None
        spec = importlib.machinery.PathFinder.find_spec(fullname, path)
        if spec and spec.loader:
            spec.loader = _Loader(spec.loader)
        return spec


def install():
    """延迟接入选船前回顶；已导入时立即接线，重复安装无副作用。

    Lazily connects the force-to-top before picking, patching already imported modules idempotently.
    """
    for target in TARGETS:
        module = sys.modules.get(target)
        if module is not None:
            patch_ap_module(module)
    if not any(getattr(finder, '_android_dock_scroll_adapter', False) for finder in sys.meta_path):
        sys.meta_path.insert(0, _Finder())
