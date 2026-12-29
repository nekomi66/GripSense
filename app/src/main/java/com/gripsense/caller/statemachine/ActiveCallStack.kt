package com.gripsense.caller.statemachine

/**
 * 双来电/多来电叠加栈：
 * - 按时间戳优先展示最新处于 RINGING 且未被外滑静音收起的会话；
 * - 外滑静音收起只标记 collapsedBySwipe（不挂断、不删除，保留在栈中直到通知移除或电话状态结束）；
 * - 当前展示会话被移除时自动推进到下一最新 RINGING 会话，点击操作严格绑定对应会话自身的 PendingIntent。
 */
class ActiveCallStack {

    private val lock = Any()
    private val items = LinkedHashMap<String, CapsuleSession>()

    fun upsert(session: CapsuleSession, preserveCollapsed: Boolean = true) {
        synchronized(lock) {
            val key = keyOf(session)
            val existing = items[key]
            val merged = if (preserveCollapsed && existing != null && existing.collapsedBySwipe) {
                session.copy(collapsedBySwipe = true)
            } else {
                session
            }
            items[key] = merged
        }
    }

    fun get(key: String): CapsuleSession? = synchronized(lock) { items[key] }

    fun findByNotificationKey(notificationKey: String): CapsuleSession? = synchronized(lock) {
        items.values.firstOrNull { it.notificationKey == notificationKey }
    }

    fun findBySessionId(sessionId: String): CapsuleSession? = synchronized(lock) {
        items.values.firstOrNull { it.sessionId == sessionId }
    }

    /**
     * 查找同一路通话对应的通话中（三键态）会话：
     * 先按通知 key 精确匹配，再退到同通知 key 的非通话中会话，最后按同包/运营商通话域匹配已有三键会话。
     * 避免 Telecom 接听后更换通知 key 时产生「三键会话 + 响铃会话」双份叠加或互相覆盖。
     */
    fun findInCallByKeyOrPackage(
        notificationKey: String?,
        packageName: String?,
        isCarrierPackageHint: Boolean = false
    ): CapsuleSession? = synchronized(lock) {
        val all = items.values
        if (notificationKey != null) {
            all.firstOrNull { it.isSecondaryInCall && it.notificationKey == notificationKey }?.let { return@synchronized it }
        }
        if (packageName.isNullOrBlank()) return@synchronized null
        all.firstOrNull {
            it.isSecondaryInCall && !it.isSimulated &&
                (it.packageName == packageName || (isCarrierPackageHint && it.isCarrierCall))
        }
    }

    fun activeInCallSessions(): List<CapsuleSession> = synchronized(lock) {
        items.values.filter { it.isSecondaryInCall && !it.collapsedBySwipe }
            .sortedByDescending { it.timestampMs }
    }

    fun removeById(id: String): CapsuleSession? = synchronized(lock) {
        val key = items.entries.firstOrNull { it.key == id || it.value.sessionId == id }?.key
            ?: return null
        items.remove(key)
    }

    fun removeByNotificationKey(notificationKey: String): CapsuleSession? {
        synchronized(lock) {
            val entry = items.entries.firstOrNull { it.value.notificationKey == notificationKey } ?: return null
            items.remove(entry.key)
            return entry.value
        }
    }

    fun markCollapsedBySwipe(sessionId: String) {
        synchronized(lock) {
            val key = items.keys.firstOrNull { items[it]?.sessionId == sessionId } ?: return
            val s = items[key] ?: return
            items[key] = s.copy(collapsedBySwipe = true)
        }
    }

    fun markExpanded(sessionId: String) {
        synchronized(lock) {
            val key = items.keys.firstOrNull { items[it]?.sessionId == sessionId } ?: return
            val s = items[key] ?: return
            items[key] = s.copy(collapsedBySwipe = false)
        }
    }

    fun nextDisplaySession(): CapsuleSession? = synchronized(lock) {
        items.values
            .filter { !it.collapsedBySwipe && !it.isSecondaryInCall }
            .maxByOrNull { it.timestampMs }
    }

    fun activeSessions(): List<CapsuleSession> = synchronized(lock) {
        items.values.sortedByDescending { it.timestampMs }
    }

    fun ringingCount(): Int = synchronized(lock) {
        items.values.count { !it.isSecondaryInCall }
    }

    fun size(): Int = synchronized(lock) { items.size }

    fun clear() {
        synchronized(lock) { items.clear() }
    }

    private fun keyOf(session: CapsuleSession): String = session.notificationKey ?: session.sessionId
}
