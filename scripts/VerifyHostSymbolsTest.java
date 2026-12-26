import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.tools.ToolProvider;

/** 离线验证校验器自身：java scripts/VerifyHostSymbolsTest.java [临时目录]。 */
public class VerifyHostSymbolsTest {
    interface Check { void run() throws Exception; }

    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    static void failsOnce(VerifyComposeAbi.HostChecks checks, Check check) throws Exception {
        int before = checks.failures;
        check.run();
        require(checks.failures == before + 1, "Expected exactly one reported contract failure");
    }

    public static void main(String[] args) throws Exception {
        require(VerifyComposeAbi.isCheckedOwner("org/jetbrains/skia/Image$Companion"), "Skia must be checked");
        require(VerifyComposeAbi.isCheckedOwner("com/moriafly/salt/ui/SaltTheme"), "SaltUI must be checked");
        Path parent = args.length == 0 ? Path.of(".tmp/test-data") : Path.of(args[0]);
        Files.createDirectories(parent);
        Path work = Files.createTempDirectory(parent, "symbol-fixture-");
        Path source = work.resolve("Fixture.java");
        Path composer = work.resolve("Composer.java");
        Files.writeString(composer, "package androidx.compose.runtime; public interface Composer {}");
        Files.writeString(source, """
            public class Fixture extends Parent {
                public static Fixture INSTANCE;
                public static String wrongField;
                public Fixture() {}
                private Fixture(int value) {}
                public void navigate(Fixture route) {}
                public String text() { return "value"; }
                public java.util.List<Fixture> items() { return null; }
                public static class QueueEntry<T> { public T item() { return null; } }
                public static void Render(androidx.compose.runtime.Composer composer, int changed) {}
                public static void caller() { Render(null, 0); }
                public static class Other {
                    public static void Render(androidx.compose.runtime.Composer composer, int changed) {}
                }
                public static class Ambiguous {
                    public static void callTwice() { Render(null, 0); Render(null, 0); }
                }
            }
            class Parent { public int inherited() { return 1; } }
            """);
        require(ToolProvider.getSystemJavaCompiler().run(null, null, null,
            "-d", work.toString(), composer.toString(), source.toString()) == 0, "Fixture compilation failed");
        Path archive = work.resolve("host.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(archive)); var files = Files.walk(work)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".class")).toList()) {
                out.putNextEntry(new ZipEntry(work.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, out);
                out.closeEntry();
            }
        }
        try (var host = new ZipFile(archive.toFile())) {
            var checks = new VerifyComposeAbi.HostChecks(host, Map.of(
                "singleton", "INSTANCE", "wrong", "wrongField",
                "getter", "text", "render", "Render"));
            require(checks.field("Fixture", "singleton", "LFixture;").equals("Fixture"), "Singleton type lost");
            require(checks.mapped("Fixture", "getter", "()Ljava/lang/String;", false) != null, "Valid member rejected");
            require(checks.method("Fixture", "inherited", "()I", false, false) != null, "Inherited method rejected");
            require(checks.method("Fixture", "<init>", "(I)V", false, true) != null, "Declared constructor rejected");
            require(checks.method("Fixture$QueueEntry", "item", "()Ljava/lang/Object;", false, false) != null,
                "Generic queue getter must use its erased descriptor");
            require(checks.returnedOwner("Fixture", "getter", "()", false).equals("java/lang/String"), "Return owner lost");
            var items = checks.method("Fixture", "items", "()Ljava/util/List;", false, false);
            require(checks.typeArgument(items).equals("Fixture"), "Generic owner lost");
            var render = checks.composable("Fixture", "render", "");
            require(render != null, "Composable rejected");
            checks.callsite("Fixture", "Fixture", render);
            require(checks.failures == 0, "Valid contracts failed");

            failsOnce(checks, () -> checks.field("Fixture", "singleton", "Ljava/lang/String;"));
            failsOnce(checks, () -> checks.field("Fixture", "wrong", "LFixture;"));
            failsOnce(checks, () -> checks.method("Fixture", "text", "()I", false, false));
            failsOnce(checks, () -> checks.method("Fixture", "oldName", "()Ljava/lang/String;", false, false));
            failsOnce(checks, () -> checks.method("Fixture", "text", "()Ljava/lang/String;", true, false));
            failsOnce(checks, () -> checks.method("Fixture", "<init>", "(I)V", false, false));
            failsOnce(checks, () -> checks.method("Fixture$QueueEntry", "item", "()LFixture;", false, false));
            failsOnce(checks, () -> checks.typeArgument(render));
            failsOnce(checks, () -> checks.composable("Fixture", "getter", ""));
            failsOnce(checks, () -> checks.callsite("Fixture$Other", "Fixture", render));
            failsOnce(checks, () -> checks.callsite("Fixture", "Fixture$Other", render));
            failsOnce(checks, () -> checks.callsite("Fixture$Ambiguous", "Fixture", render));
            require(checks.load("MissingClass") == null, "Missing class not detected");
            try {
                checks.symbol("missingKey");
                throw new AssertionError("Missing contract key must fail");
            } catch (IllegalArgumentException expected) { /* 缺失契约键不可忽略 */ }
        }
        System.out.println("Host symbol verifier fixtures: PASS");
    }
}
