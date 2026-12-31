package com.spw.fm.host

import com.spw.fm.engine.*
import com.spw.fm.store.*
import com.spw.fm.BuildInfo

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 集中维护 Salt Player for Windows (SPW 1.21.0) 宿主反射与字节码 Hook 符号。
 * 未来 SPW 升级导致混淆符号变化时，只需在此文件统一核对更新，并同步通过 verify-abi.ps1 门禁。
 */
internal object SpwHostSymbols {
    @Volatile
    private var cachedResolved: ResolvedHostSymbols? = null

    /**
     * 获取经过运行时自动校验/适配的宿主符号快照。
     * 静态常量匹配时零扫描直接返回；仅在 SPW 更新导致混淆符号变化时解析宿主归档并缓存。
     */
    fun resolved(loader: ClassLoader = SpwHostSymbols::class.java.classLoader): ResolvedHostSymbols {
        cachedResolved?.let { return it }
        synchronized(this) {
            cachedResolved?.let { return it }
            val result = SpwHostSymbolResolver.resolveLive(loader)
            cachedResolved = result
            return result
        }
    }

    internal fun resetResolvedCacheForTest() {
        synchronized(this) { cachedResolved = null }
    }

    // 按实际 Class 隔离缓存；包括空候选，避免失败时逐次扫描，也不固定宿主 ClassLoader。
    private val readGetters = object : ClassValue<Map<Class<*>, List<Method>>>() {
        override fun computeValue(type: Class<*>): Map<Class<*>, List<Method>> = type.methods
            .filter {
                it.parameterCount == 0 && it.declaringClass != Any::class.java &&
                    !Modifier.isStatic(it.modifiers) && !it.isBridge && !it.isSynthetic
            }
            .groupBy { it.returnType }
    }

    /** 仅用于桥接层已确认语义的只读 getter；同类型多个候选时不猜测。 */
    fun readGetter(owner: Class<*>, mappedName: String, returnType: Class<*>): Method {
        val candidates = readGetters.get(owner)[returnType].orEmpty()
        val mapped = candidates.singleOrNull { it.name == mappedName }
        if (mapped != null) return mapped
        val unique = candidates.singleOrNull()
            ?: throw NoSuchMethodException("${owner.name}: 只读 getter 不匹配，候选数=${candidates.size}")
        FmLog.warnOnce(
            "host-getter:${owner.name}:$mappedName:${returnType.name}",
            "宿主只读 getter 已按唯一返回类型适配：${owner.name}.$mappedName → ${unique.name}"
        )
        return unique
    }

    // 1. 主导航与页面叠加层
    const val MAIN_SURFACE_CLASS = "androidx.compose.ui.\u09A4"
    const val NAV_CONTENT_CLASS = "androidx.compose.ui.\u0431"
    const val NAV_CONTENT_METHOD = "\u037F"
    const val APP_NAVIGATION_CLASS = "com.xuncorp.voxzen.ui.navigation.AppNavigationKt"
    const val APP_NAVIGATION_METHOD = "AppNavigation"
    const val NAV_CONTENT_SINGLETON_CLASS = "androidx.compose.ui.\u05D7"

    // 2. 路由
    const val NAVIGATOR_CLASS = "com.xuncorp.voxzen.ui.navigation.Navigator"
    const val SCREEN_ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute"
    const val MUSIC_LIBRARY_ROUTE_CLASS = "com.xuncorp.voxzen.ui.navigation.ScreenRoute\$MusicLibrary"

    // 3. 侧边栏入口与单选样式互斥
    const val SIDEBAR_CLASS = "androidx.compose.ui.\u03EB"
    const val SIDEBAR_METHOD = "\u037F"
    const val SIDEBAR_VIEW_MODEL_CLASS = "androidx.compose.ui.\u04B7"
    const val SIDEBAR_ROUTE_ITEM_CLASS = "androidx.compose.ui.\u0B61\$\u052A"
    const val SIDEBAR_ROUTE_GETTER = "\u0528"
    const val SIDEBAR_ROUTE_ITEM_METHOD = "\u037F"
    const val SIDEBAR_ITEMS_CONTENT_CLASS = "androidx.compose.ui.\u03EB\$\u052F"
    const val SIDEBAR_ITEM_LAYOUT_CLASS = "androidx.compose.ui.\u04D7"
    const val SIDEBAR_ITEM_STYLE_LOCAL_GETTER = "\u037F"
    const val SIDEBAR_ITEM_STYLE_CLASS = "androidx.compose.ui.\u062E"
    const val SIDEBAR_STYLE_BG_METHOD = "\u037F"       // (ZZ)J
    const val SIDEBAR_STYLE_TEXT_COLOR_METHOD = "\u037F" // (Z)J
    const val SIDEBAR_STYLE_TEXT_STYLE_METHOD = "\u0528" // (Z)TextStyle
    const val SIDEBAR_STYLE_INDICATOR_METHOD = "\u052A"  // ()Z

