package com.yueying.player.data

import android.content.SharedPreferences

/**
 * SharedPreferences 安全读（数据保留审计）：Android 的 getString/getInt
 * 等在键的实际类型与期望不一致时抛 ClassCastException——旧版本改过
 * 类型、系统备份恢复了异型值、或文件被写坏时，启动路径（主题/隐私/
 * DoH/启动守卫）一读就崩且每次启动重演，安全模式也救不了（守卫本身
 * 就在读 prefs）。本组扩展统一兜底：
 * - 类型对得上：原样返回（与原生 get* 完全一致）；
 * - 数值/字符串可无损互转（如 Int 存、Long 读，版本间改类型）：
 *   转换返回并把正确类型回写，之后恢复原生快路径；
 * - 实在对不上（Boolean 存、String 读等损坏）：删该键返回默认值，
 *   只丢这一项设置，不连累整档、不崩溃循环。
 */
private fun SharedPreferences.rawValue(key: String): Any? =
    runCatching { all[key] }.getOrNull()

private fun SharedPreferences.repair(key: String, write: (SharedPreferences.Editor) -> Unit) {
    runCatching { edit().also(write).apply() }
}

fun SharedPreferences.safeString(key: String, defValue: String?): String? =
    try {
        getString(key, defValue)
    } catch (_: ClassCastException) {
        when (val raw = rawValue(key)) {
            is Number, is Boolean -> raw.toString().also { v ->
                repair(key) { it.putString(key, v) }
            }
            else -> {
                repair(key) { it.remove(key) }
                defValue
            }
        }
    }

fun SharedPreferences.safeBoolean(key: String, defValue: Boolean): Boolean =
    try {
        getBoolean(key, defValue)
    } catch (_: ClassCastException) {
        val coerced = when (val raw = rawValue(key)) {
            is String -> raw.toBooleanStrictOrNull()
            is Number -> raw.toInt() != 0
            else -> null
        }
        if (coerced != null) {
            repair(key) { it.putBoolean(key, coerced) }
            coerced
        } else {
            repair(key) { it.remove(key) }
            defValue
        }
    }

fun SharedPreferences.safeInt(key: String, defValue: Int): Int =
    try {
        getInt(key, defValue)
    } catch (_: ClassCastException) {
        val coerced = when (val raw = rawValue(key)) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull()
            else -> null
        }
        if (coerced != null) {
            repair(key) { it.putInt(key, coerced) }
            coerced
        } else {
            repair(key) { it.remove(key) }
            defValue
        }
    }

fun SharedPreferences.safeLong(key: String, defValue: Long): Long =
    try {
        getLong(key, defValue)
    } catch (_: ClassCastException) {
        val coerced = when (val raw = rawValue(key)) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull()
            else -> null
        }
        if (coerced != null) {
            repair(key) { it.putLong(key, coerced) }
            coerced
        } else {
            repair(key) { it.remove(key) }
            defValue
        }
    }

fun SharedPreferences.safeFloat(key: String, defValue: Float): Float =
    try {
        getFloat(key, defValue)
    } catch (_: ClassCastException) {
        val coerced = when (val raw = rawValue(key)) {
            is Number -> raw.toFloat()
            is String -> raw.trim().toFloatOrNull()
            else -> null
        }?.takeIf { it.isFinite() }
        if (coerced != null) {
            repair(key) { it.putFloat(key, coerced) }
            coerced
        } else {
            repair(key) { it.remove(key) }
            defValue
        }
    }
