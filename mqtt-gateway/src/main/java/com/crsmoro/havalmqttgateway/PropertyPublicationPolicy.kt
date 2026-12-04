package com.crsmoro.havalmqttgateway

/** null means legacy mode; an empty map is an intentional publish-none selection. */
internal class PropertyPublicationPolicy(intervalsMs: Map<String, Long>?) {
    @Volatile private var intervalsMs: Map<String, Long>? = intervalsMs
    private val lastAt = HashMap<String, Long>()
    private val lastValue = HashMap<String, String>()
    private val latestValue = HashMap<String, String>()
    fun isEnabled(key: String): Boolean { val settings = intervalsMs; return settings == null || key in settings }
    @Synchronized fun observe(key: String, value: String) { latestValue[key] = value }
    @Synchronized fun latest(key: String): String? = latestValue[key]
    @Synchronized fun initializeCached(key: String, value: String, nowMs: Long): Boolean {
        if (!isEnabled(key)) return false
        val interval = intervalsMs?.get(key)
        if (interval == null || interval == 0L) {
            latestValue[key] = value
            lastValue[key] = value
            lastAt[key] = nowMs
            return true
        }
        return shouldPublish(key, value, nowMs)
    }
    @Synchronized fun hasPeriodicProperties(): Boolean = intervalsMs?.values?.any { it > 0L } == true
    @Synchronized fun dueAt(key: String): Long? {
        val interval = intervalsMs?.get(key) ?: return null
        if (interval <= 0L) return null
        return lastAt[key]?.plus(interval)
    }
    @Synchronized fun replace(settings: Map<String, Long>?): Map<String, String> {
        val previous = intervalsMs
        intervalsMs = settings
        val keys = latestValue.keys.toList()
        keys.forEach { key ->
            val oldInterval = previous?.get(key)
            val newInterval = settings?.get(key)
            val wasEnabled = previous == null || key in previous
            val nowEnabled = settings == null || key in settings
            if ((!wasEnabled && nowEnabled) ||
                ((previous == null && newInterval != null) || (wasEnabled && nowEnabled && oldInterval != newInterval))) {
                lastAt.remove(key)
                lastValue.remove(key)
            }
        }
        return latestValue.filterKeys { key ->
            val wasEnabled = previous == null || key in previous
            val nowEnabled = settings == null || key in settings
            (!wasEnabled && nowEnabled) ||
                ((previous == null && settings?.get(key) != null) ||
                    (wasEnabled && nowEnabled && previous?.get(key) != settings?.get(key)))
        }
    }
    @Synchronized fun clear(key: String) { lastAt.remove(key); lastValue.remove(key); latestValue.remove(key) }
    @Synchronized fun clearAll() { lastAt.clear(); lastValue.clear(); latestValue.clear() }
    @Synchronized fun shouldPublish(key: String, value: String, nowMs: Long): Boolean {
        val interval = intervalsMs?.get(key) ?: return intervalsMs == null
        latestValue[key] = value
        if (interval == 0L) {
            if (lastValue[key] == value) return false
            lastValue[key] = value
            lastAt[key] = nowMs
            return true
        }
        val previous = lastAt[key]
        if (previous != null && (nowMs < previous || nowMs - previous < interval)) return false
        lastAt[key] = nowMs
        lastValue[key] = value
        return true
    }
}
