"""船坞卡片对齐：改完筛选后滚回顶部，扫描前按截图里卡片的实际位置对齐网格。

上游 ShipScanner 和卡片点击使用写死的 CARD_GRIDS（首行顶边 y=76、行距 227）。实测选旗舰、
清空筛选后的选前排页面，滚动条在顶部，卡片却整体上移约 40 像素，首行顶部被标题栏遮住，
等级、心情全部读错。这里做两件事：
1. 每批筛选、排序、收藏设置结束（wait_loading=True）后，滚动条不在顶部就拖回顶部；
2. 每次 ShipScanner 扫描前，从截图找出卡片行的实际顶边，算出相对写死网格的偏移，
   在该扫描器实例上平移网格（子扫描器和卡片按钮随之平移），不改模块全局网格。
跨页的 DockScanner 自带重新定位，其内部扫描器不参与对齐。缺少目标时只告警跳过，
仅在 Android 运行时安装延迟导入钩子，不改写热更源码。

Dock card alignment: scrolls back to the top after filter changes and aligns the card grid to
where the cards actually are before each scan.

Upstream's ShipScanner and card taps use the hard-coded CARD_GRIDS (first row top at y=76, row
pitch 227). On the flagship picker, and the vanguard picker after the filter is cleared, the
scrollbar sits at the top while the cards are shifted up by about 40 pixels, hiding the first
row's top under the header, so every level and morale reads wrong. This (1) drags the scrollbar
to the top after each batch of dock settings when it is not there, and (2) before every
ShipScanner scan, finds the actual card-row top edges in the screenshot, computes the offset from
the hard-coded grid and moves that scanner instance's grids (sub-scanners and card buttons move
with it) without touching the module-level grids. DockScanner, which repositions on its own, is
left alone. Missing targets only warn; installs lazy import hooks only in the Android runtime.
"""

import functools
import importlib.abc
import importlib.machinery
import inspect
import sys

DOCK_TARGET = 'module.retire.dock'
SCANNER_TARGET = 'module.retire.scanner'
TARGETS = (DOCK_TARGET, SCANNER_TARGET)
SETTERS = ('dock_favourite_set', 'dock_sort_method_dsc_set', 'dock_filter_set')

# 写死网格的几何（1280x720）/ Geometry of the hard-coded grid at 1280x720.
GRID_TOP = 76
ROW_PITCH = 227
# 卡片顶部属性条（稀有度、等级、心情、状态）高度 / Height of the card top attribute strip.
CARD_STRIP = 80
# 卡片区可见范围：上为标题栏下沿，下为底部选择栏上沿 / Visible card area between header and bottom bar.
VISIBLE_TOP = 56
VISIBLE_BOTTOM = 625
# 取第 2–7 列做行统计，避开首列可能出现的「离队」卡 / Columns 2-7, skipping a possible "remove" card.
SCAN_X = (258, 1240)
GAP_STD = 20
MIN_GAP_ROWS = 6
MIN_CARD_ROWS = 10


def _warn(module, message):
    logger = getattr(module, 'logger', None)
    if logger is not None:
        logger.warning(message)
    else:
        print(f'[azurpilot] {message}', file=sys.stderr)


