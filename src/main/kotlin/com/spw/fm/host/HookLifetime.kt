package com.spw.fm.host

import com.spw.fm.engine.*
import com.spw.fm.store.*
import com.spw.fm.BuildInfo

/** 宿主注册可能晚于卸载返回；只在锁内登记所有权，在锁外逆序解除 Hook。 */
internal class HookLifetime {
    private val lock = Any()
    private var closed = false
    private val releases = mutableListOf<() -> Unit>()

    fun commit(update: () -> Unit): Boolean = synchronized(lock) {
        if (closed) {
            false
        } else {
            update()
            true
        }
    }

    fun add(release: () -> Unit, update: () -> Unit = {}): Boolean {
        val accepted = commit {
            releases.add(release)
            update()
        }
        if (!accepted) release()
        return accepted
    }

    fun close(update: () -> Unit = {}) {
        val owned = synchronized(lock) {
            if (closed) return
            closed = true
            update()
            releases.toList().also { releases.clear() }
        }
        var failure: Throwable? = null
        owned.asReversed().forEach { release ->
            try {
                release()
            } catch (error: Throwable) {
                if (error is Error && failure !is Error) {
                    failure?.let(error::addSuppressed)
                    failure = error
                } else if (failure == null) {
                    failure = error
                } else {
                    failure.addSuppressed(error)
                }
                FmLog.warn("解除 Hook 失败", error)
            }
        }
        failure?.let { throw it }
    }
}
