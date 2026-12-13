import app.revanced.local.synccompat.SyncCompatPatchesKt;
import app.revanced.patcher.patch.BytecodePatchContext;
import app.revanced.patcher.patch.PatchException;
import com.android.tools.smali.smali.Smali;
import com.android.tools.smali.smali.SmaliOptions;
import java.nio.file.*;
import java.util.*;

public final class InlineMediaFailureTest {
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Throwable {
        Path scratch = Files.createTempDirectory("inline-failure");
        try {
            var options = new SmaliOptions();
            options.outputDexFile = scratch.resolve("classes.dex").toString();
            check(Smali.assemble(options, "tests/fixtures/inlinefailure"), "assemble span");
            var context = new BytecodePatchContext(Path.of(args.length == 0 ? options.outputDexFile : args[0]).toFile(),
                    scratch.toFile());
            context.getClassDefs().initializeCache$patcher();
            var span = context.proxy(context.getClassDefs().get("Lnb/c;")).getMutableClass();
            var failed = span.getMethods().stream().filter(m -> m.getName().equals("f")).findFirst().orElseThrow();
            List<String> actions = new ArrayList<>();
            var run = new DexRunner(context, (ref, a) -> {
                if (ref.startsWith("Lnb/c;->o(")) {
                    actions.add(a[1] == null || Integer.valueOf(0).equals(a[1]) ? "blank" : "link");
                    return null;
                }
                if (ref.equals("Lnb/c;->l()V")) { actions.add("repaint"); return null; }
                if (ref.equals("Lnb/c;->d()V")) { actions.add("detach"); return null; }
                return DexRunner.PASS;
            }, "Lapp/revanced/extension/synccompat/InlineMediaFallback;");
            var image = new DexRunner.SyncObject("Lnb/c;");
            image.fields.put("s", 1024);
            image.fields.put("t", 512);
            var owner = new Object();
            var ref = new java.lang.ref.WeakReference<>(owner);
            image.fields.put("c", ref);
            run.run(failed, new Object[]{image, null});
            check(actions.equals(List.of("blank", "repaint", "detach")), "stock blank");
            SyncCompatPatchesKt.installInlineFailure(span);
            var helper = app.revanced.extension.synccompat.InlineMediaFallback.class;
            var field = helper.getDeclaredField("renderer");
            field.setAccessible(true);
            var link = new mb.d();
            var links = new Object[]{image, link};
            int[] end = {6};
            var text = java.lang.reflect.Proxy.newProxyInstance(helper.getClassLoader(),
                    new Class<?>[]{android.text.Spanned.class}, (self, method, values) -> switch (method.getName()) {
                        case "getSpanStart" -> values[0] == image || values[0] == link ? 5 : -1;
                        case "getSpanEnd" -> values[0] == link ? end[0] : 6;
                        case "getSpans" -> links;
                        default -> throw new AssertionError(method);
                    });
            field.set(null, java.lang.reflect.Proxy.newProxyInstance(helper.getClassLoader(),
                    new Class<?>[]{field.getType()}, (self, method, values) -> {
                        check(values[0] == owner, "bound row only");
                        if (method.getName().equals("text")) return text;
                        check(values[1].equals(320) && values[2].equals(160), "bounded fallback preserves aspect");
                        return new android.graphics.drawable.Drawable();
                    }));
            actions.clear();
            run.run(failed, new Object[]{image, null});
            check(actions.equals(List.of("link", "repaint")), "failed preview offers the original link");
            links[1] = image;
            actions.clear();
            run.run(failed, new Object[]{image, null});
            check(actions.equals(List.of("blank", "repaint", "detach")), "no false tap hint for an unlinked image");
            links[1] = link;
            end[0] = 5;
            actions.clear();
            run.run(failed, new Object[]{image, null});
            check(actions.equals(List.of("blank", "repaint", "detach")), "neighboring link does not count");
            end[0] = 6;
            var stale = new DexRunner.SyncObject("Lnb/c;");
            stale.fields.putAll(image.fields);
            actions.clear();
            run.run(failed, new Object[]{stale, null});
            check(actions.equals(List.of("blank", "repaint", "detach")), "row no longer contains this span");
            var ready = span.getMethods().stream().filter(m -> m.getName().equals("n")).findFirst().orElseThrow();
            var result = new android.graphics.drawable.Drawable();
            actions.clear();
            if (args.length == 0) {
                run.run(ready, new Object[]{image, result, null});
                check(actions.equals(List.of("link", "repaint")), "current success still draws");
                actions.clear();
            }
            run.run(ready, new Object[]{stale, result, null});
            check(actions.isEmpty(), "late successful load cannot update a recycled row");
            ref.clear();
            run.run(ready, new Object[]{image, result, null});
            check(actions.isEmpty(), "detached successful load is discarded");
            actions.clear();
            run.run(failed, new Object[]{image, null});
            check(actions.equals(List.of("blank", "repaint", "detach")), "no link drawn after recycling");
            try { SyncCompatPatchesKt.installInlineFailure(span); throw new AssertionError("duplicate accepted"); }
            catch (PatchException expected) { checks++; }
            System.out.println("PASS: " + checks + " inline media failure checks");
        } finally {
            try (var paths = Files.walk(scratch)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
}
