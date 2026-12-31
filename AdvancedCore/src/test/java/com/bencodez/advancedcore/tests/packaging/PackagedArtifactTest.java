package com.bencodez.advancedcore.tests.packaging;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.jar.JarFile;

import org.bukkit.entity.Entity;

import org.junit.jupiter.api.Test;

/** Verifies the actual shaded artifact rather than Maven's test classpath. */
public class PackagedArtifactTest {

    @Test
    void keepsRequiredClassesAndRelocations() throws Exception {
        Path artifactPath = packagedJar();
        try (JarFile artifact = new JarFile(artifactPath.toFile())) {
            assertNotNull(artifact.getEntry("com/bencodez/advancedcore/AdvancedCorePlugin.class"));
            assertNotNull(artifact.getEntry("com/bencodez/simpleapi/scheduler/BukkitScheduler.class"));
            assertNotNull(artifact.getEntry("com/bencodez/simpleapi/folialib/FoliaLib.class"));
            assertNotNull(artifact.getEntry("com/bencodez/simpleapi/hikari/HikariDataSource.class"));
            assertNotNull(artifact.getEntry("com/bencodez/advancedcore/rhino/Context.class"));
            // The normal published AdvancedCore JAR must retain the transport APIs
            // embedded in SimpleAPI; downstream consumers load these in isolation.
            assertNotNull(artifact.getEntry("redis/clients/jedis/HostAndPort.class"));
            assertNotNull(artifact.getEntry("org/eclipse/paho/client/mqttv3/MqttClient.class"));
            assertNotNull(artifact.getEntry("com/bencodez/simpleapi/servercomm/http/HttpTlsIdentity.class"));

            assertNull(artifact.getEntry("com/tcoded/folialib/FoliaLib.class"));
            assertNull(artifact.getEntry("com/zaxxer/hikari/HikariDataSource.class"));
            assertNull(artifact.getEntry("org/mozilla/javascript/Context.class"));
            assertTrue(artifact.stream().noneMatch(entry -> entry.getName().startsWith("org/jetbrains/annotations/")
                            || entry.getName().startsWith("org/intellij/lang/annotations/")),
                    "Compile-time annotations should not be embedded");
            assertTrue(artifact.getManifest() != null);
            assertTrue(!"true".equalsIgnoreCase(
                    artifact.getManifest().getMainAttributes().getValue("Multi-Release")),
                    "Versioned implementations cannot be filtered from a multi-release JAR");
            assertTrue(artifact.stream().noneMatch(entry -> entry.getName().startsWith("META-INF/versions/")
                            || entry.getName().equals("module-info.class")),
                    "The shaded distribution must not contain unreachable module payload");
            assertTrue(artifact.stream().noneMatch(entry -> entry.getName().startsWith("org/checkerframework/")
                            || entry.getName().startsWith("org/jspecify/")),
                    "Optional annotation libraries should not be embedded");
            assertTrue(artifact.stream().noneMatch(entry -> entry.getName().startsWith("META-INF/maven/")
                            && (entry.getName().endsWith("/pom.xml")
                                || entry.getName().endsWith("/pom.properties"))),
                    "Dependency Maven descriptors should not be embedded");
        }
        System.out.printf("AdvancedCore packaged artifact: %,d bytes; required classes and relocations retained%n",
                Files.size(artifactPath));
    }

