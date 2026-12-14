package com.azurpilot.ghio.domain

/**
 * 装备码的协议校验，供虚拟屏特权桥与主屏桥共用：只接受有界的 Base64 文本。
 *
 * Equipment-code protocol validation shared by the virtual-display privileged bridge and the
 * primary-display bridge: only bounded Base64 text is accepted.
 */
object EquipmentCode {
    /**
     * 装备码文本上限，远小于协议行上限，限制输入和剪贴板输出量。
     *
     * Equipment-code text cap, below the protocol line cap, bounding input and clipboard output.
     */
    const val MAX_LENGTH = 4096

    private const val MIN_LENGTH = 16
    private val PATTERN = Regex("[A-Za-z0-9+/]+={0,2}")

    /**
     * 判断文本是否为合法装备码：长度在界内、按 4 对齐且只含 Base64 字符。
     *
     * Whether the text is a valid equipment code: bounded length, a multiple of 4, Base64 only.
     *
     * @param code 待校验文本 / the text to validate
     * @return 合法返回 true / true when valid
     */
    fun isValid(code: String): Boolean =
        code.length in MIN_LENGTH..MAX_LENGTH && code.length % 4 == 0 && PATTERN.matches(code)
}
