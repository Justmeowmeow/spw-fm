import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeElement;
import java.lang.classfile.MethodModel;
import java.lang.classfile.Signature;
import java.lang.classfile.constantpool.StringEntry;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 校验 Salt FM 直接 Compose / SaltUI / Workshop API / Skia ABI、精简 JRE 约束及 SpwHostSymbols 契约。
 * 用法：
 *   完整宿主模式：java scripts/VerifyComposeAbi.java <spmod路径> <SPW宿主归档路径>
 *   离线 CI 模式：java scripts/VerifyComposeAbi.java --offline-list <spmod路径> <classpath清单文件>
 */
public class VerifyComposeAbi {
    public static void main(String[] args) throws Exception {
        boolean offlineMode = args.length >= 3 && "--offline-list".equals(args[0]);
        if (!offlineMode && args.length < 2) {
            System.err.println("Usage: java scripts/VerifyComposeAbi.java <spmod-path> <spw-host-archive-path>");
            System.err.println("   or: java scripts/VerifyComposeAbi.java --offline-list <spmod-path> <classpath-file>");
            System.exit(2);
        }

        Path spmod = Path.of(offlineMode ? args[1] : args[0]);
        Map<String, Set<String>> spwMethods = new HashMap<>();
        if (offlineMode) {
            Path cpListFile = Path.of(args[2]);
            int indexedJars = 0;
            for (String line : Files.readAllLines(cpListFile)) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;
                Path jar = Path.of(trimmed);
                if (!Files.isRegularFile(jar)) continue;
                indexedJars++;
                indexArchive(jar, spwMethods);
            }
            System.out.println("MODE: OFFLINE_CI");
            System.out.println("INDEXED COMPILE_ONLY JARS: " + indexedJars);
        } else {
            Path spwHostArchive = Path.of(args[1]);
            indexArchive(spwHostArchive, spwMethods);
        }

        if (spwMethods.isEmpty()) {
            System.err.println("ERROR: No androidx/compose classes found in indexed archives");
            System.exit(2);
        }

        int missing = 0;
        int forbidden = 0;

        try (ZipFile zf = new ZipFile(spmod.toFile())) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class") || !name.startsWith("classes/com/spw/fm/")) continue;
                ClassModel cm = ClassFile.of().parse(zf.getInputStream(entry).readAllBytes());
                String caller = cm.thisClass().asInternalName();