    /** The test classpath has the complete Rhino library, the packaged JAR only its parser. */
    @Test
    void packagedScriptParserMatchesTheCompleteLibrary() throws Exception {
        Path artifactPath = packagedJar();
        String binder = "com.bencodez.advancedcore.api.javascript.JavascriptPlaceholderBinder";
        try (JarFile artifact = new JarFile(artifactPath.toFile());
                URLClassLoader loader = new URLClassLoader(new URL[] { artifactPath.toUri().toURL() },
                        getClass().getClassLoader()) {
                    @Override
                    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                        // Never fall back to the complete library.
                        if (!name.startsWith("com.bencodez.") && !name.startsWith("org.mozilla."))
                            return super.loadClass(name, resolve);
                        synchronized (getClassLoadingLock(name)) {
                            Class<?> loaded = findLoadedClass(name);
                            return loaded == null ? findClass(name) : loaded;
                        }
                    }
                }) {
            assertNull(artifact.getEntry("com/bencodez/advancedcore/rhino/Interpreter.class"));
            assertNull(artifact.getEntry("com/bencodez/advancedcore/rhino/optimizer/Codegen.class"));
            String rhino = "com/bencodez/advancedcore/rhino/";
            List<String> parser = new ArrayList<>(List.of("Parser", "TokenStream", "CompilerEnvirons", "Context",
                    "ScriptRuntime", "Kit", "Node", "Token", "RhinoException", "EvaluatorException", "EcmaError"));
            artifact.stream().map(entry -> entry.getName())
                    .filter(name -> name.startsWith(rhino + "ast/") && name.endsWith(".class"))
                    .forEach(name -> parser.add(name.substring(rhino.length(), name.length() - 6)));
            assertTrue(parser.size() > 80);
            for (String type : parser) {
                // Initialization verifies the class, which loads the types its methods assign.
                assertEquals(loader, Class.forName((rhino + type).replace('/', '.'), true, loader).getClassLoader());
            }

            Class<?> complete = Class.forName(binder);
            Class<?> packaged = loader.loadClass(binder);
            assertEquals(loader, packaged.getClassLoader());
            int accepted = 0;
            for (String script : SCRIPTS) {
                String expected = bind(complete, script);
                assertEquals(expected, bind(packaged, script), script);
                if (!expected.startsWith("rejected")) accepted++;
            }
            assertTrue(accepted >= 18 && accepted < SCRIPTS.size(), "Accepted scripts: " + accepted);
        }
    }

    private static final List<String> SCRIPTS = List.of(
            "%n% >= 5 && 10 % 3 == 1", "'%v%' == \"x\"", "/^%v%[0-9]+$/gi.test('q')", "`${1 + %n%} %v%`",
            "/* %v% */ 1", "var o = {a: %n%, 'b': [1.5e3, 0x1F, 0b11, 0o17, 10n, .5]}; o.a",
            "(function f(a, b) { try { throw a } catch (e) { return e } finally { b++ } })(%n%, 2)",
            "let g = (x) => x ** 2; const [p, q] = [%n%, 1]; g(p) + q",
            "for (var i = 0; i < %n%; i++) { switch (i) { case 1: continue; default: break } }",
            "do { var k = typeof %n%; delete k.z } while (false); for (var y in {}) {} for (let w of []) {}",
            "function* z() { yield %n% } label: while (true) { break label } new Date().getTime() ? 1 : 2",
            "var {a, b: [c], ...d} = {a: %n%}; ({a, ['x' + 1]: 2, get q() { return 1 }, set q(v) {}})",
            "if (%n% > 1) 'yes'; else if (!%n%) { 'no' } else void 0",
            "a?.b ?? %n%; a ||= 1; x = y = %n%; x >>>= 2; ~x; -x; +x; x-- - --x",
            "'use strict'; function s(a, ...r) { return this.%n% }",
            "Bukkit.getPlayer(\"%v%\").hasPermission('x') && %n%.toString(16)",
            "tag`x${%n%}y`; \"\\u0041\\x41\\101\"; 010; 1_000; <a>{%n%}</a>", "with (%n%) { var x = 1 }",
            "%n% +", "'%v%", "/%v%", "`%v%", "if (%n%", "var 1a = %n%", "return %n%; }", "/%v%/zz", "({a: %n%, a b})",
            "'use strict'; with (%n%) {}", "\"\\u00zz\" + %n%", "let x; let x = %n%", "1.e+ %n%", "0b2 + %n%",
            "class A { b( %n%", "break; %n%", "for (;; %n%", "x => { %n%", "%n% = 1 = 2", "/* %n%", "({get a(x) { %n% }})");

    private static String bind(Class<?> binder, String script) throws Exception {
        var bind = binder.getDeclaredMethod("bind", String.class, Function.class, BiConsumer.class);
        bind.setAccessible(true);
        Function<String, String> values = token -> token.equals("%v%") ? "a'b/c`" : token.equals("%n%") ? "7" : token;
        Map<String, Object> bindings = new TreeMap<>();
        try {
            return bind.invoke(null, script, values, (BiConsumer<String, Object>) bindings::put) + " " + bindings;
        } catch (InvocationTargetException rejected) {
            assertEquals(IllegalArgumentException.class, rejected.getCause().getClass(), script);
            return "rejected: " + rejected.getCause().getMessage();
        }
    }

    @Test
    void packagedSchedulerUsesOneRelocatedEnumContract() throws Exception {
        Path artifactPath = packagedJar();
        String namespace = "com.bencodez.simpleapi.folialib.";
        // Isolate FoliaLib from the dependency JAR on the test classpath. Bukkit
        // stays in the parent loader; no server or live scheduler is started.
        try (URLClassLoader loader = new URLClassLoader(new URL[] { artifactPath.toUri().toURL() },
                getClass().getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith(namespace)) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) loaded = findClass(name);
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            }
        }; JarFile artifact = new JarFile(artifactPath.toFile())) {
            Class<?> folia = loader.loadClass(namespace + "FoliaLib");
            Class<?> platform = loader.loadClass(namespace + "impl.PlatformScheduler");
            Class<?> status = loader.loadClass(namespace + "enums.EntityTaskResult");
            assertEquals(loader, folia.getClassLoader());
            assertEquals(platform, folia.getMethod("getScheduler").getReturnType());
            assertEquals(platform, folia.getMethod("getImpl").getReturnType());
            var admission = platform.getMethod("runAtEntityWithFallback", Entity.class,
                    java.util.function.Consumer.class, Runnable.class);
            ParameterizedType result = (ParameterizedType) admission.getGenericReturnType();
            assertEquals(java.util.concurrent.CompletableFuture.class, result.getRawType());
            assertEquals(status, result.getActualTypeArguments()[0]);
            assertEquals(List.of("SUCCESS", "ENTITY_RETIRED", "SCHEDULER_RETIRED"),
                    Arrays.stream(status.getEnumConstants()).map(value -> ((Enum<?>) value).name()).toList());
            assertTrue(artifact.stream().noneMatch(entry -> entry.getName().startsWith("com/tcoded/folialib/")),
                    "Original FoliaLib classes must not coexist with SimpleAPI's relocated classes");
        }
    }

    private static Path packagedJar() {
        String configured = System.getProperty("advancedcore.packagedJar");
        assertNotNull(configured, "Run this test through the Maven package lifecycle");
        Path artifact = Path.of(configured).toAbsolutePath().normalize();
        assertTrue(Files.isRegularFile(artifact), "Missing packaged artifact: " + artifact);
        return artifact;
    }
}
