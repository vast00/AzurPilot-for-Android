package com.azurpilot.ghio.domain

/**
 * 主屏桥的装备码校验：只接受有界的 Base64 文本。
 *
 * Equipment-code validation for the primary-display bridge: only bounded Base64 text is accepted.
 */
object EquipmentCode {
    /**
     * 装备码文本上限，远小于协议行上限，限制输入和剪贴板输出量。
     *
     * Equipment-code text cap, below the protocol line cap, bounding input and clipboard output.
     */
    const val MAX_LENGTH = 4096

    private val PATTERN = Regex("[A-Za-z0-9+/]+={0,2}")

    /**
     * 判断文本是否为合法装备码：规则与上游虚拟屏桥一致（非空、不超上限、只含 Base64 字符）。
     *
     * Whether the text is a valid equipment code, by the same rule as upstream's virtual-display
     * bridge: non-empty, within the cap, Base64 characters only.
     *
     * @param code 待校验文本 / the text to validate
     * @return 合法返回 true / true when valid
     */
    fun isValid(code: String): Boolean =
        code.isNotEmpty() && code.length <= MAX_LENGTH && PATTERN.matches(code)
}
