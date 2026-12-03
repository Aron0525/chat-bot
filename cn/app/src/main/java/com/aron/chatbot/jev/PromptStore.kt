package com.aron.chatbot.jev

import android.content.Context
import android.content.SharedPreferences

/**
 * 提示词的「用户覆盖层」。
 *
 * 默认模板在 [PromptCatalog]，这里只存被改过的那几条。读的时候先看有没有覆盖，
 * 没有就落回默认，所以清掉覆盖 = 恢复出厂，默认模板本身永远不被改写。
 *
 * 存在单独的 SharedPreferences 文件里（不塞进主配置），换版本、清缓存都不会
 * 互相牵连。**没有调用 [init] 时一切照默认走**，单元测试里不需要 Android 环境。
 */
object PromptStore {

    private const val PREFS_NAME = "jev_prompts"
    private const val KEY_PREFIX = "prompt_"

    private var sp: SharedPreferences? = null

    fun init(context: Context) {
        if (sp == null) {
            sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    /** 用户改过的文本；没改过（或改成空白）返回 null。 */
    fun override(id: String): String? =
        sp?.getString(KEY_PREFIX + id, null)?.takeIf { it.isNotBlank() }

    fun isCustomized(id: String): Boolean = override(id) != null

    fun customizedCount(): Int = PromptCatalog.ITEMS.count { isCustomized(it.id) }

    /** 当前生效的模板：改过用改过的，没改用默认。 */
    fun template(id: String): String = override(id) ?: PromptCatalog.template(id)

    /**
     * 存一条覆盖。空白视同恢复默认 —— 把提示词清空再保存，等于不想改。
     * 返回 true 表示现在处于「已修改」状态。
     */
    fun save(id: String, text: String): Boolean {
        val t = text.trim()
        val e = sp ?: return false
        if (t.isEmpty()) {
            e.edit().remove(KEY_PREFIX + id).apply()
            return false
        }
        e.edit().putString(KEY_PREFIX + id, t).apply()
        return true
    }

    fun reset(id: String) {
        sp?.edit()?.remove(KEY_PREFIX + id)?.apply()
    }

    fun resetAll() {
        sp?.edit()?.clear()?.apply()
    }

    /**
     * 把模板里的 `{name}` 换成运行时值。没给值的占位符原样留着 ——
     * 宁可让模型看到 `{style}`，也不要让用户以为自己改了却没生效还看不出来。
     */
    fun render(id: String, values: Map<String, String>): String =
        fill(template(id), values)

    fun fill(template: String, values: Map<String, String>): String {
        var out = template
        for ((k, v) in values) out = out.replace("{$k}", v)
        return out
    }
}
