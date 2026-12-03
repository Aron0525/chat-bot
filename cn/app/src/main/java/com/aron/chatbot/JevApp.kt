package com.aron.chatbot

import android.app.Application
import com.aron.chatbot.jev.PromptStore

/**
 * 进程级初始化。提示词覆盖层要在任何一次请求之前装好 —— 无障碍服务、
 * 设置页、编辑页都可能先起来，所以放在这里，而不是散在各个 Activity 里。
 */
class JevApp : Application() {
    override fun onCreate() {
        super.onCreate()
        PromptStore.init(this)
    }
}
