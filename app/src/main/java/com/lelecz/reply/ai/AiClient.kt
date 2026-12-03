package com.lelecz.reply.ai

import com.lelecz.reply.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容接口客户端（支持商汤、火山引擎、智谱、DeepSeek、通义千问等所有兼容 OpenAI 格式的 API）。
 * 用法：设置页填 API Key + Base URL + 模型名 → generate 生成 3 条建议回复。
 */
class AiClient(
    private val settings: SettingsStore,
    private val stats: com.lelecz.reply.data.StatsManager? = null
) {

    private val baseClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    /** 每次请求按当前设置套用响应超时（改设置后无需重启服务即生效） */
    private fun http(): OkHttpClient =
        baseClient.newBuilder()
            .readTimeout(settings.timeoutSec.toLong(), TimeUnit.SECONDS)
            .build()

    /** 生成建议回复列表，风格按 settings 的 craziness / flirty 调节 */
    suspend fun generateReplies(
        chatContext: List<String>,   // 最近聊天记录（最后一条是对方消息）
        lastMessage: String
    ): List<String> = withContext(Dispatchers.IO) {
        val key = settings.apiKey
        if (key.isBlank()) throw Exception("请先在设置页填写 API Key")

        // Key 校验：不能是 URL（用户容易把网址填到 key 里）
        if (key.startsWith("http")) {
            throw Exception("API Key 格式不对：应填密钥，不要填网址")
        }

        val prompt = PromptBuilder.build(
            craziness = settings.craziness,
            flirty = settings.flirty,
            toxic = settings.toxic,
            persona = Persona.fromId(settings.persona),
            customPersona = settings.customPersona,
            chatContext = chatContext,
            lastMessage = lastMessage,
            unlocked = settings.contentUnlocked
        )

        val payload = JSONObject()
            .put("model", settings.model)
            .put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", prompt.system))
                .put(JSONObject().put("role", "user").put("content", prompt.user)))
            .put("temperature", 0.95)
            .put("max_tokens", 10000)

        val url = settings.baseUrl.trimEnd('/') + "/chat/completions"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        http().newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string() ?: ""
                // 限流/错误：抛给上层友好提示
                throw Exception("HTTP ${resp.code}: ${errBody.take(120)}")
            }
            val body = resp.body?.string() ?: ""
            android.util.Log.e("AiClient", "原始返回: ${body.take(500)}")
            parseReplies(body)
        }
    }

    /**
     * 对话测试（主页内嵌聊天用）：单句问答，不是 3 条建议。
     * history = [(role, content)]，role ∈ {user, assistant}，自动带最近 25 条上下文。
     * system 复用 PromptBuilder 的风格等级（人设/滑块/18R 全生效），仅把"3条建议"指令换成单句回复。
     * @throws Exception 网络/HTTP 错误，上层把报错写进对话并可点击重试
     */
    suspend fun chatOnce(history: List<Pair<String, String>>): String = withContext(Dispatchers.IO) {
        val key = settings.apiKey
        if (key.isBlank()) throw Exception("请先在设置页填写 API Key")
        if (key.startsWith("http")) throw Exception("API Key 格式不对：应填密钥，不要填网址")

        val base = PromptBuilder.build(
            craziness = settings.craziness,
            flirty = settings.flirty,
            toxic = settings.toxic,
            persona = Persona.fromId(settings.persona),
            customPersona = settings.customPersona,
            chatContext = emptyList(),
            lastMessage = "",
            unlocked = settings.contentUnlocked
        )
        // 单句对话版 system：替换"3条建议"相关指令（解析端也只取第一条，双保险）
        val system = base.system
            .replace(
                "你的任务是：对群里最新一条消息，给出【3条】可以直接发送的回复建议。",
                "你们正在一对一聊天。你的任务是：直接回复对方最新一句话。"
            )
            .replace(
                "5. 不要客套、不要解释，直接给 3 条回复，每条一行。",
                "5. 每次只回复一条，不要编号、不要解释、不要客套。"
            )

        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", system))
        history.takeLast(25).forEach { (role, content) ->
            messages.put(org.json.JSONObject().put("role", role).put("content", content))
        }

        val payload = org.json.JSONObject()
            .put("model", settings.model)
            .put("messages", messages)
            .put("temperature", 0.95)
            .put("max_tokens", 200)

        val url = settings.baseUrl.trimEnd('/') + "/chat/completions"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $key")
            .addHeader("Content-Type", "application/json")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        http().newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string() ?: ""
                throw Exception("HTTP ${resp.code}: ${errBody.take(120)}")
            }
            val body = resp.body?.string() ?: ""
            parseReplies(body).firstOrNull()?.takeIf { it.isNotBlank() }
                ?: throw Exception("模型没返回内容")
        }
    }

    /**
     * 拉取可用模型列表（OpenAI 兼容 GET {baseUrl}/models）。
     * 设置页"拉取模型列表"按钮调用，返回模型 id 列表。
     */
    suspend fun fetchModels(): List<String> = withContext(Dispatchers.IO) {
        val key = settings.apiKey
        if (key.isBlank()) throw Exception("请先填写 API Key")
        if (key.startsWith("http")) throw Exception("API Key 格式不对：应填密钥，不要填网址")

        val url = settings.baseUrl.trimEnd('/') + "/models"
        val request = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $key")
            .get()
            .build()

        // 拉模型列表是轻量操作：独立短超时（连接8s+读10s）快速失败，
        // 不复用生成请求的 timeoutSec（默认60s）——网络抖动时不再干等一分钟才报错
        val quickClient = baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()

        quickClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string() ?: ""
                throw Exception("HTTP ${resp.code}: ${errBody.take(120)}")
            }
            val body = resp.body?.string() ?: ""
            val json = try { JSONObject(body) } catch (e: Exception) {
                throw Exception("返回不是有效 JSON")
            }
            val arr = json.optJSONArray("data")
                ?: throw Exception("返回中没有 data 字段（该服务商可能不支持 /models）")
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("id")?.takeIf { it.isNotBlank() }
            }
        }
    }

    private fun parseReplies(body: String): List<String> {
        val json = try { JSONObject(body) } catch (e: Exception) {
            return listOf("[返回非JSON] ${body.take(120)}")
        }

        // 记录 token 用量（OpenAI 兼容接口的 usage.total_tokens）
        try {
            val usage = json.optJSONObject("usage")
            if (usage != null) {
                val total = usage.optInt("total_tokens", 0)
                if (total > 0) stats?.recordTokens(total)
            }
        } catch (_: Exception) {}

        val content = json.optJSONArray("choices")
            ?.optJSONObject(0)
            ?.optJSONObject("message")
            ?.optString("content", "")

        if (content == null) {
            // 可能是 error 响应
            val err = json.optString("error", "")
            return listOf("[API错误] ${err.ifEmpty { body.take(120) }}")
        }
        if (content.isBlank()) {
            return listOf("[模型返回空内容] 检查模型名/余额/API权限")
        }

        android.util.Log.e("AiClient", "模型content: ${content.take(300)}")

        // 期望模型输出用换行或序号分隔的多条建议；逐行清洗
        val lines = content.split("\n")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { it.replace(Regex("^\\d+[.、)]\\s*"), "").trim() }
            .filter { it.isNotBlank() }

        // 过滤掉过长的行（超过 80 字的可能是模型的解释文字）
        val replies = lines.filter { it.length <= 80 }.take(3)

        // 兜底：按行解析不到时，按标点拆成短句
        if (replies.size < 2) {
            val fallback = content
                .replace(Regex("[。！？!?；;]"), "$0|")
                .split("|")
                .map { it.trim() }
                .filter { it.isNotBlank() && it.length <= 80 }
                .take(3)
            if (fallback.isNotEmpty()) return fallback
            // 终极兜底：原始内容截断为一条（用户能看到模型到底返回了啥）
            return listOf("[原始返回] ${content.take(120)}")
        }
        return replies
    }
}

