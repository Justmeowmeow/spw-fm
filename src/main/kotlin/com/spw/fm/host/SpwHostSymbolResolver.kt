package com.spw.fm.host

import com.spw.fm.engine.*
import com.spw.fm.store.*
import com.spw.fm.BuildInfo

import java.lang.classfile.Attributes
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.classfile.MethodModel
import java.lang.classfile.constantpool.StringEntry
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.FieldInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * 运行时解析后的 SPW 宿主符号快照。
 * 全部默认值来自 [SpwHostSymbols]；当 SPW 小版本更新导致混淆类名变化时，
 * 通过 JDK 25 `java.lang.classfile` 按字节码结构唯一匹配自动适配。
 */
internal data class ResolvedHostSymbols(
    val mainSurfaceClass: String,
    val navContentClass: String,
    val navContentMethod: String,
    val navContentSingletonClass: String,
    val sidebarClass: String,
    val sidebarRouteItemClass: String,
    val sidebarRouteGetter: String,
    val sidebarRouteItemMethod: String,
    val sidebarItemsContentClass: String,
    val sidebarItemLayoutClass: String,
    val sidebarItemStyleLocalGetter: String,
    val sidebarItemStyleClass: String,
    val sidebarStyleBgMethod: String,
    val sidebarStyleTextColorMethod: String,
    val sidebarStyleTextStyleMethod: String,
    val sidebarStyleIndicatorMethod: String,
    val captionButtonsClass: String,
    val debugCaptionButtonClass: String,
    val debugCaptionButtonMethod: String,
    val mainContentTintClass: String,
    val mainContentTintMethod: String,
    val playbackModeClass: String,
    val piscesProgressClass: String,
    val piscesProgressPositionMethod: String,
    val piscesProgressDurationMethod: String,
    val appDatabaseHolderClass: String,
    val appDatabaseHolderInstance: String,
    val appDatabaseGetter: String,
    val adaptedCount: Int = 0
)

/**
 * 零外部依赖的 SPW 宿主混淆符号自动解析器（不含任何混淆字面量）。
 * 原则：每组结构匹配仅接受唯一候选（size == 1）；0 或多个候选时一律回退默认值，绝不猜测。
 */
internal object SpwHostSymbolResolver {
    private const val APP_NAV_INTERNAL = "com/xuncorp/voxzen/ui/navigation/AppNavigationKt"
    private const val APP_NAV_DESC = "(Landroidx/compose/runtime/Composer;I)V"
    private const val NAV_CONTENT_DESC =
        "(Ldev/chrisbanes/haze/HazeState;Landroidx/compose/ui/Modifier;FFLandroidx/compose/runtime/Composer;II)V"
    private const val APP_CONFIG_INTERNAL = "com/xuncorp/voxzen/util/AppConfig"
    private const val APP_FEATURES_INTERNAL = "com/xuncorp/voxzen/util/AppFeatures"
    private const val CAPTION_BAR_INTERNAL = "com/moriafly/salt/ui/window/CaptionBarKt"
    private const val SCREEN_ROUTE_DESC = "Lcom/xuncorp/voxzen/ui/navigation/ScreenRoute;"
    private const val APP_DB_DESC = "Lcom/xuncorp/voxzen/data/AppDatabase;"
    private const val LOCAL_DESC = "Landroidx/compose/runtime/ProvidableCompositionLocal;"
    private const val COMPOSER_LONG_DESC = "(Landroidx/compose/runtime/Composer;)J"
    private const val TINT_DRAW_DESC = "(FFZLandroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;II)V"
    private const val TEXT_STYLE_DESC = "Landroidx/compose/ui/text/TextStyle;"
    private const val PLAYBACK_CONTROLLER_INTERNAL = "com/xuncorp/voxzen/service/PlaybackController"
    private const val PLAYBACK_MONITOR_INTERNAL = "com/xuncorp/voxzen/service/PlaybackMonitor"
    private const val SIDEBAR_STYLE_MISSING_MARKER = "SidebarItemStyle is not provided"
    private const val ACC_STATIC = 0x0008
    private const val ACC_SYNTHETIC = 0x1000
    private const val ACC_BRIDGE = 0x0040