def card_phase(row_std, y0=VISIBLE_TOP):
    """从逐行标准差找第一条「空白行→卡片」顶边，返回相对写死网格的相位偏移，找不到返回 None。

    Finds the first gap-to-card top edge in per-row standard deviations and returns its phase
    offset from the hard-coded grid in (-ROW_PITCH/2, ROW_PITCH/2], or None when none is found.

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


def grid_offset(phase):
    """把相位换成可用偏移：两行属性条都要落在可见范围内，取绝对值最小的候选。

    Turns a phase into a usable offset whose two scanned rows keep their attribute strips inside
    the visible area, preferring the smallest shift.
    """
    candidates = sorted((phase + ROW_PITCH * k for k in (-1, 0, 1, 2)), key=abs)
    for offset in candidates:
        top = GRID_TOP + offset
        if top >= VISIBLE_TOP and top + ROW_PITCH + CARD_STRIP <= VISIBLE_BOTTOM:
            return offset
    return 0


def row_std(image):
    """截图卡片区逐行灰度标准差 / Per-row grayscale std of the card area."""
    import numpy as np

    area = np.asarray(image)[VISIBLE_TOP:VISIBLE_BOTTOM, SCAN_X[0]:SCAN_X[1]]
    gray = area.mean(axis=2) if area.ndim == 3 else area
    return np.std(gray, axis=1).tolist()


def detect_offset(image):
    """返回卡片网格应平移的 y 偏移；无法判断时返回 0 / The y shift for the card grid, 0 if unknown."""
    phase = card_phase(row_std(image))
    return 0 if phase is None else grid_offset(phase)


def patch_dock(module):
    """为船坞设置接入「回到顶部」；缺少目标时跳过，重复调用无副作用。

    Adds the scroll-to-top step to dock settings; skips missing targets and is idempotent.
    """
    dock = getattr(module, 'Dock', None)
    scroll = getattr(module, 'DOCK_SCROLL', None)
    if dock is None or scroll is None:
        _warn(module, 'Android 船坞滚动适配与当前源码不匹配（缺少 Dock 或 DOCK_SCROLL），已跳过')
        return
    if getattr(dock, '_android_dock_scroll_adapter', False):
        return

    def ensure_top(self):
        # 用新截图判断：筛选刚确认，旧截图可能还是切换前的列表。
        self.device.screenshot()
        if not scroll.appear(main=self) or scroll.at_top(main=self):
            return
        module.logger.info('[船坞] 列表不在顶部，先滚回顶部再识别')
        if scroll.set_top(main=self) and callable(getattr(self, 'handle_dock_cards_loading', None)):
            # 拖动后刷新截图并等卡片稳定，后续扫描读的是对齐后的画面。
            self.handle_dock_cards_loading(skip_first_screenshot=False)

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
            # wait_loading=False 是连续设置中的一步，等这一批最后一次设置再对齐，避免重复拖动。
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


def patch_scanner(module):
    """扫描前按截图对齐 ShipScanner 网格；DockScanner 内部扫描器除外，重复调用无副作用。

    Aligns ShipScanner grids to the screenshot before each scan, except DockScanner's inner
    scanner; idempotent.
    """
    scanner_cls = getattr(module, 'ShipScanner', None)
    if scanner_cls is None or not callable(getattr(scanner_cls, 'scan', None)) \
            or not callable(getattr(scanner_cls, 'move', None)):
        _warn(module, 'Android 船坞网格对齐与当前源码不匹配（缺少 ShipScanner.scan/move），已跳过')
        return
    if getattr(scanner_cls, '_android_dock_align_adapter', False):
        return
    logger = getattr(module, 'logger', None)
    original_scan = scanner_cls.scan

    @functools.wraps(original_scan)
    def scan(self, image, *args, **kwargs):
        if not getattr(self, '_android_no_align', False) and image is not None:
            try:
                target = detect_offset(image)
            except Exception as error:
                target = getattr(self, '_android_grid_offset', 0)
                if logger is not None:
                    logger.warning(f'[船坞] 卡片网格对齐失败，沿用当前位置: {error}')
            current = getattr(self, '_android_grid_offset', 0)
            if target != current:
                self.move((0, target - current))
                self._android_grid_offset = target
                if logger is not None:
                    logger.info(f'[船坞] 卡片网格按截图对齐: 偏移 {target}（写死网格首行顶边 y={GRID_TOP}）')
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
                # 跨页扫描自己按空白行重新定位，避免两套平移叠加。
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
    """延迟接入船坞对齐；已导入时立即接线，重复安装无副作用。

    Lazily connects dock alignment, patching already imported modules idempotently.
    """
    for target in TARGETS:
        module = sys.modules.get(target)
        if module is not None:
            patch_ap_module(module)
    if not any(getattr(finder, '_android_dock_scroll_adapter', False) for finder in sys.meta_path):
        sys.meta_path.insert(0, _Finder())
