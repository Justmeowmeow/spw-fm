package com.spw.fm.host

import com.spw.fm.engine.*
import com.spw.fm.store.*
import com.spw.fm.BuildInfo

import java.lang.reflect.InvocationTargetException
import kotlin.coroutines.Continuation

/**
 * SPW 宿主只读听歌记录查询桥接（严禁写入宿主 Room 数据库）。
 * 所有混淆符号均集中引自 [SpwHostSymbols]。
 */
internal object SpwHostDataBridge {
    private data class RawTrackRow(
        val id: String,
        val path: String,
        val playCount: Int,
        val addedTimeMs: Long,
        val isFavorite: Boolean
    )

    private data class RawListenAgg(
        val listenCount: Int,
        val lastPlayedAtMs: Long,
        val totalDurationMs: Long
    )

    fun readListeningBehavior(): HostReadResult<HostBehaviorSnapshot> = try {
        val appDb = resolveAppDatabase()
        val trackRows = queryTracksBasic(appDb)
        val listenAgg = try {
            queryListenAggregates(appDb)
        } catch (error: Exception) {
            FmLog.warnOnce("fm-read-listen-table", "读取宿主听歌记录表失败，回退为曲目播放计数", error)
            emptyMap()
        }

        val byId = LinkedHashMap<String, HostTrackBehavior>(trackRows.size)
        val byPath = LinkedHashMap<String, HostTrackBehavior>(trackRows.size)
        for (row in trackRows) {
            val agg = listenAgg[row.id]
            val behavior = HostTrackBehavior(
                trackId = row.id,
                path = row.path,
                playCount = maxOf(row.playCount, agg?.listenCount ?: 0),
                addedTimeMs = row.addedTimeMs,
                lastPlayedAtMs = agg?.lastPlayedAtMs ?: 0L,
                totalListenDurationMs = agg?.totalDurationMs ?: 0L,
                isFavorite = row.isFavorite
            )
            if (row.id.isNotBlank()) byId[row.id] = behavior
            val norm = TrackKeyRules.normalizePathKey(row.path)
            if (norm.isNotBlank()) byPath[norm] = behavior
        }

        HostReadResult.Available(
            HostBehaviorSnapshot(
                byId = byId,
                byNormalizedPath = byPath,
                hasListenTableData = listenAgg.isNotEmpty()
            )
        )
    } catch (error: ReflectiveOperationException) {
        val cause = (error as? InvocationTargetException)?.targetException
        if (cause is Error && cause !is LinkageError) throw cause
        val typeName = (cause ?: error).javaClass.simpleName
        FmLog.warnOnce("fm-read-behavior:$typeName", "读取宿主听歌行为失败", cause ?: error)
        HostReadResult.Unavailable(typeName)
    } catch (error: LinkageError) {
        val typeName = error.javaClass.simpleName
        FmLog.warnOnce("fm-read-behavior-link:$typeName", "宿主听歌行为接口不兼容", error)
        HostReadResult.Unavailable(typeName)
    } catch (error: SecurityException) {
        val typeName = error.javaClass.simpleName
        FmLog.warnOnce("fm-read-behavior-sec:$typeName", "读取宿主听歌行为被拒绝", error)
        HostReadResult.Unavailable(typeName)
    }

    fun readPlaylists(): HostReadResult<List<HostPlaylistSummary>> = try {
        val appDb = resolveAppDatabase()
        val playlists = ArrayList<Pair<String, String>>()
        runReaderPreparedQuery(appDb, "SELECT id, title FROM Playlist ORDER BY `order` ASC") { stmt, api ->
            while (api.step(stmt)) {
                val id = api.getText(stmt, 0)
                val title = api.getText(stmt, 1)
                if (id.isNotBlank()) playlists.add(id to title.ifBlank { "未命名歌单" })
            }
        }
        val tracksByPlaylist = LinkedHashMap<String, MutableList<String>>()
        runReaderPreparedQuery(appDb, "SELECT playlistId, trackId FROM PlaylistTrack ORDER BY `order` ASC") { stmt, api ->
            while (api.step(stmt)) {
                val pid = api.getText(stmt, 0)
                val tid = api.getText(stmt, 1)
                if (pid.isNotBlank() && tid.isNotBlank()) {
                    tracksByPlaylist.getOrPut(pid) { ArrayList() }.add(tid)
                }
            }
        }
        HostReadResult.Available(
            playlists.map { (id, title) ->
                HostPlaylistSummary(id = id, title = title, trackIds = tracksByPlaylist[id].orEmpty())
            }
        )
    } catch (error: ReflectiveOperationException) {
        val cause = (error as? InvocationTargetException)?.targetException
        if (cause is Error && cause !is LinkageError) throw cause
        val typeName = (cause ?: error).javaClass.simpleName
        FmLog.warnOnce("fm-read-playlists:$typeName", "读取宿主歌单列表失败", cause ?: error)
        HostReadResult.Unavailable(typeName)
    } catch (error: LinkageError) {
        val typeName = error.javaClass.simpleName
        FmLog.warnOnce("fm-read-playlists-link:$typeName", "宿主歌单接口不兼容", error)
        HostReadResult.Unavailable(typeName)
    } catch (error: SecurityException) {
        val typeName = error.javaClass.simpleName
        FmLog.warnOnce("fm-read-playlists-sec:$typeName", "读取宿主歌单被拒绝", error)
        HostReadResult.Unavailable(typeName)
    }