    fun fromDefaults(): ResolvedHostSymbols = ResolvedHostSymbols(
        mainSurfaceClass = SpwHostSymbols.MAIN_SURFACE_CLASS,
        navContentClass = SpwHostSymbols.NAV_CONTENT_CLASS,
        navContentMethod = SpwHostSymbols.NAV_CONTENT_METHOD,
        navContentSingletonClass = SpwHostSymbols.NAV_CONTENT_SINGLETON_CLASS,
        sidebarClass = SpwHostSymbols.SIDEBAR_CLASS,
        sidebarRouteItemClass = SpwHostSymbols.SIDEBAR_ROUTE_ITEM_CLASS,
        sidebarRouteGetter = SpwHostSymbols.SIDEBAR_ROUTE_GETTER,
        sidebarRouteItemMethod = SpwHostSymbols.SIDEBAR_ROUTE_ITEM_METHOD,
        sidebarItemsContentClass = SpwHostSymbols.SIDEBAR_ITEMS_CONTENT_CLASS,
        sidebarItemLayoutClass = SpwHostSymbols.SIDEBAR_ITEM_LAYOUT_CLASS,
        sidebarItemStyleLocalGetter = SpwHostSymbols.SIDEBAR_ITEM_STYLE_LOCAL_GETTER,
        sidebarItemStyleClass = SpwHostSymbols.SIDEBAR_ITEM_STYLE_CLASS,
        sidebarStyleBgMethod = SpwHostSymbols.SIDEBAR_STYLE_BG_METHOD,
        sidebarStyleTextColorMethod = SpwHostSymbols.SIDEBAR_STYLE_TEXT_COLOR_METHOD,
        sidebarStyleTextStyleMethod = SpwHostSymbols.SIDEBAR_STYLE_TEXT_STYLE_METHOD,
        sidebarStyleIndicatorMethod = SpwHostSymbols.SIDEBAR_STYLE_INDICATOR_METHOD,
        captionButtonsClass = SpwHostSymbols.CAPTION_BUTTONS_CLASS,
        debugCaptionButtonClass = SpwHostSymbols.DEBUG_CAPTION_BUTTON_CLASS,
        debugCaptionButtonMethod = SpwHostSymbols.DEBUG_CAPTION_BUTTON_METHOD,
        mainContentTintClass = SpwHostSymbols.MAIN_CONTENT_TINT_CLASS,
        mainContentTintMethod = SpwHostSymbols.MAIN_CONTENT_TINT_METHOD,
        playbackModeClass = SpwHostSymbols.PLAYBACK_MODE_CLASS,
        piscesProgressClass = SpwHostSymbols.PISCES_PROGRESS_CLASS,
        piscesProgressPositionMethod = SpwHostSymbols.PISCES_PROGRESS_POSITION_METHOD,
        piscesProgressDurationMethod = SpwHostSymbols.PISCES_PROGRESS_DURATION_METHOD,
        appDatabaseHolderClass = SpwHostSymbols.APP_DATABASE_HOLDER_CLASS,
        appDatabaseHolderInstance = SpwHostSymbols.APP_DATABASE_HOLDER_INSTANCE,
        appDatabaseGetter = SpwHostSymbols.APP_DATABASE_GETTER
    )

    fun resolveLive(loader: ClassLoader): ResolvedHostSymbols {
        val defaults = fromDefaults()
        if (isStaticMappingValid(loader, defaults)) {
            return defaults
        }
        val archive = locateHostArchive(loader)
        if (archive == null) {
            FmLog.warn("宿主符号校验未通过，且未能定位宿主归档以自动适配")
            return defaults
        }
        val resolved = try {
            resolveFromArchive(archive, defaults)
        } catch (error: Exception) {
            FmLog.warn("宿主符号自动适配异常，保持静态映射", error)
            return defaults
        }
        if (resolved.adaptedCount > 0) {
            FmLog.info("宿主符号已自动适配 ${resolved.adaptedCount} 项")
        } else {
            FmLog.warn("宿主符号自动适配未找到可更新项，保持静态映射")
        }
        return resolved
    }

