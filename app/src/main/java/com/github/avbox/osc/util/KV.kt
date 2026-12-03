package com.github.avbox.osc.util

import android.content.Context

import com.github.avbox.osc.util.kv.KVCodec
import com.tencent.mmkv.MMKV

object KV {

    private const val MMAP_ID = "avbox_kv"

    private var store: MMKV? = null

    @JvmStatic
    fun init(context: Context) {
        val appContext = context.applicationContext
        MMKV.initialize(appContext ?: context)
        store = MMKV.mmkvWithID(MMAP_ID, MMKV.SINGLE_PROCESS_MODE)
    }

    @JvmStatic
    fun <T> put(key: String, value: T?): Boolean {
        val instance = requireStore()
        if (value == null) {
            instance.removeValueForKey(key)
            return true
        }
        val encoded: String
        try {
            encoded = KVCodec.encode(value)
        } catch (e: Throwable) {
            AppLog.e("echo-kv encode-failed key=" + key + " valueType=" + value.javaClass.name + " " + e.message)
            return false
        }
        val ok = instance.encode(key, encoded)
        if (!ok) AppLog.e("echo-kv put-failed key=" + key + " valueType=" + value.javaClass.name)
        return ok
    }

    @JvmStatic
    fun <T> get(key: String): T? {
        return getInternal(key, null)
    }

    @JvmStatic
    fun <T> get(key: String, defaultValue: T?): T {
        @Suppress("UNCHECKED_CAST")
        return getInternal(key, defaultValue) as T
    }

    private fun <T> getInternal(key: String, defaultValue: T?): T? {
        Probe.countKvCall()
        return KVCodec.decode(key, requireStore(), defaultValue)
    }

    @JvmStatic
    fun contains(key: String): Boolean {
        return requireStore().containsKey(key)
    }

    @JvmStatic
    fun delete(key: String) {
        requireStore().removeValueForKey(key)
    }

    @JvmStatic
    fun keys(prefix: String): List<String> {
        val all = requireStore().allKeys()
        val matched = ArrayList<String>()
        if (all == null) return matched
        for (key in all) {
            if (key != null && key.startsWith(prefix)) matched.add(key)
        }
        return matched
    }

    @JvmStatic
    fun sync() {
        store?.sync()
    }

    /** 导出全部键值（已编码的原始字符串），用于整包备份。 */
    @JvmStatic
    fun exportAll(): Map<String, String> {
        val instance = requireStore()
        val result = LinkedHashMap<String, String>()
        val all = instance.allKeys() ?: return result
        for (key in all) {
            if (key == null) continue
            val raw = try {
                instance.decodeString(key)
            } catch (e: Throwable) {
                AppLog.e("echo-kv export-failed key=" + key + " " + e.message)
                null
            }
            if (raw != null) result[key] = raw
        }
        return result
    }

    /** 用备份内容整体覆盖当前键值，用于恢复。 */
    @JvmStatic
    fun importAll(values: Map<String, String>): Boolean {
        return importAll(values, null)
    }

    /**
     * 用备份内容整体覆盖当前键值。
     *
     * [preservePrefix] 非空时，先把当前以该前缀开头的键值原样留存，覆盖完成后再写回，
     * 用于恢复备份时保护不随包迁移的本机配置（如 WebDAV 凭据）。
     */
    @JvmStatic
    fun importAll(values: Map<String, String>, preservePrefix: String?): Boolean {
        val instance = requireStore()
        val preserved = LinkedHashMap<String, String>()
        if (!preservePrefix.isNullOrEmpty()) {
            val current = instance.allKeys()
            if (current != null) {
                for (key in current) {
                    if (key == null || !key.startsWith(preservePrefix)) continue
                    val raw = try {
                        instance.decodeString(key)
                    } catch (e: Throwable) {
                        null
                    }
                    if (raw != null) preserved[key] = raw
                }
            }
        }
        instance.clearAll()
        var ok = true
        for ((key, raw) in values) {
            if (!instance.encode(key, raw)) ok = false
        }
        for ((key, raw) in preserved) {
            if (!instance.encode(key, raw)) ok = false
        }
        instance.sync()
        return ok
    }

    private fun requireStore(): MMKV {
        val instance = store
        if (instance == null) throw IllegalStateException("KV.init(Context) 未调用") // i18n: keep(异常消息)
        return instance
    }
}
