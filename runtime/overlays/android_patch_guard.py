"""fork 自己的补丁失效就停：任务开始前核对补丁是否真的挂上，没挂上就停用该任务。

运行时补丁靠函数名挂到热更源码上，上游改名或改结构后补丁会挂不上。过去只告警跳过，任务照样
按没有补丁的行为跑。这里在调度器启动每个任务前核对登记过的补丁：
- 只影响部分任务的补丁失效：停用正要开始的这个任务，其他任务照常；
- 影响全部任务的补丁失效：直接停止调度器；
- 连任务入口都挂不上：让调度器启动失败，而不是在没有核对的情况下运行。
只管 fork 自己登记的补丁，上游自带的补丁不受影响。

Stops when one of the fork's own patches is not in effect. Runtime patches attach to hot-updated
sources by name and silently fall off when upstream renames things. Before each task this checks
the registered patches: a patch that serves some tasks disables the task about to start, a patch
that serves every task stops the scheduler, and when even the task entry point cannot be hooked the
scheduler fails to start. Upstream's own overlays are not involved.
"""

import functools
import importlib.abc
import importlib.machinery
import sys

TARGET = 'alas'

# 补丁名 → (适用任务或 None 表示全部, 核对函数) / patch name → (task commands or None for all, verifier).
CHECKS = {}
# 安装阶段就失败的补丁：补丁名 → (适用任务或 None, 原因) / Patches that failed to install.
FAILED = {}


def register(name, commands, verify):
    """登记补丁；verify(command, config) 返回问题列表，空列表表示补丁有效。

    Registers a patch; verify(command, config) returns a list of problems, empty when in effect.
    """
    CHECKS[name] = (commands, verify)


def fail(name, commands, reason):
    """记录安装失败的补丁。 / Records a patch that failed to install."""
    FAILED[name] = (commands, str(reason))
    print(f'[azurpilot] {name} patch failed to install: {reason}', file=sys.stderr)


def problems(command, config=None):
    """核对适用于该任务的补丁，返回 [(补丁名, 是否影响全部任务, 原因)]。

    Checks the patches that serve this command; returns [(patch, serves every task, reason)].
    """
    found = []
    for name, (commands, reason) in FAILED.items():
        if commands is None or command in commands:
            found.append((name, commands is None, f'安装失败: {reason}'))
    for name, (commands, verify) in CHECKS.items():
        if name in FAILED or (commands is not None and command not in commands):
            continue
        try:
            reasons = list(verify(command, config))
        except Exception as error:
            # 核对本身出错等于无法确认补丁有效，按失效处理。
            # A verifier that errors cannot confirm the patch, so it counts as not in effect.
            reasons = [f'核对失败: {type(error).__name__}: {error}']
        found.extend((name, commands is None, reason) for reason in reasons)
    return found


def patch_ap_module(module):
    """在任务入口前加核对；找不到入口时抛错，让调度器启动失败。可重复调用。

    Adds the check in front of the task entry; raises when the entry is missing so the scheduler
    fails to start. Idempotent.
    """
    owner = getattr(module, 'AzurLaneAutoScript', None)
    original = getattr(owner, 'run', None)
    if not callable(original):
        raise RuntimeError('找不到 AzurLaneAutoScript.run，无法核对补丁，停止启动调度器')
    if getattr(original, '_android_patch_guard', False):
        return

    @functools.wraps(original)
    def run(self, command, *args, **kwargs):
        found = problems(command, self.config)
        if not found:
            return original(self, command, *args, **kwargs)
        for name, _, reason in found:
            module.logger.critical(f'[补丁核对] 「{name}」补丁没有生效：{reason}')
        if any(everything for _, everything, _ in found):
            module.logger.critical('[补丁核对] 该补丁影响所有任务，调度器停止运行')
            sys.exit(1)
        module.logger.critical(f'[补丁核对] 停用任务 `{command}`，其他任务继续')
        self.config.Scheduler_Enable = False
        return True

    run._android_patch_guard = True
    owner.run = run


class _Loader(importlib.abc.Loader):
    def __init__(self, original):
        self.original = original

    def create_module(self, spec):
        return self.original.create_module(spec)

    def exec_module(self, module):
        self.original.exec_module(module)
        patch_ap_module(module)


class _Finder(importlib.abc.MetaPathFinder):
    _android_patch_guard = True

    def find_spec(self, fullname, path, target=None):
        if fullname != TARGET:
            return None
        spec = importlib.machinery.PathFinder.find_spec(fullname, path)
        if spec and spec.loader:
            spec.loader = _Loader(spec.loader)
        return spec


def install():
    """延迟接到调度器入口；重复安装无副作用。 / Lazily hooks the scheduler entry; idempotent."""
    module = sys.modules.get(TARGET)
    if module is not None:
        patch_ap_module(module)
    if not any(getattr(finder, '_android_patch_guard', False) for finder in sys.meta_path):
        sys.meta_path.insert(0, _Finder())