                for (MethodModel mm : cm.methods()) {
                    if (mm.code().isEmpty()) continue;
                    for (CodeElement ce : mm.code().get()) {
                        if (!(ce instanceof InvokeInstruction ii)) continue;
                        String owner = ii.owner().asInternalName();

                        if (owner.startsWith("com/sun/net/httpserver/")) {
                            System.out.println("FORBIDDEN JRE API (not in SPW jlink): " + owner + " (called from " + caller + ")");
                            forbidden++;
                            continue;
                        }
                        if (owner.equals("androidx/compose/ui/graphics/Path_nonAndroidKt")) {
                            System.out.println("FORBIDDEN COMPOSE ABI (use newComposePath()): " + owner + " (called from " + caller + ")");
                            forbidden++;
                            continue;
                        }
                        if (owner.startsWith("androidx/compose/foundation/lazy/")) {
                            System.out.println("FORBIDDEN COMPOSE LAZY (use SaltUI LazyColumn): " + owner + " (called from " + caller + ")");
                            forbidden++;
                            continue;
                        }

                        if (!isCheckedOwner(owner)) continue;
                        String sig = ii.name().stringValue() + ii.type().stringValue();
                        Set<String> hostSet = spwMethods.get(owner);
                        if (hostSet == null) {
                            System.out.println("MISSING CLASS: " + owner + " (called from " + caller + ")");
                            missing++;
                        } else if (!hostSet.contains(sig)) {
                            if (!sig.startsWith("toString(") && !sig.startsWith("equals(") && !sig.startsWith("hashCode(")) {
                                System.out.println("MISSING METHOD: " + owner + "." + sig + " (called from " + caller + ")");
                                missing++;
                            }
                        }
                    }
                }
            }
        }

        if (offlineMode) {
            System.out.println("INDEXED COMPILE_ONLY CLASSES: " + spwMethods.size());
            System.out.println("TOTAL FORBIDDEN CALLS: " + forbidden);
            System.out.println("TOTAL MISSING: " + missing);
            try (ZipFile plugin = new ZipFile(spmod.toFile())) {
                var symbols = readSymbols(plugin);
                long classKeys = symbols.keySet().stream().filter(k -> k.endsWith("_CLASS")).count();
                if (classKeys == 0 || symbols.entrySet().stream().anyMatch(e -> e.getKey().endsWith("_CLASS") && e.getValue().isBlank())) {
                    System.out.println("INVALID SpwHostSymbols: missing or blank _CLASS constants");
                    System.exit(1);
                }
                System.out.println("OFFLINE SYMBOL TABLE ENTRIES: " + symbols.size() + " (_CLASS=" + classKeys + ")");
            }
            if (missing > 0 || forbidden > 0) {
                System.exit(1);
            }
            return;
        }

        System.out.println("INDEXED HOST COMPOSE/API/SKIA CLASSES: " + spwMethods.size());
        System.out.println("TOTAL FORBIDDEN JRE CALLS: " + forbidden);
        System.out.println("TOTAL MISSING: " + missing);

        int hostFailures;
        Path spwHostArchive = Path.of(args[1]);
        try (ZipFile plugin = new ZipFile(spmod.toFile()); ZipFile host = new ZipFile(spwHostArchive.toFile())) {
            var symbols = readSymbols(plugin);
            hostFailures = new HostChecks(host, symbols).verify();
        }

        if (missing > 0 || forbidden > 0 || hostFailures > 0) {
            System.exit(1);
        }
    }

    private static void indexArchive(Path archive, Map<String, Set<String>> methodIndex) throws IOException {
        try (ZipFile zf = new ZipFile(archive.toFile())) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!name.endsWith(".class") || !isCheckedOwner(name)) continue;
                ClassModel cm = ClassFile.of().parse(zf.getInputStream(entry).readAllBytes());
                String owner = cm.thisClass().asInternalName();
                Set<String> methods = methodIndex.computeIfAbsent(owner, k -> new HashSet<>());
                for (MethodModel mm : cm.methods()) {
                    methods.add(mm.methodName().stringValue() + mm.methodType().stringValue());
                }
            }
        }
    }

    private static Map<String, String> readSymbols(ZipFile plugin) throws IOException {
        var entry = plugin.getEntry("classes/com/spw/fm/host/SpwHostSymbols.class");
        if (entry == null) {
            entry = plugin.getEntry("classes/com/spw/fm/SpwHostSymbols.class");
        }
        if (entry == null) throw new IllegalArgumentException("Plugin is missing SpwHostSymbols.class");
        var symbols = new HashMap<String, String>();
        var model = ClassFile.of().parse(plugin.getInputStream(entry).readAllBytes());
        for (var field : model.fields()) {
            var value = field.findAttribute(Attributes.constantValue());
            if (value.isPresent() && value.get().constant() instanceof StringEntry s) {
                symbols.put(field.fieldName().stringValue(), s.stringValue());
            }
        }
        return symbols;
    }

    static boolean isCheckedOwner(String owner) {
        return owner.startsWith("androidx/compose/") || owner.startsWith("com/xuncorp/spw/workshop/api/")
            || owner.startsWith("org/jetbrains/skia/") || owner.startsWith("com/moriafly/salt/");
    }

    static final class HostChecks {
        private final ZipFile host;
        private final Map<String, String> symbols;
        private final Map<String, ClassModel> classes = new HashMap<>();
        private final Set<String> checked = new HashSet<>();
        private final Map<String, int[]> counts = new LinkedHashMap<>();
        private String group = "classes";
        int failures;

        HostChecks(ZipFile host, Map<String, String> symbols) {
            this.host = host;
            this.symbols = symbols;
        }

        String symbol(String key) {
            checked.add(key);
            String value = symbols.get(key);
            if (value == null) throw new IllegalArgumentException("Missing symbol contract key: " + key);
            return value;
        }

        String owner(String key) { return symbol(key).replace('.', '/'); }
        String type(String key) { return "L" + owner(key) + ";"; }
        int[] count() { return counts.computeIfAbsent(group, k -> new int[3]); }

        void fail(String detail) {
            failures++;
            count()[1]++;
            System.out.println("[HOST/" + group + "] " + detail);
        }

        ClassModel load(String name) throws IOException {
            if (name == null) return null;
            if (!classes.containsKey(name)) {
                var entry = host.getEntry(name + ".class");
                classes.put(name, entry == null ? null : ClassFile.of().parse(host.getInputStream(entry).readAllBytes()));
            }
            return classes.get(name);
        }

        List<MethodModel> methods(String name) throws IOException {
            var result = new ArrayList<MethodModel>();
            collectMethods(name, result, new HashSet<>());
            return result;
        }

        void collectMethods(String name, List<MethodModel> result, Set<String> seen) throws IOException {
            if (name == null || !seen.add(name)) return;
            var cls = load(name);
            if (cls == null) return;
            result.addAll(cls.methods());
            if (cls.superclass().isPresent()) collectMethods(cls.superclass().get().asInternalName(), result, seen);
            for (var it : cls.interfaces()) collectMethods(it.asInternalName(), result, seen);
        }

        MethodModel method(String cls, String name, String descriptor, boolean requireStatic, boolean allowNonPublic) throws IOException {
            count()[0]++;
            if (cls == null || load(cls) == null) { count()[2]++; return null; }
            var candidates = allowNonPublic || name.equals("<init>") ? load(cls).methods() : methods(cls);
            for (var m : candidates) {
                int flags = m.flags().flagsMask();
                if (m.methodName().equalsString(name) && m.methodType().equalsString(descriptor)
                    && (!requireStatic || Modifier.isStatic(flags)) && (allowNonPublic || Modifier.isPublic(flags))) return m;
            }
            fail("MISSING METHOD: " + cls + "." + name + descriptor + (requireStatic ? " static required" : ""));
            return null;
        }

        MethodModel mapped(String cls, String key, String descriptor, boolean requireStatic) throws IOException {
            return method(cls, symbol(key), descriptor, requireStatic, false);
        }

        String field(String cls, String key, String expectedType) throws IOException {
            String name = symbol(key);
            count()[0]++;
            if (cls == null || load(cls) == null) { count()[2]++; return null; }
            for (var f : load(cls).fields()) {
                String desc = f.fieldType().stringValue();
                if (f.fieldName().equalsString(name) && Modifier.isPublic(f.flags().flagsMask())
                    && Modifier.isStatic(f.flags().flagsMask()) && desc.startsWith("L")
                    && (expectedType == null || desc.equals(expectedType))) return desc.substring(1, desc.length() - 1);
            }
            fail("MISSING STATIC FIELD: " + cls + "." + name + " " + expectedType);
            return null;
        }

        String returnedOwner(String cls, String key, String parameters, boolean requireStatic) throws IOException {
            String name = symbol(key);
            count()[0]++;
            if (cls == null || load(cls) == null) { count()[2]++; return null; }
            var matches = methods(cls).stream().filter(m -> m.methodName().equalsString(name)
                && m.methodType().stringValue().startsWith(parameters + "L")
                && Modifier.isPublic(m.flags().flagsMask()) && (!requireStatic || Modifier.isStatic(m.flags().flagsMask()))
                && !m.flags().has(java.lang.reflect.AccessFlag.BRIDGE)).toList();
            var descriptors = matches.stream().map(m -> m.methodType().stringValue()).distinct().toList();
            if (descriptors.size() == 1) {
                String desc = descriptors.getFirst();
                return desc.substring(parameters.length() + 1, desc.length() - 1);
            }
            fail("MISSING/AMBIGUOUS RETURN: " + cls + "." + name + parameters);
            return null;
        }

        String typeArgument(MethodModel method) {
            if (method != null && method.findAttribute(Attributes.signature()).isPresent()) {
                var result = method.findAttribute(Attributes.signature()).get().asMethodSignature().result();
                if (result instanceof Signature.ClassTypeSig cls && cls.typeArgs().size() == 1
                    && cls.typeArgs().getFirst() instanceof Signature.TypeArg.Bounded arg
                    && arg.boundType() instanceof Signature.ClassTypeSig bound) {
                    String desc = bound.classDesc().descriptorString();
                    return desc.substring(1, desc.length() - 1);
                }
            }
            fail("UNRESOLVED GENERIC TYPE: cannot validate dependent queue members");
            return null;
        }

        MethodModel composable(String cls, String key, String parameters) throws IOException {
            String name = symbol(key);
            count()[0]++;
            if (load(cls) == null) { count()[2]++; return null; }
            var matches = load(cls).methods().stream().filter(m -> {
                String desc = m.methodType().stringValue();
                int composer = desc.indexOf("Landroidx/compose/runtime/Composer;");
                return m.methodName().equalsString(name) && Modifier.isStatic(m.flags().flagsMask())
                    && composer >= 0 && (parameters == null || desc.substring(0, composer).equals("(" + parameters))
                    && desc.substring(composer + "Landroidx/compose/runtime/Composer;".length()).matches("I+\\)V");
            }).toList();
            if (matches.size() == 1) return matches.getFirst();
            fail("MISSING/AMBIGUOUS COMPOSABLE: " + cls + "." + name);
            return null;
        }

        void callsite(String caller, String targetOwner, MethodModel target) throws IOException {
            count()[0]++;
            if (load(caller) == null || target == null) { count()[2]++; return; }
            int hits = 0;
            for (var m : load(caller).methods()) {
                if (m.code().isEmpty()) continue;
                for (var code : m.code().get()) {
                    if (code instanceof InvokeInstruction call && call.owner().asInternalName().equals(targetOwner)
                        && call.name().equalsString(target.methodName().stringValue())
                        && call.type().equalsString(target.methodType().stringValue())) {
                        hits++;
                    }
                }
            }
            if (hits == 1) return;
            if (hits == 0) {
                fail("MISSING HOOK CALLSITE: " + caller + " -> " + targetOwner + "." + target.methodName());
            } else {
                fail("AMBIGUOUS HOOK CALLSITE (" + hits + " calls): " + caller + " -> " + targetOwner + "." + target.methodName());
            }
        }

        int verify() throws IOException {
            for (String key : symbols.keySet().stream().filter(k -> k.endsWith("_CLASS")).sorted().toList()) {
                count()[0]++;
                if (load(owner(key)) == null) fail("MISSING CLASS: " + key + " = " + symbol(key));
            }
            String composer = "Landroidx/compose/runtime/Composer;";
            String continuation = "Lkotlin/coroutines/Continuation;";
            String list = "Ljava/util/List;", string = "Ljava/lang/String;", object = "Ljava/lang/Object;";

            group = "theme";
            mapped(owner("MAIN_CONTENT_TINT_CLASS"), "MAIN_CONTENT_TINT_METHOD", "(" + composer + ")J", true);

            group = "hooks";
            var appNav = composable(owner("APP_NAVIGATION_CLASS"), "APP_NAVIGATION_METHOD", null);
            method(owner("APP_NAVIGATION_CLASS"), "AppNavigation", "(" + composer + "I)V", true, false);
            callsite(owner("NAV_CONTENT_SINGLETON_CLASS"), owner("APP_NAVIGATION_CLASS"), appNav);
            var content = composable(owner("NAV_CONTENT_CLASS"), "NAV_CONTENT_METHOD",
                "Ldev/chrisbanes/haze/HazeState;Landroidx/compose/ui/Modifier;FF");
            callsite(owner("MAIN_SURFACE_CLASS"), owner("NAV_CONTENT_CLASS"), content);
            var sidebar = composable(owner("SIDEBAR_CLASS"), "SIDEBAR_METHOD",
                "Landroidx/compose/ui/Modifier;F" + type("SIDEBAR_VIEW_MODEL_CLASS"));
            callsite(owner("NAV_CONTENT_CLASS"), owner("SIDEBAR_CLASS"), sidebar);
            var sidebarRouteItem = composable(owner("SIDEBAR_CLASS"), "SIDEBAR_ROUTE_ITEM_METHOD",
                type("SIDEBAR_ROUTE_ITEM_CLASS"));
            mapped(owner("SIDEBAR_CLASS"), "SIDEBAR_ROUTE_ITEM_METHOD",
                "(" + type("SIDEBAR_ROUTE_ITEM_CLASS") + composer + "I)V", true);
            callsite(owner("SIDEBAR_ITEMS_CONTENT_CLASS"), owner("SIDEBAR_CLASS"), sidebarRouteItem);
            mapped(owner("SIDEBAR_ROUTE_ITEM_CLASS"), "SIDEBAR_ROUTE_GETTER", "()" + type("SCREEN_ROUTE_CLASS"), false);
            var caption = composable(owner("DEBUG_CAPTION_BUTTON_CLASS"), "DEBUG_CAPTION_BUTTON_METHOD", "");
            callsite(owner("CAPTION_BUTTONS_CLASS"), owner("DEBUG_CAPTION_BUTTON_CLASS"), caption);
            mapped(owner("SIDEBAR_ITEM_LAYOUT_CLASS"), "SIDEBAR_ITEM_STYLE_LOCAL_GETTER",
                "()Landroidx/compose/runtime/ProvidableCompositionLocal;", true);
            String style = owner("SIDEBAR_ITEM_STYLE_CLASS");
            mapped(style, "SIDEBAR_STYLE_BG_METHOD", "(ZZ)J", false);
            mapped(style, "SIDEBAR_STYLE_TEXT_COLOR_METHOD", "(Z)J", false);
            mapped(style, "SIDEBAR_STYLE_TEXT_STYLE_METHOD", "(Z)Landroidx/compose/ui/text/TextStyle;", false);
            mapped(style, "SIDEBAR_STYLE_INDICATOR_METHOD", "()Z", false);

            group = "navigation/config";
            String navigator = owner("NAVIGATOR_CLASS");
            method(owner("APP_NAVIGATION_CLASS"), "getLocalNavigator", "()Landroidx/compose/runtime/ProvidableCompositionLocal;", true, false);
            method(navigator, "getNavBackStack", "()Landroidx/navigation3/runtime/NavBackStack;", false, false);
            for (String name : List.of("navigate", "replace")) {
                method(navigator, name, "(" + type("SCREEN_ROUTE_CLASS") + ")V", false, false);
            }
            for (String name : List.of("back", "forward")) method(navigator, name, "()V", false, false);
            String config = owner("APP_CONFIG_CLASS");
            method(config, "getSpwWindowStyle", "()Lcom/xuncorp/voxzen/ui/theme/SpwWindowStyle;", false, false);
            method(config, "getLightDarkTheme", "()Lcom/xuncorp/voxzen/ui/theme/LightDarkTheme;", false, false);
            method(config, "getWallpaperFilePath", "()" + string, false, false);

            group = "queue";
            String controller = owner("PLAYBACK_CONTROLLER_CLASS");
            var stateFlow = method(controller, "getPlaybackQueueState", "()" + type("STATE_FLOW_CLASS"), false, false);
            String state = typeArgument(stateFlow);
            mapped(state, "PLAYBACK_QUEUE_STATE_MODE_METHOD", "()" + type("PLAYBACK_MODE_CLASS"), false);
            var normalList = mapped(state, "PLAYBACK_QUEUE_STATE_NORMAL_LIST_METHOD", "()" + list, false);
            mapped(state, "PLAYBACK_QUEUE_STATE_SHUFFLE_LIST_METHOD", "()" + list, false);
            mapped(state, "PLAYBACK_QUEUE_STATE_NORMAL_INDEX_METHOD", "()I", false);
            mapped(state, "PLAYBACK_QUEUE_STATE_SHUFFLE_INDEX_METHOD", "()I", false);
            String item = type("PISCES_MEDIA_ITEM_CLASS");
            String wrapper = typeArgument(normalList);
            if (!owner("PISCES_MEDIA_ITEM_CLASS").equals(wrapper)) {
                mapped(wrapper, "PLAYBACK_QUEUE_ITEM_WRAPPER_GETTER", "()" + object, false);
            } else {
                symbol("PLAYBACK_QUEUE_ITEM_WRAPPER_GETTER");
            }
            for (String part : List.of("ID", "TITLE", "ARTIST", "ALBUM", "ALBUM_ARTIST", "PATH")) {
                mapped(owner("PISCES_MEDIA_ITEM_CLASS"), "PISCES_ITEM_" + part + "_METHOD", "()" + string, false);
            }
            method(owner("PISCES_MEDIA_ITEM_CLASS"), "<init>", "(" + string.repeat(6) + ")V", false, false);
            method(controller, "setPlaybackQueue", "(" + list + "I)V", false, false);
            for (String name : List.of("prepare", "play", "pause", "playOrPause", "next", "previous", "stop")) {
                method(controller, name, "()V", false, false);
            }
            method(controller, "getPlayerState", "()" + type("PISCES_PLAYER_STATE_CLASS"), false, false);
            method(controller, "getPlaybackSpeed", "()F", false, false);
            mapped(owner("PLAYBACK_MONITOR_CLASS"), "PLAYBACK_PROGRESS_METHOD", "()" + type("STATE_FLOW_CLASS"), false);
            mapped(owner("PLAYBACK_MONITOR_CLASS"), "PLAYBACK_IS_PLAYING_METHOD", "()" + type("STATE_FLOW_CLASS"), false);
            mapped(owner("PISCES_PROGRESS_CLASS"), "PISCES_PROGRESS_POSITION_METHOD", "()J", false);
            mapped(owner("PISCES_PROGRESS_CLASS"), "PISCES_PROGRESS_DURATION_METHOD", "()J", false);
            mapped(owner("PLAYBACK_MONITOR_CLASS"), "PLAYBACK_LYRICS_TIME_METHOD", "()" + type("STATE_FLOW_CLASS"), false);

            group = "database";
            String holder = owner("APP_DATABASE_HOLDER_CLASS");
            field(holder, "APP_DATABASE_HOLDER_INSTANCE", type("APP_DATABASE_HOLDER_CLASS"));
            returnedOwner(holder, "APP_DATABASE_GETTER", "()", false);
            mapped(owner("ROOM_DB_UTIL_CLASS"), "ROOM_PERFORM_SUSPENDING_METHOD",
                "(" + type("ROOM_DATABASE_CLASS") + "ZZLkotlin/jvm/functions/Function1;" + continuation + ")" + object, true);
            method(owner("ROOM_DATABASE_KT_CLASS"), "useReaderConnection",
                "(" + type("ROOM_DATABASE_CLASS") + "Lkotlin/jvm/functions/Function2;" + continuation + ")" + object, true, false);
            method(owner("POOLED_CONNECTION_CLASS"), "usePrepared",
                "(" + string + "Lkotlin/jvm/functions/Function1;" + continuation + ")" + object, false, false);
            method(owner("SQLITE_CONNECTION_CLASS"), "prepare", "(" + string + ")" + type("SQLITE_STATEMENT_CLASS"), false, false);
            method(owner("SQLITE_STATEMENT_CLASS"), "close", "()V", false, false);
            symbol("COROUTINES_BUILDERS_KT_CLASS");
            symbol("EMPTY_COROUTINE_CONTEXT_CLASS");

            group = "coverage";
            for (String key : symbols.keySet().stream().sorted().toList()) {
                if (!checked.contains(key)) fail("UNCHECKED SYMBOL: " + key);
            }
            counts.forEach((name, c) -> System.out.println("HOST CONTRACT " + name + ": checks=" + c[0] + " failed=" + c[1] + " skipped=" + c[2]));
            System.out.println("TOTAL HOST SYMBOL FAILURES: " + failures);
            return failures;
        }
    }
}