    fun isStaticMappingValid(loader: ClassLoader, sym: ResolvedHostSymbols = fromDefaults()): Boolean = try {
        fun load(name: String): Class<*> = Class.forName(name, false, loader)
        load(sym.navContentSingletonClass)
        load(sym.navContentClass)
        load(sym.mainSurfaceClass)
        load(sym.mainContentTintClass).getMethod(
            sym.mainContentTintMethod,
            load("androidx.compose.runtime.Composer")
        )
        val routeCls = load(sym.sidebarRouteItemClass)
        routeCls.getMethod(sym.sidebarRouteGetter)
        load(sym.sidebarClass).getMethod(
            sym.sidebarRouteItemMethod,
            routeCls,
            load("androidx.compose.runtime.Composer"),
            Int::class.javaPrimitiveType
        )
        load(sym.sidebarItemsContentClass)
        load(sym.sidebarItemLayoutClass).getMethod(sym.sidebarItemStyleLocalGetter)
        val styleCls = load(sym.sidebarItemStyleClass)
        styleCls.getMethod(sym.sidebarStyleBgMethod, Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType)
        styleCls.getMethod(sym.sidebarStyleTextColorMethod, Boolean::class.javaPrimitiveType)
        styleCls.getMethod(sym.sidebarStyleTextStyleMethod, Boolean::class.javaPrimitiveType)
        styleCls.getMethod(sym.sidebarStyleIndicatorMethod)
        load(sym.captionButtonsClass)
        load(sym.debugCaptionButtonClass).getMethod(
            sym.debugCaptionButtonMethod,
            load("androidx.compose.runtime.Composer"),
            Int::class.javaPrimitiveType
        )
        load(sym.playbackModeClass)
        val progCls = load(sym.piscesProgressClass)
        progCls.getMethod(sym.piscesProgressPositionMethod)
        progCls.getMethod(sym.piscesProgressDurationMethod)
        val dbHolder = load(sym.appDatabaseHolderClass)
        dbHolder.getField(sym.appDatabaseHolderInstance)
        dbHolder.getMethod(sym.appDatabaseGetter)
        true
    } catch (_: ReflectiveOperationException) {
        false
    } catch (_: LinkageError) {
        false
    }

