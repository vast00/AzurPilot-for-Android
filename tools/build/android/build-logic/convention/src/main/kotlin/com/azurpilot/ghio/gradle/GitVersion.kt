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

/** 派生仓（fork）设置的上游引用；上游自身不设置。 / The upstream ref a fork sets; upstream itself leaves it unset. */
private fun Project.upstreamRef(): String? =
    (findProperty("azurpilot.upstreamRef") as String?)?.trim()?.takeIf { it.isNotEmpty() }

private fun Project.git(workingDir: File, vararg args: String): String = providers.exec {
    workingDir(workingDir)
    commandLine("git", *args)
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim()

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
    val ref = upstreamRef() ?: return "HEAD"
    val base = git(workingDir, "merge-base", "HEAD", ref)
    check(base.matches(Regex("[0-9a-f]{40}"))) {
        "azurpilot.upstreamRef=$ref is not available; fetch upstream (git fetch origin) or set " +
            "APP_VERSION_NAME/APP_VERSION_CODE. / 找不到上游引用 $ref，请先 git fetch 上游或显式设置版本环境变量"
    }
    return git(workingDir, "log", "-1", "--format=%H", base, "--", *APP_VERSION_PATHS.toTypedArray()).ifEmpty { base }
}

/**
 * 派生仓（fork）已合入的最新上游发布标签（如 `v2.0.0`）。上游 App 按版本名和 Mirror酱上的最新
 * 发布比较来提示更新，fork 用同一个版本名，就和上游正式版一样：已合入的版本不提示，上游发了
 * 更新的版本才提示。fork 不打自己的标签，所以 HEAD 可达的版本标签都来自上游。上游自身返回 null。
 *
 * The newest upstream release tag (e.g. `v2.0.0`) the fork has merged. The upstream app compares
 * its version name with the latest release on MirrorChyan to offer updates; using the same name
 * makes the fork behave like the official build: no prompt for the merged release, a prompt once
 * upstream publishes a newer one. The fork never tags, so version tags reachable from HEAD are
 * upstream's. Returns null for upstream itself.
 */
private fun Project.forkReleaseTag(workingDir: File): String? {
    upstreamRef() ?: return null
    return git(workingDir, "describe", "--tags", "--abbrev=0", "--match", "v[0-9]*", "HEAD")
        .takeIf { VERSION_TAG_REGEX.matches(it) }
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
    // fork 合入了上游发布标签时，取该标签提交的时间，与上游发布的 APK 版本号一致。
    // When the fork merged an upstream release tag, use that tag's commit time, matching the released APK.
    forkReleaseTag(workingDir)?.let { return gitCommitTime(workingDir, "$it^{commit}").toInt() }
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
 * 返回版本名：优先环境变量 `APP_VERSION_NAME`，其次当前 HEAD 上的版本 Tag（去掉 `v` 前缀），
 * 最后回退到 `1.3.<X>`；运行时版本由 rootfs 清单独立记录。
 *
 * Returns the APK version name: `APP_VERSION_NAME` first, then an exact version tag on `HEAD`
 * (without the leading `v`), falling back to `1.3.<X>`.
 */
private val VERSION_TAG_REGEX = Regex("^v?([0-9]+\\.[0-9]+\\.[0-9]+(?:[.-][0-9A-Za-z.-]+)?)$")

internal fun Project.gitVersionName(): String {
    System.getenv("APP_VERSION_NAME")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    val workingDir = versionGitWorkingDir()
    forkReleaseTag(workingDir)?.let { tag -> return VERSION_TAG_REGEX.matchEntire(tag)!!.groupValues[1] }
    val tags = providers.exec {
        workingDir(workingDir)
        commandLine("git", "tag", "--points-at", "HEAD", "--sort=-creatordate")
        isIgnoreExitValue = true
    }.standardOutput.asText.get().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
    tags.firstNotNullOfOrNull { VERSION_TAG_REGEX.matchEntire(it)?.groupValues?.get(1) }?.let { return it }
    val commits = providers.exec {
        workingDir(workingDir)
        commandLine("git", "rev-list", "--count", versionRev(workingDir))
        isIgnoreExitValue = true
    }.standardOutput.asText.get().trim().toLongOrNull() ?: 0L
    val x = (commits - VERSION_SCHEME_START_COUNT).coerceAtLeast(0L)

    return "$VERSION_BASE.$x"
}
