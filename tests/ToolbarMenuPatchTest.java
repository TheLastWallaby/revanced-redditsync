import app.revanced.local.synccompat.SyncCompatPatchesKt;
import app.revanced.patcher.patch.*;
import com.android.tools.smali.smali.Smali;
import com.android.tools.smali.smali.SmaliOptions;
import java.nio.file.*;
import java.util.*;

/** Execute the patched constructor on a hand-written model of Material's two color paths. */
public final class ToolbarMenuPatchTest {
    static final String SHEET = "Lcom/google/android/material/bottomsheet/";
    static final String CALLBACK = SHEET + "BottomSheetDialog$EdgeToEdgeCallback;";
    static final String PARAMS = "Landroidx/coordinatorlayout/widget/CoordinatorLayout$f;";
    static final String BEHAVIOR = SHEET + "BottomSheetBehavior;";
    static int checks;

    static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        Path tmp = Files.createTempDirectory("toolbar-menu");
        try {
            Path fixture = tmp.resolve("Callback.smali");
            Files.writeString(fixture, """
                .class public %1$s
                .super Ljava/lang/Object;
                .source "BottomSheetDialog.java"
                .field b:Landroidx/core/view/n;
                .method private constructor <init>(Landroid/view/View;Landroidx/core/view/n;)V
                    .registers 3
                    invoke-direct {p0}, Ljava/lang/Object;-><init>()V
                    iput-object p2, p0, %1$s->b:Landroidx/core/view/n;
                    invoke-static {p1}, %2$s->n0(Landroid/view/View;)%2$s
                    move-result-object p2
                    invoke-virtual {p2}, %2$s->q0()Lcom/google/android/material/shape/MaterialShapeDrawable;
                    move-result-object p2
                    if-nez p2, :done
                    invoke-static {p1}, Landroidx/core/view/h;->t(Landroid/view/View;)Landroid/content/res/ColorStateList;
                    :done
                    return-void
                .end method
                """.formatted(CALLBACK, BEHAVIOR));
            SmaliOptions options = new SmaliOptions();
            options.outputDexFile = tmp.resolve("classes.dex").toString();
            check(Smali.assemble(options, fixture.toString()), "assemble fixture");
            var ctx = new BytecodePatchContext(tmp.resolve("classes.dex").toFile(), tmp.resolve("out").toFile());
            ctx.getClassDefs().initializeCache$patcher();
            var resources = new ResourcePatchContext(ctx.getApkFile$patcher(), ctx.getPatchedFilesPath$patcher(),
                    ctx.getPatchedFilesPath$patcher(), null, null);
            var patch = SyncCompatPatchesKt.getGuardSyncToolbarMenus();
            patch.getApply$patcher().invoke(ctx, resources);
            var ctor = ctx.proxy(ctx.getClassDefs().get(CALLBACK)).getMutableClass().getMethods().iterator().next();
            for (String scenario : List.of("wrong params", "detached", "other behavior", "attached", "no shape")) {
                var callback = new DexRunner.SyncObject(CALLBACK);
                Object view = new Object(), insets = new Object();
                boolean attached = scenario.equals("attached") || scenario.equals("no shape");
                List<String> calls = new ArrayList<>();
                DexRunner runner = new DexRunner(ctx, (ref, values) -> {
                    if (ref.contains("->getLayoutParams(")) return new DexRunner.SyncObject(
                            scenario.equals("wrong params") ? "Lother;" : PARAMS);
                    if (ref.startsWith(PARAMS + "->f(")) return scenario.equals("detached") ? null :
                            new DexRunner.SyncObject(attached ? BEHAVIOR : "Lother;");
                    if (ref.startsWith(BEHAVIOR + "->n0(")) {
                        calls.add("lookup");
                        return new DexRunner.SyncObject(BEHAVIOR);
                    }
                    if (ref.startsWith(BEHAVIOR + "->q0(")) return scenario.equals("no shape") ? null : new Object();
                    if (ref.startsWith("Landroidx/core/view/h;->t(")) {
                        check(values[0] == view, "original sheet");
                        calls.add("tint");
                        return null;
                    }
                    return DexRunner.PASS;
                });
                runner.run(ctor, new Object[]{callback, view, insets});
                check(callback.fields.get("b") == insets, "insets preserved");
                check(calls.equals(!attached ? List.of("tint") : scenario.equals("no shape") ?
                        List.of("lookup", "tint") : List.of("lookup")), scenario + calls);
            }
            try {
                patch.getApply$patcher().invoke(ctx, resources);
                throw new AssertionError("duplicate guard");
            } catch (Exception expected) {
                check(expected instanceof PatchException && expected.getMessage().contains("toolbar sheet"), "duplicate");
            }
            System.out.println("PASS: " + checks + " toolbar menu checks (executed patched constructor model)");
        } finally {
            try (var paths = Files.walk(tmp)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
