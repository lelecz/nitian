package com.lelecz.reply.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 设置存储：API Key / Base URL / 模型 / 风格强度 / 开关
 * 全部保存在本地 SharedPreferences，不上传。
 */
class SettingsStore(context: Context) {

    private val sp: SharedPreferences =
        context.getSharedPreferences("reply_settings", Context.MODE_PRIVATE)

    companion object {
        const val DEFAULT_BASE_URL = "https://token.sensenova.cn/v1"
        const val DEFAULT_MODEL = "sensenova-6.8-flash-lite"
    }

    var apiKey: String
        get() = sp.getString("api_key", "") ?: ""
        set(v) = sp.edit().putString("api_key", v.trim()).apply()

    var baseUrl: String
        get() = sp.getString("base_url", DEFAULT_BASE_URL) ?: DEFAULT_BASE_URL
        set(v) = sp.edit().putString("base_url", v.trim()).apply()

    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) = sp.edit().putString("model", v.trim()).apply()

    /** 服务总开关 */
    var serviceEnabled: Boolean
        get() = sp.getBoolean("service_enabled", true)
        set(v) = sp.edit().putBoolean("service_enabled", v).apply()

    /** 抽象逆天程度 1~5 */
    var craziness: Int
        get() = sp.getInt("craziness", 3)
        set(v) = sp.edit().putInt("craziness", v.coerceIn(1, 5)).apply()

    /** 软情趣程度 1~10 */
    var flirty: Int
        get() = sp.getInt("flirty", 2)
        set(v) = sp.edit().putInt("flirty", v.coerceIn(1, 10)).apply()

    /** 毒舌程度 1~10（吐槽/讽刺/阴阳怪气的强度） */
    var toxic: Int
        get() = sp.getInt("toxic", 2)
        set(v) = sp.edit().putInt("toxic", v.coerceIn(1, 10)).apply()

    /** 响应超时（秒）10~300，默认 60（与原固定值一致） */
    var timeoutSec: Int
        get() = sp.getInt("timeout_sec", 60)
        set(v) = sp.edit().putInt("timeout_sec", v.coerceIn(10, 300)).apply()

    /** 人设包 id（normal/catgirl/yandere/brat/eagle/custom） */
    var persona: String
        get() = sp.getString("persona", "normal") ?: "normal"
        set(v) = sp.edit().putString("persona", v).apply()

    /** 自定义人设提示词（persona == custom 时追加到 system prompt） */
    var customPersona: String
        get() = sp.getString("custom_persona", "") ?: ""
        set(v) = sp.edit().putString("custom_persona", v.trim()).apply()

    /** 只监听指定群（逗号分隔的群名关键词） */
    var groupFilter: String
        get() = sp.getString("group_filter", "") ?: ""
        set(v) = sp.edit().putString("group_filter", v.trim()).apply()

    /** 是否自动发送（true=点悬浮窗直接发；false=点后复制到剪贴板） */
    var autoSend: Boolean
        get() = sp.getBoolean("auto_send", true)
        set(v) = sp.edit().putBoolean("auto_send", v).apply()

    /**
     * 关闭消息防抖（敏感模式，管理员密码解锁）：
     * false=防抖开启（默认，触发节流 1s + 重复内容永不触发）
     * true=防抖关闭（触发节流 200ms/稳定等待 300ms，重复内容 5 秒冷却后可再触发）
     */
    var noDebounce: Boolean
        get() = sp.getBoolean("no_debounce", false)
        set(v) = sp.edit().putBoolean("no_debounce", v).apply()

    /** 当前正在回复的会话包名（如 com.tencent.mobileqq） */
    var lastChatPackage: String
        get() = sp.getString("last_chat_pkg", "") ?: ""
        set(v) = sp.edit().putString("last_chat_pkg", v).apply()

    /** 18+ 内容已用管理员密码解锁 */
    var contentUnlocked: Boolean
        get() = sp.getBoolean("content_unlocked", false)
        set(v) = sp.edit().putBoolean("content_unlocked", v).apply()

    /** 导出全部设置为 Map（用于备份） */
    fun exportAll(): Map<String, Any?> = sp.all

    /** 从 Map 导入设置（合并写入）；保护项拒绝导入覆盖，防止伪造备份绕过密码门 */
    fun importAll(data: Map<String, Any?>) {
        val protect = setOf("content_unlocked")
        val ed = sp.edit()
        data.forEach { (k, v) ->
            if (k in protect) return@forEach
            when (v) {
                is String -> ed.putString(k, v)
                is Int -> ed.putInt(k, v)
                is Boolean -> ed.putBoolean(k, v)
                is Long -> ed.putLong(k, v)
                is Float -> ed.putFloat(k, v)
            }
        }
        ed.apply()
    }
}
