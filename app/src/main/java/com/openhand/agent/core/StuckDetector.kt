package com.openhand.agent.core

import java.security.MessageDigest

/**
 * Tracks screen fingerprints across steps to detect:
 * 1) Consecutive unchanged screens (tap had no effect / loading stuck)
 * 2) Ping-pong oscillation loops (A -> B -> A -> B)
 */
class StuckDetector(
    private val maxIdenticalStreak: Int = 2,
    private val maxHardStuck: Int = 4
) {
    private val recentHashes = ArrayDeque<String>()

    fun reset() {
        recentHashes.clear()
    }

    fun computeHash(snapshot: ScreenSnapshot): String {
        val signature = buildString {
            append(snapshot.packageName).append('|')
            append(snapshot.activityName).append('|')
            snapshot.elements.take(40).forEach { el ->
                append(el.label.take(24)).append(':')
                append(el.bounds.left / 16).append(',')
                append(el.bounds.top / 16).append(';')
            }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    /** Read-only check used before taking a SMART screenshot to predict whether this screen repeats/oscillates. */
    fun wouldBeStuck(hash: String): Boolean {
        val list = recentHashes.toMutableList()
        list.add(hash)
        val n = list.size
        var streak = 1
        for (i in n - 2 downTo 0) {
            if (list[i] == hash) streak++ else break
        }
        if (streak >= maxIdenticalStreak) return true
        return n >= 4 && list[n - 1] == list[n - 3] && list[n - 2] == list[n - 4] && list[n - 1] != list[n - 2]
    }

    fun record(hash: String): StuckStatus {
        recentHashes.addLast(hash)
        while (recentHashes.size > 8) {
            recentHashes.removeFirst()
        }

        val list = recentHashes.toList()
        val n = list.size

        // Count consecutive identical hashes from tail
        var streak = 1
        for (i in n - 2 downTo 0) {
            if (list[i] == hash) streak++ else break
        }

        if (streak >= maxHardStuck) {
            return StuckStatus(
                isStuck = true,
                shouldAbort = true,
                hint = "屏幕已连续 $streak 步没有任何变化，为防止死循环已自动停止。"
            )
        }

        if (streak >= maxIdenticalStreak) {
            return StuckStatus(
                isStuck = true,
                shouldAbort = false,
                hint = "注意：上一步操作后界面没有变化（连续 $streak 次相同画面），请换一个元素点击、滑动列表或返回上一页，不要重复点击同一个位置。"
            )
        }

        // Detect A -> B -> A -> B oscillation
        if (n >= 4 && list[n - 1] == list[n - 3] && list[n - 2] == list[n - 4] && list[n - 1] != list[n - 2]) {
            return StuckStatus(
                isStuck = true,
                shouldAbort = false,
                hint = "注意：系统检测到页面在两个界面间来回跳转（死循环迹象），请尝试不同路径或直接调用 ask_user 请求用户协助。"
            )
        }

        return StuckStatus(isStuck = false, shouldAbort = false, hint = null)
    }
}

data class StuckStatus(
    val isStuck: Boolean,
    val shouldAbort: Boolean,
    val hint: String?
)