    // 4. 顶部标题栏图标入口（回退）
    const val CAPTION_BUTTONS_CLASS = "androidx.compose.ui.\u03F9"
    const val DEBUG_CAPTION_BUTTON_CLASS = "androidx.compose.ui.\u0682"
    const val DEBUG_CAPTION_BUTTON_METHOD = "\u037F"

    // 5. 宿主窗口材质与主画布叠加色
    const val APP_CONFIG_CLASS = "com.xuncorp.voxzen.util.AppConfig"
    const val MAIN_CONTENT_TINT_CLASS = "androidx.compose.ui.\u06B7"
    const val MAIN_CONTENT_TINT_METHOD = "\u037F"          // (Composer)J

    // 6. 播放队列与状态桥接
    const val PISCES_MEDIA_ITEM_CLASS = "com.xuncorp.pisces.PiscesMediaItem"
    const val PISCES_ITEM_ID_METHOD = "\u037F"
    const val PISCES_ITEM_TITLE_METHOD = "\u0528"
    const val PISCES_ITEM_ARTIST_METHOD = "\u0529"
    const val PISCES_ITEM_ALBUM_METHOD = "\u052A"
    const val PISCES_ITEM_ALBUM_ARTIST_METHOD = "\u052B"
    const val PISCES_ITEM_PATH_METHOD = "\u052C"
    const val PLAYBACK_CONTROLLER_CLASS = "com.xuncorp.voxzen.service.PlaybackController"
    const val PLAYBACK_MODE_CLASS = "androidx.compose.ui.\u10C1\$\u0529"
    const val PLAYBACK_QUEUE_STATE_MODE_METHOD = "\u037F"
    const val PLAYBACK_QUEUE_STATE_NORMAL_LIST_METHOD = "\u0528"
    const val PLAYBACK_QUEUE_STATE_NORMAL_INDEX_METHOD = "\u0529"
    const val PLAYBACK_QUEUE_STATE_SHUFFLE_LIST_METHOD = "\u052A"
    const val PLAYBACK_QUEUE_STATE_SHUFFLE_INDEX_METHOD = "\u052B"
    const val PLAYBACK_QUEUE_ITEM_WRAPPER_GETTER = "\u0528"
    const val PISCES_PLAYER_STATE_CLASS = "com.xuncorp.pisces.PiscesPlayer\$\u0782"
    const val STATE_FLOW_CLASS = "kotlinx.coroutines.flow.StateFlow"
    const val PLAYBACK_MONITOR_CLASS = "com.xuncorp.voxzen.service.PlaybackMonitor"
    const val PLAYBACK_PROGRESS_METHOD = "getProgress"
    const val PLAYBACK_IS_PLAYING_METHOD = "isPlaying"
    const val PISCES_PROGRESS_CLASS = "com.xuncorp.pisces.\u0795\$\u0528"
    const val PISCES_PROGRESS_POSITION_METHOD = "\u037F"
    const val PISCES_PROGRESS_DURATION_METHOD = "\u0528"
    const val PLAYBACK_LYRICS_TIME_METHOD = "getLyricsTime"

    // 7. 只读听歌记录查询（Room）
    const val APP_DATABASE_HOLDER_CLASS = "com.xuncorp.voxzen.data.\u0780"
    const val APP_DATABASE_HOLDER_INSTANCE = "\u037F"
    const val APP_DATABASE_GETTER = "\u037F"
    const val ROOM_DB_UTIL_CLASS = "androidx.room.util.DBUtil"
    const val ROOM_PERFORM_SUSPENDING_METHOD = "performSuspending"
    const val ROOM_DATABASE_CLASS = "androidx.room.RoomDatabase"
    const val ROOM_DATABASE_KT_CLASS = "androidx.room.RoomDatabaseKt"
    const val POOLED_CONNECTION_CLASS = "androidx.room.PooledConnection"
    const val SQLITE_CONNECTION_CLASS = "androidx.sqlite.SQLiteConnection"
    const val SQLITE_STATEMENT_CLASS = "androidx.sqlite.SQLiteStatement"
    const val COROUTINES_BUILDERS_KT_CLASS = "kotlinx.coroutines.BuildersKt"
    const val EMPTY_COROUTINE_CONTEXT_CLASS = "kotlin.coroutines.EmptyCoroutineContext"
}
