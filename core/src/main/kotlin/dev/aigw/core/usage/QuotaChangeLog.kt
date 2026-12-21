package dev.aigw.core.usage

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.aigw.core.store.KeyValueStore

/** 一次账号余额变动（刷新额度时对比上一次已知余额得出）。 */
data class QuotaChange(
    val atMillis: Long,
    val providerId: String,
    val uid: String,
    val nickname: String,
    val before: Long,
    val after: Long,
    val unit: String = "",
    val cause: String = "",
) {
    val delta: Long get() = after - before
}

/**
 * 额度变动账本（持久化的环形缓冲，最新在前）。
 *
 * 上游只有少数供应商提供积分流水（小浣熊），多数供应商的额度只在刷新时给出一个总数；
 * 这里在每次刷新成功时对比上一次已知余额，把差值和触发原因记下来——
 * 额度中心的「余额变动」时间线据此回答「额度是怎么没的 / 怎么来的」。
 */
class QuotaChangeLog(
    private val store: KeyValueStore,
    private val capacity: Int = 200,
) {
    private val items = ArrayDeque<QuotaChange>()

    init {
        load()
    }

    @Synchronized
    fun add(change: QuotaChange) {
        items.addFirst(change)
        while (items.size > capacity) items.removeLast()
        persist()
    }

    /** 最新在前。 */
    @Synchronized
    fun list(): List<QuotaChange> = items.toList()

    @Synchronized
    fun clear() {
        items.clear()
        persist()
    }

    private fun persist() {
        val array = JsonArray()
        for (c in items) {
            array.add(JsonObject().apply {
                addProperty("at", c.atMillis)
                addProperty("providerId", c.providerId)
                addProperty("uid", c.uid)
                addProperty("nickname", c.nickname)
                addProperty("before", c.before)
                addProperty("after", c.after)
                addProperty("unit", c.unit)
                addProperty("cause", c.cause)
            })
        }
        store.write(STORE_KEY, array.toString())
    }

    private fun load() {
        val raw = store.read(STORE_KEY) ?: return
        val array = runCatching { JsonParser.parseString(raw).asJsonArray }.getOrNull() ?: return
        for (element in array) {
            val obj = runCatching { element.asJsonObject }.getOrNull() ?: continue
            val change = runCatching {
                QuotaChange(
                    atMillis = obj.get("at").asLong,
                    providerId = obj.get("providerId").asString,
                    uid = obj.get("uid").asString,
                    nickname = obj.get("nickname").asString,
                    before = obj.get("before").asLong,
                    after = obj.get("after").asLong,
                    unit = obj.get("unit").asString,
                    cause = obj.get("cause").asString,
                )
            }.getOrNull() ?: continue
            items.addLast(change)
        }
        while (items.size > capacity) items.removeLast()
    }

    companion object {
        const val STORE_KEY = "quota/changes.json"
    }
}
