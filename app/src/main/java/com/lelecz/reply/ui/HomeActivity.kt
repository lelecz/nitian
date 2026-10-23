package com.lelecz.reply.ui

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.method.ScrollingMovementMethod
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.lelecz.reply.R
import com.lelecz.reply.ai.AiClient
import com.lelecz.reply.ai.Persona
import com.lelecz.reply.data.SettingsStore
import com.lelecz.reply.data.StatsManager
import com.lelecz.reply.service.AccessibilityGuard
import com.lelecz.reply.service.ReplyFloatService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 主页：总服务开关 + 权限状态 + 页面导航 + 内嵌对话测试。
 * 「总开关」改动即写入并立即生效（修复旧版要点保存才生效的问题）。
 * 「对话测试」：你问我答一句一句来，报错写进对话、点击重试，带最近 25 条上下文。
 */
class HomeActivity : BaseActivity() {

    private lateinit var settings: SettingsStore
    private lateinit var serviceSwitch: Switch
    private lateinit var statusText: TextView

    // ── 对话测试 ──
    private val chatScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val aiClient by lazy { AiClient(settings, StatsManager(this)) }

    /** (role, content) 历史：user/assistant，真实对话语义，最多带最近 25 条 */
    private val chatHistory = mutableListOf<Pair<String, String>>()
    private lateinit var chatScroll: ScrollView
    private lateinit var chatList: LinearLayout
    private lateinit var chatInput: EditText
    private lateinit var chatSendBtn: Button
    private var chatBusy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = SettingsStore(this)
        val container = createPage()
        buildUi(container)
        playEnter(container)
    }

    private fun buildUi(container: LinearLayout) {
        container.addView(title())
        container.addView(subTitle("●ᴗ● 群聊整活小助手 · v${versionName()}"))

        // ── 主服务卡 ──
        val card1 = card()
        card1.addView(sectionTitle("主服务"))

        serviceSwitch = qSwitch().apply {
            text = "启用服务（读屏 + AI 回复总开关）"
            isChecked = settings.serviceEnabled
        }
        attachServiceListener()
        card1.addView(serviceSwitch.let { field("总开关", it) })

        statusText = TextView(this).apply {
            textSize = 13f
            setTextColor(cTextLight)
            setPadding(0, dp(6), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        card1.addView(statusText)

        val permBtn = qBtn("开启无障碍服务", false, blue = true)
        permBtn.setOnClickListener {
            ReplyFloatService.hide(this)
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        card1.addView(permBtn, lp())
        container.addView(card1)

        // ── 对话测试卡（内嵌聊天窗口） ──
        val cardChat = card()
        cardChat.addView(sectionTitle("对话测试"))

        // 当前配置一行看清（改设置页配置后回这里直接测）
        val p = Persona.fromId(settings.persona)
        cardChat.addView(TextView(this).apply {
            text = "${p.label} · 抽象${settings.craziness} / 情趣${settings.flirty} / 毒舌${settings.toxic}"
            textSize = 12f
            setTextColor(cTextLight)
            setPadding(0, 0, 0, dp(8))
        })

        // 消息区：一句一行，可滚动
        chatList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        chatScroll = ScrollView(this).apply {
            addView(chatList)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(300)
            )
        }
        cardChat.addView(chatScroll)
        addChatLine("", "发一句话试试人设效果（带最近 25 条上下文）", cTextLight)

        // 输入行：输入框 + 发送
        val inputRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chatInput = EditText(this).apply {
            hint = "输入消息…"
            qInput()
        }
        chatSendBtn = qBtn("发送", primary = true).apply {
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        chatSendBtn.setOnClickListener { sendChat() }
        inputRow.addView(
            chatInput,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            }
        )
        inputRow.addView(
            chatSendBtn,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        )
        cardChat.addView(inputRow, lp())
        container.addView(cardChat)
    }

    /** 追加一行对话文本，自动滚到底；返回该行（供原地更新为回复/报错） */
    private fun addChatLine(prefix: String, content: String, color: Int): TextView {
        val line = TextView(this).apply {
            textSize = 14f
            setTextColor(color)
            text = if (prefix.isBlank()) content else "$prefix $content"
            setPadding(0, dp(6), 0, dp(6))
            setLineSpacing(dp(2).toFloat(), 1f)
            movementMethod = ScrollingMovementMethod() // 长文本行内可滚动
        }
        chatList.addView(line)
        chatScroll.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        return line
    }

    /** 发送：输入框内容入历史 → 请求 → 原地替换为回复/报错 */
    private fun sendChat() {
        if (chatBusy) return
        val msg = chatInput.text.toString().trim()
        if (msg.isEmpty()) return
        chatHistory.add("user" to msg)
        addChatLine("你:", msg, cText)
        chatInput.setText("")
        requestChat(addChatLine("", "…", cTextLight))
    }

    /** 请求 AI：成功原地写回复；失败原地写报错并支持点击重试 */
    private fun requestChat(line: TextView) {
        chatBusy = true
        setSendEnabled(false)
        line.text = "…"
        mainHandler.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
        chatScope.launch {
            try {
                val reply = aiClient.chatOnce(chatHistory)
                chatHistory.add("assistant" to reply)
                mainHandler.post {
                    line.text = reply
                    line.setTextColor(cText)
                    line.setOnClickListener(null)
                    finishChat()
                }
            } catch (e: Exception) {
                val err = e.message?.take(80) ?: "请求失败"
                mainHandler.post {
                    line.text = "✗ $err\n（点击重试）"
                    line.setTextColor(0xFFD0405E.toInt())
                    line.setOnClickListener { requestChat(line) }
                    finishChat()
                }
            }
        }
    }

    private fun finishChat() {
        chatBusy = false
        setSendEnabled(true)
        mainHandler.post { chatScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setSendEnabled(enabled: Boolean) {
        chatSendBtn.isEnabled = enabled
        chatSendBtn.text = if (enabled) "发送" else "…"
        chatSendBtn.alpha = if (enabled) 1f else 0.5f
    }

    /** 总开关：改动立即写入生效（关闭时顺手收起悬浮窗） */
    private fun attachServiceListener() {
        serviceSwitch.setOnCheckedChangeListener { _, checked ->
            settings.serviceEnabled = checked
            if (!checked) ReplyFloatService.hide(this)
            Toast.makeText(
                this,
                if (checked) "服务已开启" else "服务已关闭（读屏与回复已停止）",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    override fun onResume() {
        super.onResume()
        // 刷新总开关（先解绑监听，避免回写 + 弹 Toast）
        serviceSwitch.setOnCheckedChangeListener(null)
        serviceSwitch.isChecked = settings.serviceEnabled
        attachServiceListener()
        refreshStatus()
    }

    override fun onDestroy() {
        chatScope.cancel()
        super.onDestroy()
    }

    private fun refreshStatus() {
        val a11y = AccessibilityGuard.isEnabled(this)
        val overlay = Settings.canDrawOverlays(this)
        statusText.text = buildString {
            append("无障碍：${if (a11y) "已开启 ✓" else "未开启 ✗"}")
            if (!a11y) append("（点下方按钮去开启）")
            append("\n")
            append("悬浮窗：${if (overlay) "已授权 ✓" else "未授权 ✗（在「应用设置」里开）"}")
        }
    }
}