    private fun resolveAppDatabase(): Any {
        val sym = SpwHostSymbols.resolved()
        val holderCls = Class.forName(sym.appDatabaseHolderClass)
        val holderInstance = holderCls.getField(sym.appDatabaseHolderInstance).get(null)
            ?: throw ReflectiveOperationException("无法获取 AppDatabase 持有者实例")
        val getter = holderCls.getMethod(sym.appDatabaseGetter)
        return getter.invoke(holderInstance) ?: throw ReflectiveOperationException("无法获取 AppDatabase 实例")
    }

    private fun queryTracksBasic(appDb: Any): List<RawTrackRow> {
        val rows = ArrayList<RawTrackRow>()
        val sql = "SELECT id, path, playCount, addedTime, isFavorite FROM Track"
        runReaderPreparedQuery(appDb, sql) { stmt, api ->
            while (api.step(stmt)) {
                rows.add(
                    RawTrackRow(
                        id = api.getText(stmt, 0),
                        path = api.getText(stmt, 1),
                        playCount = api.getInt(stmt, 2),
                        addedTimeMs = api.getLong(stmt, 3),
                        isFavorite = api.getInt(stmt, 4) != 0
                    )
                )
            }
        }
        return rows
    }

    private fun queryListenAggregates(appDb: Any): Map<String, RawListenAgg> {
        val map = LinkedHashMap<String, RawListenAgg>()
        val sql = "SELECT trackId, COUNT(*), MAX(startTime), COALESCE(SUM(duration), 0) FROM Listen GROUP BY trackId"
        runReaderPreparedQuery(appDb, sql) { stmt, api ->
            while (api.step(stmt)) {
                val trackId = api.getText(stmt, 0)
                if (trackId.isBlank()) continue
                map[trackId] = RawListenAgg(
                    listenCount = api.getInt(stmt, 1),
                    lastPlayedAtMs = api.getLong(stmt, 2),
                    totalDurationMs = api.getLong(stmt, 3)
                )
            }
        }
        return map
    }

    private class StatementApi(stmtCls: Class<*>) {
        private val stepMethod = stmtCls.getMethod("step")
        private val isNullMethod = stmtCls.getMethod("isNull", Int::class.javaPrimitiveType)
        private val getTextMethod = stmtCls.getMethod("getText", Int::class.javaPrimitiveType)
        private val getIntMethod = stmtCls.getMethod("getInt", Int::class.javaPrimitiveType)
        private val getLongMethod = stmtCls.getMethod("getLong", Int::class.javaPrimitiveType)

        fun step(stmt: Any): Boolean = stepMethod.invoke(stmt) as? Boolean ?: false
        fun isNull(stmt: Any, index: Int): Boolean = isNullMethod.invoke(stmt, index) as? Boolean ?: true
        fun getText(stmt: Any, index: Int): String = if (isNull(stmt, index)) "" else (getTextMethod.invoke(stmt, index) as? String ?: "")
        fun getInt(stmt: Any, index: Int): Int = if (isNull(stmt, index)) 0 else (getIntMethod.invoke(stmt, index) as? Int ?: 0)
        fun getLong(stmt: Any, index: Int): Long = if (isNull(stmt, index)) 0L else (getLongMethod.invoke(stmt, index) as? Long ?: 0L)
    }

    private fun runReaderPreparedQuery(
        appDb: Any,
        sql: String,
        consumer: (stmt: Any, api: StatementApi) -> Unit
    ) {
        val roomDbCls = Class.forName(SpwHostSymbols.ROOM_DATABASE_CLASS)
        val roomDbKtCls = Class.forName(SpwHostSymbols.ROOM_DATABASE_KT_CLASS)
        val pooledConnCls = Class.forName(SpwHostSymbols.POOLED_CONNECTION_CLASS)
        val stmtCls = Class.forName(SpwHostSymbols.SQLITE_STATEMENT_CLASS)

        val useReader = roomDbKtCls.getMethod(
            "useReaderConnection",
            roomDbCls,
            Function2::class.java,
            Continuation::class.java
        )
        val usePrepared = pooledConnCls.getMethod(
            "usePrepared",
            String::class.java,
            Function1::class.java,
            Continuation::class.java
        )
        val stmtApi = StatementApi(stmtCls)
        val stmtHandler: (Any?) -> Any? = { stmt ->
            if (stmt != null) consumer(stmt, stmtApi)
            Unit
        }
        val readerBlock: (Any?, Any?) -> Any? = { transactor, cont ->
            usePrepared.invoke(transactor, sql, stmtHandler, cont)
        }
        runHostBlocking { cont ->
            useReader.invoke(null, appDb, readerBlock, cont)
        }
    }

    private fun runHostBlocking(suspendTailCall: (Continuation<Any?>) -> Any?): Any? {
        val buildersCls = Class.forName(SpwHostSymbols.COROUTINES_BUILDERS_KT_CLASS)
        val emptyCtxCls = Class.forName(SpwHostSymbols.EMPTY_COROUTINE_CONTEXT_CLASS)
        val emptyCtx = emptyCtxCls.getField("INSTANCE").get(null)
        val coroutineContextCls = Class.forName("kotlin.coroutines.CoroutineContext")
        val runBlockingMethod = buildersCls.getMethod("runBlocking", coroutineContextCls, Function2::class.java)
        val block: (Any?, Any?) -> Any? = { _, cont ->
            @Suppress("UNCHECKED_CAST")
            suspendTailCall(cont as Continuation<Any?>)
        }
        return runBlockingMethod.invoke(null, emptyCtx, block)
    }
}