    fun resolveFromArchive(
        archivePath: Path,
        defaults: ResolvedHostSymbols = fromDefaults()
    ): ResolvedHostSymbols {
        if (!Files.isRegularFile(archivePath)) return defaults
        val cf = ClassFile.of()
        var current = defaults

        ZipFile(archivePath.toFile()).use { zip ->
            val composeUiClasses = ArrayList<ClassModel>()
            val voxzenDataClasses = ArrayList<ClassModel>()
            val byName = HashMap<String, ClassModel>()

            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (!name.endsWith(".class")) continue
                val isComposeUiTop = name.startsWith("androidx/compose/ui/") &&
                    name.indexOf('/', "androidx/compose/ui/".length) == -1 &&
                    isObfuscatedSimpleName(name.removePrefix("androidx/compose/ui/").removeSuffix(".class"))
                val isVoxzenDataTop = name.startsWith("com/xuncorp/voxzen/data/") &&
                    name.indexOf('/', "com/xuncorp/voxzen/data/".length) == -1 &&
                    isObfuscatedSimpleName(name.removePrefix("com/xuncorp/voxzen/data/").removeSuffix(".class"))
                val isServiceAnchor = name == "$PLAYBACK_CONTROLLER_INTERNAL.class" ||
                    name == "$PLAYBACK_MONITOR_INTERNAL.class"
                if (!isComposeUiTop && !isVoxzenDataTop && !isServiceAnchor) continue

                val bytes = zip.getInputStream(entry).use { it.readAllBytes() }
                val cm = cf.parse(bytes)
                val internal = cm.thisClass().asInternalName()
                byName[internal] = cm
                when {
                    isComposeUiTop -> composeUiClasses.add(cm)
                    isVoxzenDataTop -> voxzenDataClasses.add(cm)
                }
            }

            // 1. NavContent singleton invoking AppNavigation(Composer, Int)
            val navSingleton = composeUiClasses.singleOrNull { cm ->
                cm.methods().any { m -> hasInvoke(m, APP_NAV_INTERNAL, "AppNavigation", APP_NAV_DESC) }
            }
            if (navSingleton != null) {
                current = current.copy(navContentSingletonClass = toBinary(navSingleton))
            }

            // 2. NavContent class & method
            val navContentMatches = composeUiClasses.flatMap { cm ->
                cm.methods()
                    .filter { m -> isStaticNonSynthetic(m) && m.methodType().stringValue() == NAV_CONTENT_DESC }
                    .map { m -> cm to m.methodName().stringValue() }
            }
            val resolvedNavContent = navContentMatches.singleOrNull()
            if (resolvedNavContent != null) {
                current = current.copy(
                    navContentClass = toBinary(resolvedNavContent.first),
                    navContentMethod = resolvedNavContent.second
                )
            }

            // 3. MainSurface invoking NavContent & AppConfig.getSpwWindowStyle
            val navInternal = current.navContentClass.replace('.', '/')
            val mainSurface = composeUiClasses.singleOrNull { cm ->
                cm.methods().any { m ->
                    hasInvoke(m, navInternal, current.navContentMethod, NAV_CONTENT_DESC) &&
                        hasInvoke(m, APP_CONFIG_INTERNAL, "getSpwWindowStyle", null)
                }
            }
            if (mainSurface != null) {
                current = current.copy(mainSurfaceClass = toBinary(mainSurface))
            }

            // 4. MainContentTint class & method
            val tintMatches = composeUiClasses.flatMap { cm ->
                val hasDrawHost = cm.methods().any { m ->
                    isStaticNonSynthetic(m) &&
                        m.methodType().stringValue() == TINT_DRAW_DESC &&
                        hasInvoke(m, "androidx/compose/ui/draw/DrawModifierKt", "drawBehind", null)
                }
                if (!hasDrawHost) emptyList()
                else cm.methods()
                    .filter { m -> isStaticNonSynthetic(m) && m.methodType().stringValue() == COMPOSER_LONG_DESC }
                    .map { m -> cm to m.methodName().stringValue() }
            }
            val resolvedTint = tintMatches.singleOrNull()
            if (resolvedTint != null) {
                current = current.copy(
                    mainContentTintClass = toBinary(resolvedTint.first),
                    mainContentTintMethod = resolvedTint.second
                )
            }

            // 5. SidebarItemLayout & SidebarItemStyle
            val layoutCls = composeUiClasses.singleOrNull { cm ->
                cm.methods().any { m -> hasStringConstant(m, SIDEBAR_STYLE_MISSING_MARKER) }
            }
            if (layoutCls != null) {
                val localGetter = layoutCls.methods()
                    .filter { m -> isStaticNonSynthetic(m) && m.methodType().stringValue() == "()$LOCAL_DESC" }
                    .singleOrNull()
                current = current.copy(sidebarItemLayoutClass = toBinary(layoutCls))
                if (localGetter != null) {
                    current = current.copy(sidebarItemStyleLocalGetter = localGetter.methodName().stringValue())
                }
                val styleCandidates = layoutCls.methods()
                    .filter { m ->
                        isStaticNonSynthetic(m) &&
                            m.methodTypeSymbol().parameterCount() == 1 &&
                            m.methodTypeSymbol().parameterType(0).descriptorString() == "Landroidx/compose/runtime/Composer;"
                    }
                    .mapNotNull { m ->
                        val ret = m.methodTypeSymbol().returnType().descriptorString()
                        if (ret.startsWith("Landroidx/compose/ui/") && ret.endsWith(";")) {
                            byName[ret.removePrefix("L").removeSuffix(";")]
                        } else null
                    }
                    .distinctBy { it.thisClass().asInternalName() }
                val styleCls = styleCandidates.singleOrNull()
                if (styleCls != null) {
                    current = current.copy(sidebarItemStyleClass = toBinary(styleCls))
                    val methods = styleCls.methods().filter { isInstanceNonSynthetic(it) }
                    methods.singleOrNull { it.methodType().stringValue() == "(ZZ)J" }?.let {
                        current = current.copy(sidebarStyleBgMethod = it.methodName().stringValue())
                    }
                    methods.singleOrNull { it.methodType().stringValue() == "(Z)J" }?.let {
                        current = current.copy(sidebarStyleTextColorMethod = it.methodName().stringValue())
                    }
                    methods.singleOrNull { it.methodType().stringValue() == "(Z)$TEXT_STYLE_DESC" }?.let {
                        current = current.copy(sidebarStyleTextStyleMethod = it.methodName().stringValue())
                    }
                    methods.singleOrNull { it.methodType().stringValue() == "()Z" }?.let {
                        current = current.copy(sidebarStyleIndicatorMethod = it.methodName().stringValue())
                    }
                }
            }

            // 6. SidebarRouteItem, Sidebar & SidebarItemsContent
            val routeItemCls = composeUiClasses.singleOrNull { cm ->
                val internal = cm.thisClass().asInternalName()
                if (!internal.contains('$')) return@singleOrNull false
                val hasRouteField = cm.fields().any { it.fieldType().stringValue() == SCREEN_ROUTE_DESC }
                val hasStringField = cm.fields().any { it.fieldType().stringValue() == "Ljava/lang/String;" }
                val getterCount = cm.methods().count {
                    isInstanceNonSynthetic(it) && it.methodType().stringValue() == "()$SCREEN_ROUTE_DESC"
                }
                hasRouteField && hasStringField && getterCount == 1
            }
            if (routeItemCls != null) {
                current = current.copy(sidebarRouteItemClass = toBinary(routeItemCls))
                val routeGetter = routeItemCls.methods().single {
                    isInstanceNonSynthetic(it) && it.methodType().stringValue() == "()$SCREEN_ROUTE_DESC"
                }
                current = current.copy(sidebarRouteGetter = routeGetter.methodName().stringValue())

                val routeDesc = "L${routeItemCls.thisClass().asInternalName()};"
                val sidebarMethodDesc = "(${routeDesc}Landroidx/compose/runtime/Composer;I)V"
                val sidebarMatches = composeUiClasses.filter { cm ->
                    cm.methods().any { m ->
                        (m.flags().flagsMask() and ACC_STATIC) != 0 &&
                            m.methodType().stringValue() == sidebarMethodDesc &&
                            hasInvoke(m, APP_NAV_INTERNAL, "getLocalNavigator", null)
                    }
                }
                val sidebarCls = sidebarMatches.singleOrNull()
                if (sidebarCls != null) {
                    val sidebarInternal = sidebarCls.thisClass().asInternalName()
                    current = current.copy(sidebarClass = toBinary(sidebarCls))
                    val itemsContent = composeUiClasses.singleOrNull { cm ->
                        cm.thisClass().asInternalName().startsWith("$sidebarInternal$") &&
                            cm.methods().any { m ->
                                hasInvoke(m, APP_FEATURES_INTERNAL, "getSidebarSoundEffectsEnabled", null)
                            }
                    }
                    if (itemsContent != null) {
                        current = current.copy(sidebarItemsContentClass = toBinary(itemsContent))
                        val calledNames = LinkedHashSet<String>()
                        for (m in itemsContent.methods()) {
                            m.code().ifPresent { code ->
                                for (el in code.elementList()) {
                                    if (el is InvokeInstruction &&
                                        el.owner().asInternalName() == sidebarInternal &&
                                        el.type().stringValue() == sidebarMethodDesc
                                    ) {
                                        calledNames.add(el.name().stringValue())
                                    }
                                }
                            }
                        }
                        calledNames.singleOrNull()?.let {
                            current = current.copy(sidebarRouteItemMethod = it)
                        }
                    }
                }
            }

            // 7. CaptionButtons & DebugCaptionButton
            val captionByTrace = composeUiClasses.singleOrNull { cm ->
                cm.methods().any { m -> hasStringPrefix(m, "com.xuncorp.voxzen.ui.main.titlebar.CaptionButtons ") }
            }
            val captionButtons = captionByTrace ?: composeUiClasses
                .filter { cm -> cm.methods().any { m -> hasInvoke(m, CAPTION_BAR_INTERNAL, "CaptionBarHitTest", null) } }
                .singleOrNull { cm ->
                    val targets = LinkedHashSet<Pair<String, String>>()
                    for (m in cm.methods()) {
                        if (m.methodType().stringValue() != APP_NAV_DESC) continue
                        m.code().ifPresent { code ->
                            for (el in code.elementList()) {
                                if (el is InvokeInstruction &&
                                    el.type().stringValue() == APP_NAV_DESC &&
                                    el.owner().asInternalName().startsWith("androidx/compose/ui/")
                                ) {
                                    targets.add(el.owner().asInternalName() to el.name().stringValue())
                                }
                            }
                        }
                    }
                    targets.size >= 2
                }
            if (captionButtons != null) {
                current = current.copy(captionButtonsClass = toBinary(captionButtons))
                val calledTargets = LinkedHashSet<Pair<String, String>>()
                for (m in captionButtons.methods()) {
                    if (m.methodType().stringValue() != APP_NAV_DESC) continue
                    m.code().ifPresent { code ->
                        for (el in code.elementList()) {
                            if (el is InvokeInstruction && el.type().stringValue() == APP_NAV_DESC) {
                                val owner = el.owner().asInternalName()
                                if (owner.startsWith("androidx/compose/ui/")) {
                                    calledTargets.add(owner to el.name().stringValue())
                                }
                            }
                        }
                    }
                }
                val debugByTrace = calledTargets.mapNotNull { (owner, methodName) ->
                    val target = byName[owner] ?: return@mapNotNull null
                    val targetMethod = target.methods().firstOrNull {
                        it.methodName().stringValue() == methodName && it.methodType().stringValue() == APP_NAV_DESC
                    } ?: return@mapNotNull null
                    if (hasStringPrefix(targetMethod, "com.xuncorp.voxzen.ui.main.titlebar.DebugCaptionButton")) {
                        target to methodName
                    } else null
                }.singleOrNull()
                val debugMatch = debugByTrace ?: calledTargets.mapNotNull { (owner, methodName) ->
                    val target = byName[owner] ?: return@mapNotNull null
                    val nonInit = target.methods().filter { !it.methodName().stringValue().startsWith("<") }
                    val targetMethod = target.methods().firstOrNull {
                        it.methodName().stringValue() == methodName && it.methodType().stringValue() == APP_NAV_DESC
                    } ?: return@mapNotNull null
                    if (nonInit.size == 2 && hasObfuscatedUiBoolGetterInvoke(targetMethod)) {
                        target to methodName
                    } else null
                }.singleOrNull()
                if (debugMatch != null) {
                    current = current.copy(
                        debugCaptionButtonClass = toBinary(debugMatch.first),
                        debugCaptionButtonMethod = debugMatch.second
                    )
                }
            }

            // 8. PlaybackQueueState -> PlaybackMode enum
            val controllerCls = byName[PLAYBACK_CONTROLLER_INTERNAL]
            val queueStateInternal = controllerCls?.let { extractStateFlowGenericOwner(it, "getPlaybackQueueState") }
            val queueStateCls = queueStateInternal?.let { loadClassFromZip(zip, cf, it) }
            if (queueStateCls != null) {
                val enumGetters = queueStateCls.methods().filter { m ->
                    isInstanceNonSynthetic(m) &&
                        m.methodTypeSymbol().parameterCount() == 0 &&
                        m.methodTypeSymbol().returnType().descriptorString().startsWith("Landroidx/compose/ui/")
                }.mapNotNull { m ->
                    val retInternal = m.methodTypeSymbol().returnType().descriptorString()
                        .removePrefix("L").removeSuffix(";")
                    val retCls = byName[retInternal] ?: loadClassFromZip(zip, cf, retInternal)
                    if (retCls?.superclass()?.map { it.asInternalName() }?.orElse("") == "java/lang/Enum") {
                        retCls
                    } else null
                }.distinctBy { it.thisClass().asInternalName() }
                enumGetters.singleOrNull()?.let {
                    current = current.copy(playbackModeClass = toBinary(it))
                }
            }

            // 9. PlaybackMonitor.getProgress -> PiscesProgress class & ()J getters
            val monitorCls = byName[PLAYBACK_MONITOR_INTERNAL]
            val progressInternal = monitorCls?.let { extractStateFlowGenericOwner(it, "getProgress") }
            val progressCls = progressInternal?.let { loadClassFromZip(zip, cf, it) }
            if (progressCls != null) {
                current = current.copy(piscesProgressClass = toBinary(progressCls))
                val longFields = progressCls.fields()
                    .filter { (it.flags().flagsMask() and ACC_STATIC) == 0 && it.fieldType().stringValue() == "J" }
                    .map { it.fieldName().stringValue() }
                if (longFields.size == 2) {
                    val posMethod = progressCls.methods().singleOrNull { m ->
                        isInstanceNonSynthetic(m) &&
                            m.methodType().stringValue() == "()J" &&
                            readsSingleField(m, longFields[0])
                    }
                    val durMethod = progressCls.methods().singleOrNull { m ->
                        isInstanceNonSynthetic(m) &&
                            m.methodType().stringValue() == "()J" &&
                            readsSingleField(m, longFields[1])
                    }
                    if (posMethod != null && durMethod != null) {
                        current = current.copy(
                            piscesProgressPositionMethod = posMethod.methodName().stringValue(),
                            piscesProgressDurationMethod = durMethod.methodName().stringValue()
                        )
                    }
                }
            }

            // 10. AppDatabase holder
            val dbHolder = voxzenDataClasses.singleOrNull { cm ->
                val selfDesc = "L${cm.thisClass().asInternalName()};"
                val hasSelfStatic = cm.fields().any {
                    (it.flags().flagsMask() and ACC_STATIC) != 0 && it.fieldType().stringValue() == selfDesc
                }
                val hasDbGetter = cm.methods().any {
                    isStaticNonSynthetic(it) && it.methodType().stringValue() == "()$APP_DB_DESC"
                }
                hasSelfStatic && hasDbGetter
            }
            if (dbHolder != null) {
                val selfDesc = "L${dbHolder.thisClass().asInternalName()};"
                val instField = dbHolder.fields().singleOrNull {
                    (it.flags().flagsMask() and ACC_STATIC) != 0 && it.fieldType().stringValue() == selfDesc
                }
                val dbGetter = dbHolder.methods().singleOrNull {
                    isStaticNonSynthetic(it) &&
                        (it.flags().flagsMask() and 0x0001) != 0 &&
                        it.methodType().stringValue() == "()$APP_DB_DESC"
                }
                if (instField != null && dbGetter != null) {
                    current = current.copy(
                        appDatabaseHolderClass = toBinary(dbHolder),
                        appDatabaseHolderInstance = instField.fieldName().stringValue(),
                        appDatabaseGetter = dbGetter.methodName().stringValue()
                    )
                }
            }
        }