data class BuiltPrompt(val system: String, val user: String)

/**
 * 提示词构造：抽象逆天思维回路 + 软情趣，按强度缩放。
 */
object PromptBuilder {

    fun build(craziness: Int, flirty: Int, toxic: Int = 2, persona: Persona = Persona.NORMAL, customPersona: String = "", chatContext: List<String>, lastMessage: String, unlocked: Boolean = false): BuiltPrompt {
        val crazy = craziness.coerceIn(1, 5)
        val flirt = flirty.coerceIn(1, 10)
        val tox = toxic.coerceIn(1, 10)

        // 抽象逆天等级描述
        val crazyDesc = when (crazy) {
            1 -> "回复正常、礼貌、简洁。"
            2 -> "偶尔玩梗，语气轻松。"
            3 -> "脑回路清奇，爱接梗，会用离谱但好笑的比喻，带点阴阳怪气。"
            4 -> "非常抽象：跳脱的脑回路、无厘头比喻、网络热梗、一本正经胡说八道。"
            else -> "极致抽象：思维完全逆天，用最离谱的联想回答最普通的问题，梗密度拉满，令人蚌埠住。"
        }

        // 18R 生效条件：管理员密码已解锁 且 软情趣拉满 10 级（显式状态，UI 有 18R状态 行同步显示）
        val r18 = unlocked && flirt == 10

        // 软情趣等级描述（1~10）；只有 10 级 + 解锁才切露骨
        val flirtDesc = when (flirt) {
            1 -> "保持正常朋友距离，不暧昧。"
            2 -> "语气亲切，偶尔撒娇。"
            3 -> "带一点软软的暧昧感，会撩但不过火，像互有好感的朋友。"
            4 -> "明显打情骂俏，暧昧拉满，但保持可爱不低俗。"
            5 -> "暧昧浓度再升一档：主动撩拨、俏皮挑逗，半真半假地开撩。"
            6 -> "大胆示好：甜腻腻地撒娇、若即若离的试探，把对方撩得心痒。"
            7 -> "挑逗升级：带暗示的双关、坏笑着逗弄，让对话充满来电感。"
            8 -> "火花四溅：用俏皮又带点露骨的双关和暧昧挑逗步步紧逼，氛围感拉满。"
            9 -> "极致撩拨：几乎明示的暧昧挑逗、带诱惑意味的暗示，只差捅破窗户纸。"
            else -> if (r18)
                "18R 露骨模式：性暗示直白、成人向拉满，大胆露骨地撩拨挑逗，火力全开。"
            else
                "撩人天花板：挑逗、撩拨、暧昧暗示全开，字字带着电流，让人招架不住。"
        }

        // 毒舌等级描述（1~10）
        val toxicDesc = when (tox) {
            1 -> "完全不毒舌：语气友善温暖，纯夸不损。"
            2 -> "偶尔轻微吐槽，点到为止，不伤和气。"
            3 -> "会阴阳怪气一小下，带点小讽刺但很可爱。"
            4 -> "毒舌上线：经常调侃、拆台、翻白眼，但还是朋友间的玩笑。"
            5 -> "嘴上不饶人：高频吐槽、戳痛点、话里带刺，笑里藏刀。"
            6 -> "毒舌加重：讽刺升级，喜欢用反讽和夸张比喻损人，让人又气又笑。"
            7 -> "嘴毒心不毒：句句扎心但有分寸，损完还会偷偷补一句软话。"
            8 -> "毒舌全开：密集输出讽刺、阴阳怪气、反向夸奖，让人血压拉满。"
            9 -> "极度毒舌：话里带刀、句句扎心，主打一个「扎完你还得谢谢我」。"
            else -> "毒舌天花板：嘲讽、阴阳、反讽、挖苦全拉满，损人不带脏字但刀刀见血。"
        }

        val personaAppend = when {
            persona == Persona.CUSTOM && customPersona.isNotBlank() ->
                "\n\n【自定义人设】必须严格遵守以下人设设定：\n${customPersona.trim()}"
            persona.systemAppend.isNotBlank() -> "\n\n${persona.systemAppend}"
            else -> ""
        }

        // 第 7 条 = 内容尺度总闸：18R 生效（解锁+10级）才放开，否则维持软限制
        val rule7 = if (r18)
            "7. 暧昧挑逗允许大胆露骨、成人向（18R）；硬底线：不人身攻击、不揭伤疤、不骂脏话、不涉及真实人物与违法内容。$personaAppend"
        else
            "7. 暧昧挑逗要含蓄风趣有分寸，绝不低俗下流，不做露骨描写；毒舌也要有底线，不人身攻击、不揭伤疤、不骂脏话。$personaAppend"

        val system = """
            你是一个群聊气氛组高手，平时在朋友的群里聊天。你的任务是：对群里最新一条消息，给出【3条】可以直接发送的回复建议。
            要求：
            1. $crazyDesc
            2. $flirtDesc
            3. $toxicDesc
            4. 每条回复不超过 40 字，口语化，像真人打字，不要有"作为AI""好的呢"这类机器感。
            5. 不要客套、不要解释，直接给 3 条回复，每条一行。
            6. 适当使用 emoji，但不要每个都用。
            $rule7
        """.trimIndent()

        val user = buildString {
            append("群聊最近记录：\n")
            chatContext.takeLast(8).forEach { append(it).append("\n") }
            append("\n最新消息：").append(lastMessage)
            append("\n\n请给出 3 条回复建议：")
        }

        return BuiltPrompt(system, user)
    }
}
