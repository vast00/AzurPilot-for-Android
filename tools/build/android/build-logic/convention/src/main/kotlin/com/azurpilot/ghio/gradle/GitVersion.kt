package com.azurpilot.ghio.gradle

import org.gradle.api.Project
import java.io.File

/**
 * 独立检出时以自身版本为准；若本检出是子模块，则逐层向上穿过嵌套的父仓库，
 * 以最外层仓库为版本来源
 *
 * A standalone checkout versions itself. When this checkout is a submodule, walk through any
 * nested superprojects and version from the outermost repository instead.
 */
private fun Project.versionGitWorkingDir(): File {
    var workingDir = rootProject.projectDir
    while (true) {
        val superproject = providers.exec {
            workingDir(workingDir)
            commandLine("git", "rev-parse", "--show-superproject-working-tree")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim()
        if (superproject.isEmpty()) return workingDir
        workingDir = File(superproject)
    }
}

/**
 * 上游 CI 只在这些路径变化时前进 APK 版本（.github/workflows/rootfs.yml），否则沿用上一发布版本。
 *
 * The paths whose changes make upstream CI advance the APK version (.github/workflows/rootfs.yml);
 * otherwise it keeps the previous release version.
 */
private val APP_VERSION_PATHS = listOf(
    ":/app", ":/flutter_ui", ":/src", ":/tools/build/android", ":/.github/workflows/rootfs.yml",
)

/**
 * 派生仓（fork）版本取自上游：设置 `azurpilot.upstreamRef` 后，取 HEAD 与该引用的合并基点，
 * 再取基点上最后一个改动应用输入（[APP_VERSION_PATHS]）的提交，与上游 CI 发布 APK 时用的提交
 * 一致。未设置时（上游自身）照旧用 HEAD。fork 自己的提交与合并不改版本。
 *
 * Fork builds take their version from upstream: with `azurpilot.upstreamRef` set, use the merge
 * base of HEAD and that ref, then the last commit at that base touching the app inputs
 * ([APP_VERSION_PATHS]) — the commit upstream CI versions its published APK from. Without the
 * property (upstream itself) HEAD is used as before, so the fork's own commits and merges never
 * change the version.
 */
private fun Project.versionRev(workingDir: File): String {
    val ref = (findProperty("azurpilot.upstreamRef") as String?)?.trim()?.takeIf { it.isNotEmpty() }
        ?: return "HEAD"
    fun git(vararg args: String) = providers.exec {
        workingDir(workingDir)
        commandLine("git", *args)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim()
    val base = git("merge-base", "HEAD", ref)
    check(base.matches(Regex("[0-9a-f]{40}"))) {
        "azurpilot.upstreamRef=$ref is not available; fetch upstream (git fetch origin) or set " +
            "APP_VERSION_NAME/APP_VERSION_CODE. / 找不到上游引用 $ref，请先 git fetch 上游或显式设置版本环境变量"
    }
    return git("log", "-1", "--format=%H", base, "--", *APP_VERSION_PATHS.toTypedArray()).ifEmpty { base }
}

private fun Project.gitCommitTime(workingDir: File, rev: String): Long = providers.exec {
    workingDir(workingDir)
    commandLine("git", "log", "-1", "--format=%ct", rev)
}.standardOutput.asText.get().trim().toLong()

/**
 * APK 版本号只取宿主 HEAD 的提交时间。AP 独立更新不会改变 APK 版本。
 *
 * APP_VERSION_CODE 仍是最高优先级的逃生口（发布事故时可手工钉版）。
 *
 * The APK version code derives only from the host HEAD's commit time; independent AzurPilot
 * (AP) runtime updates do not change it. APP_VERSION_CODE remains the highest-priority escape
 * hatch for hand-pinning a version during a release incident.
 */
internal fun Project.gitVersionCode(): Int {
    System.getenv("APP_VERSION_CODE")?.trim()?.takeIf { it.isNotEmpty() }?.let {
        return it.toInt().also { code -> require(code > 0) { "APP_VERSION_CODE must be positive" } }
    }
    val workingDir = versionGitWorkingDir()
    val own = gitCommitTime(workingDir, versionRev(workingDir))
    return own.toInt()
}

/** 版本名的主干；外壳自身的语义版本线，与内置运行时无关 / The version-name stem; the shell's own semver line, independent of the bundled runtime. */
private const val VERSION_BASE = "1.3"

/**
 * X 从版本方案切换的那个提交起算：该提交是本仓第 303 个（X=0 → 1.3.0），
 * 此后每个提交 +1。
 *
 * X counts commits from the commit that switched the version scheme — that
 * commit is #303 in this repository (X=0 → 1.3.0), and each later commit
 * increments X by one.
 */
private const val VERSION_SCHEME_START_COUNT = 303L

/**
 * 返回 `1.3.<X>` 版本名；运行时版本由 rootfs 清单独立记录。
 *
 * Returns a `1.3.<X>` version name; the runtime version is tracked by the rootfs manifest.
 */
internal fun Project.gitVersionName(): String {
    System.getenv("APP_VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val workingDir = versionGitWorkingDir()
    val rev = versionRev(workingDir)
    val commits = providers.exec {
        workingDir(workingDir)
        commandLine("git", "rev-list", "--count", rev)
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().toLongOrNull() ?: 0L
    val x = (commits - VERSION_SCHEME_START_COUNT).coerceAtLeast(0L)

    return "$VERSION_BASE.$x"
}
