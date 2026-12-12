import app.revanced.local.synccompat.SyncCompatPatchesKt;
import app.revanced.patcher.patch.*;
import com.android.tools.smali.smali.Smali;
import com.android.tools.smali.smali.SmaliOptions;
import java.nio.file.*;
import android.content.Context;
import android.content.SharedPreferences;
import app.revanced.extension.synccompat.AnalyticsCompat;
import java.lang.reflect.Proxy;
import java.util.*;

public final class AnalyticsPatchTest {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    private static final class App extends Context {
        final Map<String, Boolean> values = new HashMap<>();
        int writes;
        public SharedPreferences getSharedPreferences(String name, int mode) {
            check(name.equals("com.google.android.gms.measurement.prefs") && mode == 0, "only private measurement prefs");
            return (SharedPreferences) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{SharedPreferences.class, SharedPreferences.Editor.class},
                    (self, method, args) -> switch (method.getName()) {
                        case "getBoolean" -> values.getOrDefault(args[0], (Boolean) args[1]);
                        case "edit" -> self;
                        case "putBoolean" -> { values.put((String) args[0], (Boolean) args[1]); yield self; }
                        case "apply" -> { writes++; yield null; }
                        default -> throw new AssertionError(method);
                    });
        }
    }

    private static final String PROVIDER = "Lcom/google/firebase/provider/FirebaseInitProvider;";

    private static void startup(BytecodePatchContext context, App app, boolean patched) {
        var provider = context.proxy(context.getClassDefs().get(PROVIDER)).getMutableClass();
        var create = provider.getMethods().stream().filter(m -> m.getName().equals("onCreate")).findFirst().orElseThrow();
        List<Map<String, Boolean>> observed = new ArrayList<>();
        DexRunner runner = new DexRunner(context, (ref, a) -> {
            if (ref.equals("Landroid/content/ContentProvider;->getContext()Landroid/content/Context;")) return app;
            if (ref.equals("Lcom/google/firebase/FirebaseApp;->p(Landroid/content/Context;)Lcom/google/firebase/FirebaseApp;")) {
                check(a[0] == app, "original context reaches Firebase");
                observed.add(Map.copyOf(app.values));
                return null;
            }
            return DexRunner.PASS;
        }, "Lapp/revanced/extension/synccompat/AnalyticsCompat;");
        runner.run(create, new Object[]{new DexRunner.SyncObject(PROVIDER)});
        check(observed.equals(List.of(patched ? Map.of("measurement_enabled", false,
                "measurement_enabled_from_api", false) : Map.of())), "preferences at Firebase initialization");
    }

    private static void patchTest() throws Throwable {
        Path scratch = Files.createTempDirectory("analytics-test");
        try {
            var options = new SmaliOptions();
            options.outputDexFile = scratch.resolve("classes.dex").toString();
            check(Smali.assemble(options, "tests/fixtures/analytics"), "assemble analytics");
            var context = new BytecodePatchContext(Path.of(options.outputDexFile).toFile(), scratch.toFile());
            context.getClassDefs().initializeCache$patcher();
            App app = new App();
            startup(context, app, false);
            var patch = SyncCompatPatchesKt.getDisableSyncAnalytics();
            var resources = new ResourcePatchContext(context.getApkFile$patcher(),
                    scratch.toFile(), scratch.toFile(), null, null);
            patch.getApply$patcher().invoke(context, resources);
            startup(context, app, true);
            startup(context, app, true);
            check(app.writes == 1, "provider opt-out persists");
            try {
                patch.getApply$patcher().invoke(context, resources);
                throw new AssertionError("accepted duplicate startup hook");
            } catch (Exception expected) { check(expected instanceof PatchException, "reject changed startup"); }

            var changed = new BytecodePatchContext(Path.of(options.outputDexFile).toFile(), scratch.toFile());
            changed.getClassDefs().initializeCache$patcher();
            var sdk = changed.getClassDefs().get("Lcom/google/android/gms/measurement/internal/zzhx;");
            var api = changed.proxy(sdk).getMutableClass().getMethods().iterator().next();
            api.getImplementation().removeInstruction(1); // SDK no longer writes the expected API key.
            try {
                patch.getApply$patcher().invoke(changed, resources);
                throw new AssertionError("accepted missing measurement API key");
            } catch (Exception expected) { check(expected instanceof PatchException, "reject changed SDK"); }
            startup(changed, new App(), false);
        } finally {
            try (var paths = Files.walk(scratch)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
    public static void main(String[] args) throws Throwable {
        patchTest();
        for (Boolean existing : Arrays.asList(null, true, false)) {
            App app = new App();
            app.values.put("unrelated", true);
            if (existing != null) app.values.put("measurement_enabled", existing);
            AnalyticsCompat.disable(app);
            AnalyticsCompat.disable(app);
            check(app.values.equals(Map.of("unrelated", true, "measurement_enabled", false,
                    "measurement_enabled_from_api", false)), "both flags off, unrelated data retained");
            check(app.writes == 1, "one edit across startups");
        }
        System.out.println("PASS: " + checks + " analytics checks");
    }
}