        val adapted = countDiff(defaults, current)
        return current.copy(adaptedCount = adapted)
    }

    private fun locateHostArchive(loader: ClassLoader): Path? {
        for (className in listOf(SpwHostSymbols.APP_NAVIGATION_CLASS, SpwHostSymbols.PLAYBACK_CONTROLLER_CLASS)) {
            val path = try {
                val cls = Class.forName(className, false, loader)
                val uri = cls.protectionDomain?.codeSource?.location?.toURI()
                if (uri != null) Path.of(uri) else null
            } catch (_: Exception) {
                null
            }
            if (path != null && Files.isRegularFile(path)) return path
        }
        return null
    }

    private fun loadClassFromZip(zip: ZipFile, cf: ClassFile, internalName: String): ClassModel? {
        val entry = zip.getEntry("$internalName.class") ?: return null
        val bytes = zip.getInputStream(entry).use { it.readAllBytes() }
        return cf.parse(bytes)
    }

    private fun extractStateFlowGenericOwner(cm: ClassModel, methodName: String): String? {
        val method = cm.methods().firstOrNull { it.methodName().stringValue() == methodName } ?: return null
        val sig = method.findAttribute(Attributes.signature()).orElse(null)?.signature()?.stringValue() ?: return null
        val marker = "StateFlow<L"
        val start = sig.indexOf(marker)
        if (start < 0) return null
        val bodyStart = start + marker.length
        val lt = sig.indexOf('<', bodyStart)
        val semi = sig.indexOf(';', bodyStart)
        val end = when {
            lt in 0 until semi -> lt
            semi >= 0 -> semi
            else -> return null
        }
        return sig.substring(bodyStart, end).takeIf { it.isNotBlank() }
    }

    private fun isObfuscatedSimpleName(simple: String): Boolean = simple.any { it.code > 127 }

    private fun isStaticNonSynthetic(m: MethodModel): Boolean {
        val flags = m.flags().flagsMask()
        return (flags and ACC_STATIC) != 0 && (flags and ACC_SYNTHETIC) == 0 && (flags and ACC_BRIDGE) == 0 &&
            !m.methodName().stringValue().startsWith("<")
    }

    private fun isInstanceNonSynthetic(m: MethodModel): Boolean {
        val flags = m.flags().flagsMask()
        return (flags and ACC_STATIC) == 0 && (flags and ACC_SYNTHETIC) == 0 && (flags and ACC_BRIDGE) == 0 &&
            !m.methodName().stringValue().startsWith("<")
    }

    private fun hasInvoke(m: MethodModel, ownerInternal: String, name: String, desc: String?): Boolean {
        val code = m.code().orElse(null) ?: return false
        for (el in code.elementList()) {
            if (el is InvokeInstruction &&
                el.owner().asInternalName() == ownerInternal &&
                el.name().stringValue() == name &&
                (desc == null || el.type().stringValue() == desc)
            ) {
                return true
            }
        }
        return false
    }

    private fun hasObfuscatedUiBoolGetterInvoke(m: MethodModel): Boolean {
        val code = m.code().orElse(null) ?: return false
        for (el in code.elementList()) {
            if (el is InvokeInstruction &&
                el.owner().asInternalName().startsWith("androidx/compose/ui/") &&
                el.type().stringValue() == "()Z"
            ) {
                return true
            }
        }
        return false
    }

    private fun hasStringPrefix(m: MethodModel, prefix: String): Boolean {
        val code = m.code().orElse(null) ?: return false
        for (el in code.elementList()) {
            if (el is ConstantInstruction.LoadConstantInstruction) {
                val entry = el.constantEntry()
                if (entry is StringEntry && entry.stringValue().startsWith(prefix)) {
                    return true
                }
            }
        }
        return false
    }

    private fun hasStringConstant(m: MethodModel, value: String): Boolean {
        val code = m.code().orElse(null) ?: return false
        for (el in code.elementList()) {
            if (el is ConstantInstruction.LoadConstantInstruction) {
                val entry = el.constantEntry()
                if (entry is StringEntry && entry.stringValue() == value) {
                    return true
                }
            }
        }
        return false
    }

    private fun readsSingleField(m: MethodModel, fieldName: String): Boolean {
        val code = m.code().orElse(null) ?: return false
        var matched = false
        for (el in code.elementList()) {
            if (el is FieldInstruction) {
                if (el.name().stringValue() != fieldName) return false
                matched = true
            }
        }
        return matched
    }

    private fun toBinary(cm: ClassModel): String = cm.thisClass().asInternalName().replace('/', '.')

    private fun countDiff(a: ResolvedHostSymbols, b: ResolvedHostSymbols): Int {
        var count = 0
        if (a.mainSurfaceClass != b.mainSurfaceClass) count++
        if (a.navContentClass != b.navContentClass) count++
        if (a.navContentMethod != b.navContentMethod) count++
        if (a.navContentSingletonClass != b.navContentSingletonClass) count++
        if (a.sidebarClass != b.sidebarClass) count++
        if (a.sidebarRouteItemClass != b.sidebarRouteItemClass) count++
        if (a.sidebarRouteGetter != b.sidebarRouteGetter) count++
        if (a.sidebarRouteItemMethod != b.sidebarRouteItemMethod) count++
        if (a.sidebarItemsContentClass != b.sidebarItemsContentClass) count++
        if (a.sidebarItemLayoutClass != b.sidebarItemLayoutClass) count++
        if (a.sidebarItemStyleLocalGetter != b.sidebarItemStyleLocalGetter) count++
        if (a.sidebarItemStyleClass != b.sidebarItemStyleClass) count++
        if (a.sidebarStyleBgMethod != b.sidebarStyleBgMethod) count++
        if (a.sidebarStyleTextColorMethod != b.sidebarStyleTextColorMethod) count++
        if (a.sidebarStyleTextStyleMethod != b.sidebarStyleTextStyleMethod) count++
        if (a.sidebarStyleIndicatorMethod != b.sidebarStyleIndicatorMethod) count++
        if (a.captionButtonsClass != b.captionButtonsClass) count++
        if (a.debugCaptionButtonClass != b.debugCaptionButtonClass) count++
        if (a.debugCaptionButtonMethod != b.debugCaptionButtonMethod) count++
        if (a.mainContentTintClass != b.mainContentTintClass) count++
        if (a.mainContentTintMethod != b.mainContentTintMethod) count++
        if (a.playbackModeClass != b.playbackModeClass) count++
        if (a.piscesProgressClass != b.piscesProgressClass) count++
        if (a.piscesProgressPositionMethod != b.piscesProgressPositionMethod) count++
        if (a.piscesProgressDurationMethod != b.piscesProgressDurationMethod) count++
        if (a.appDatabaseHolderClass != b.appDatabaseHolderClass) count++
        if (a.appDatabaseHolderInstance != b.appDatabaseHolderInstance) count++
        if (a.appDatabaseGetter != b.appDatabaseGetter) count++
        return count
    }
}
