"""船坞改完筛选、排序或收藏后先把列表拉回顶部，再交给上游按固定网格识别和点击。

游戏切换筛选后会保留旧的滚动位置；上游 ShipScanner 和卡片点击使用写死的 CARD_GRIDS，
列表停在半行时等级、心情全部读错（紧急委托换旗舰、换前排都会遇到）。这里在每一批筛选
设置结束（wait_loading=True）后检查滚动条，不在顶部才拖回顶部并等待卡片稳定；列表不可
滚动或已在顶部时不做任何操作。仅在 Android 运行时安装延迟导入钩子，不改写热更源码。

Scrolls the dock back to the top after the filter, sort or favourite setting changes, before
upstream reads and taps cards on its fixed grid.

The game keeps the old scroll offset when filters change, while upstream's ShipScanner and card
taps use the hard-coded CARD_GRIDS, so a list resting mid-row misreads every level and morale
(seen in GemsFarming flagship and vanguard swaps). After each batch of dock settings
(wait_loading=True) this checks the scrollbar and drags it to the top only when needed, then
waits for the cards to settle; a list that cannot scroll or is already at the top is left alone.
Installs a lazy import hook only in the Android runtime without rewriting hot-updated sources.
"""

import functools
import importlib.abc
import importlib.machinery
import inspect
import sys

TARGET = 'module.retire.dock'
SETTERS = ('dock_favourite_set', 'dock_sort_method_dsc_set', 'dock_filter_set')


def _warn(module, message):
    logger = getattr(module, 'logger', None)
    if logger is not None:
        logger.warning(message)
    else:
        print(f'[azurpilot] {message}', file=sys.stderr)


def patch_ap_module(module):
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

    def wrap(name, original):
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
        setattr(dock, name, wrap(name, original))
    dock._android_dock_ensure_top = ensure_top
    dock._android_dock_scroll_adapter = True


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
    """只拦截船坞模块。 / Intercepts only the dock module."""

    _android_dock_scroll_adapter = True

    def find_spec(self, fullname, path, target=None):
        if fullname != TARGET:
            return None
        spec = importlib.machinery.PathFinder.find_spec(fullname, path)
        if spec and spec.loader:
            spec.loader = _Loader(spec.loader)
        return spec


def install():
    """延迟接入船坞滚动对齐；已导入时立即接线，重复安装无副作用。

    Lazily connects dock scroll alignment, patching an already imported module idempotently.
    """
    module = sys.modules.get(TARGET)
    if module is not None:
        patch_ap_module(module)
    if not any(getattr(finder, '_android_dock_scroll_adapter', False) for finder in sys.meta_path):
        sys.meta_path.insert(0, _Finder())
