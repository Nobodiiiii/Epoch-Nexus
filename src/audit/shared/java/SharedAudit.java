import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Properties;

/** One VM, fresh project classes and system properties per entry. No launcher, natives or game on the classpath. */
public final class SharedAudit {
    public static void main(String[] tests) throws Throwable {
        if (tests.length == 0) throw new AssertionError("Empty shared suite");
        URL[] cp = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
            .map(path -> {
                try { return Path.of(path).toUri().toURL(); }
                catch (Exception e) { throw new IllegalArgumentException(path, e); }
            }).toArray(URL[]::new);
        var parent = Thread.currentThread().getContextClassLoader();
        var defaults = System.getProperties();
        for (String test : tests) {
            try (var loader = new URLClassLoader(cp, ClassLoader.getPlatformClassLoader())) {
                System.setProperties((Properties)defaults.clone());
                Thread.currentThread().setContextClassLoader(loader);
                var type = Class.forName(test, true, loader);
                if (!type.desiredAssertionStatus()) throw new AssertionError("Missing -ea");
                var method = type.getDeclaredMethod("main", String[].class);
                method.setAccessible(true);
                var args = Boolean.getBoolean("nexus.stress") &&
                    (test.endsWith(".TerrainPressureTest") || test.endsWith(".TerrainConvergenceTest"))
                    ? new String[]{"--stress"} : new String[0];
                method.invoke(null, (Object)args);
            } catch (InvocationTargetException cause) {
                throw new AssertionError("Failed " + test, cause.getCause());
            } finally {
                Thread.currentThread().setContextClassLoader(parent);
                System.setProperties(defaults);
            }
        }
        System.out.println("PASS " + tests.length + " isolated shared entries in one JVM");
    }
}
