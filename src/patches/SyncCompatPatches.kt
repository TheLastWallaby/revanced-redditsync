@file:Suppress("unused")
package app.revanced.local.synccompat

import app.revanced.patcher.patch.bytecodePatch
import app.revanced.patcher.patch.PatchException
import app.revanced.patcher.extensions.InstructionExtensions.addInstructions
import app.revanced.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.revanced.patcher.extensions.InstructionExtensions.removeInstructions
import app.revanced.patcher.extensions.InstructionExtensions.replaceInstruction
import app.revanced.patcher.extensions.ExternalLabel
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.builder.BuilderInstruction
import com.android.tools.smali.dexlib2.builder.BuilderOffsetInstruction
import com.android.tools.smali.dexlib2.iface.instruction.NarrowLiteralInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableMethod
import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableClassDef
import app.revanced.com.android.tools.smali.dexlib2.mutable.MutableField
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation
import com.android.tools.smali.dexlib2.iface.MethodParameter
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableField

private const val EXT = "Lapp/revanced/extension/synccompat/RequestCompat;"
private const val BATCH = "Lapp/revanced/extension/syncforreddit/FixLoadMoreCommentsPatch;"
private const val NETWORK = "Lcom/android/volley/NetworkResponse;"
private const val VOLLEY_ERROR = "Lcom/android/volley/VolleyError;"
private const val SLINK = "Lapp/revanced/extension/synccompat/SafeSLinks;"
private const val SLINK_BASE = "Lapp/revanced/extension/shared/fixes/slink/BaseFixSLinksPatch;"
private const val SLINK_RESULT = "Lapp/revanced/extension/shared/fixes/slink/ResolveResult;"
private const val MEDIA = "Lapp/revanced/extension/synccompat/CommentMedia;"
private const val AWARDS = "Lapp/revanced/extension/synccompat/AwardCompat;"
private const val AWARDS_RESULT = "Lapp/revanced/extension/synccompat/AwardCompat\$Result;"
private const val MARKDOWN = "Lapp/revanced/extension/synccompat/MarkdownCompat;"
private const val GALLERY = "Lapp/revanced/extension/synccompat/GalleryCompat;"
private const val GALLERY_RESULT = "Lapp/revanced/extension/synccompat/GalleryCompat\$Result;"

internal fun MutableMethod.resetBody(registers: Int, code: String) {
    implementation = MutableMethodImplementation(registers)
    addInstructions(code)
}

internal fun MutableClassDef.addOverride(name: String, returns: String, registers: Int, code: String) {
    if (methods.any { it.name == name && it.parameterTypes.isEmpty() }) {
        throw PatchException("$type already overrides $name; select the supplied base APK, not a previously compatibility-patched copy.")
    }
    val method = MutableMethod(ImmutableMethod(type, name, emptyList<MethodParameter>(), returns,
        AccessFlags.PUBLIC.value, emptySet(), emptySet(), null))
    method.resetBody(registers, code)
    methods.add(method)
}

val secureSyncShareLinks = bytecodePatch(
    name = "Sync: secure Reddit share links",
    description = "Validate HTTPS Reddit origins and share paths before authentication; validate redirects and drop credentials across origins.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch, fixSLinksPatch)
    apply {
        val target = classes.singleOrNull { it.type == SLINK_BASE }
            ?: throw officialPatchMissing("Fix /s/ links")
        val clazz = proxy(target).mutableClass
        fun method(name: String, parameters: List<String>, returns: String): MutableMethod =
            clazz.methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns }
                ?: throw PatchException("Unsupported inherited share-link resolver method: $name")
        val resolve = method("resolveLink", listOf("Ljava/lang/String;"), SLINK_RESULT)
        if (resolve.implementation?.instructions?.any {
            it is ReferenceInstruction && it.reference.toString().startsWith(SLINK)
        } == true) throw PatchException("Share-link security patch is already installed.")
        val connection = method("getHttpURLConnection", listOf("Ljava/lang/String;", "Ljava/lang/String;"), "Ljava/net/HttpURLConnection;")
        // The background worker lambda. Its exact name depends on the compiler (javac/R8 keep
        // lambda$resolveLink$4; D8 appends the class), so find it by its signature.
        val worker = clazz.methods.singleOrNull {
            it.name.startsWith("lambda\$resolveLink\$") && it.returnType == "V" &&
                it.parameterTypes == listOf("Ljava/lang/String;", "Landroid/content/Context;")
        } ?: throw PatchException("Unsupported share-link resolver method: lambda\$resolveLink worker")
        // Reuse the Runnable that calls the worker and the token/pending-URL lifecycle. Fail on another layout.
        val runnable = classes.singleOrNull { c ->
            c.superclass == "Ljava/lang/Object;" && c.interfaces.contains("Ljava/lang/Runnable;") &&
                c.methods.any { it.name == "<init>" && it.parameterTypes == listOf(SLINK_BASE, "Ljava/lang/String;", "Landroid/content/Context;") }
        } ?: throw PatchException("Expected inherited share-link background task was not found.")
        if (runnable.methods.none { run -> run.name == "run" && run.implementation?.instructions?.any {
                (it as? ReferenceInstruction)?.reference.let { r -> r is MethodReference && r.definingClass == SLINK_BASE && r.name == worker.name }
            } == true }) throw PatchException("Unsupported share-link background task: it does not run the worker.")
        for ((name, type) in listOf("accessToken" to "Ljava/lang/String;", "webViewActivityClass" to "Ljava/lang/Class;")) {
            if (clazz.fields.none { it.name == name && it.type == type }) {
                throw PatchException("Unsupported inherited share-link resolver field: $name")
            }
        }
        resolve.resetBody(5, """
            invoke-static {p1}, $SLINK->isShareLink(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :continue
            invoke-static {}, Lapp/revanced/extension/shared/Utils;->getContext()Landroid/content/Context;
            move-result-object v0
            if-eqz v0, :continue
            invoke-static {p1}, $SLINK->isBypass(Ljava/lang/String;)Z
            move-result v1
            if-eqz v1, :normal
            invoke-direct {p0, v0, p1}, $SLINK_BASE->openInAppBrowser(Landroid/content/Context;Ljava/lang/String;)V
            goto :handled
            :normal
            iget-object v1, p0, $SLINK_BASE->accessToken:Ljava/lang/String;
            if-nez v1, :background
            invoke-virtual {v0}, Landroid/content/Context;->getPackageManager()Landroid/content/pm/PackageManager;
            move-result-object v1
            invoke-virtual {v0}, Landroid/content/Context;->getPackageName()Ljava/lang/String;
            move-result-object v2
            invoke-virtual {v1, v2}, Landroid/content/pm/PackageManager;->getLaunchIntentForPackage(Ljava/lang/String;)Landroid/content/Intent;
            move-result-object v1
            if-eqz v1, :continue
            invoke-virtual {v0, v1}, Landroid/content/Context;->startActivity(Landroid/content/Intent;)V
            sget-object v0, $SLINK_RESULT->ACCESS_TOKEN_START:$SLINK_RESULT
            return-object v0
            :background
            new-instance v1, ${runnable.type}
            invoke-direct {v1, p0, p1, v0}, ${runnable.type}-><init>(${SLINK_BASE}Ljava/lang/String;Landroid/content/Context;)V
            invoke-static {v1}, Lapp/revanced/extension/shared/Utils;->runOnBackgroundThread(Ljava/lang/Runnable;)V
            :handled
            sget-object v0, $SLINK_RESULT->DO_NOTHING:$SLINK_RESULT
            return-object v0
            :continue
            sget-object v0, $SLINK_RESULT->CONTINUE:$SLINK_RESULT
            return-object v0
        """.trimIndent())
        // Guard the original transport entry point, including any inherited synthetic bridge.
        connection.resetBody(3, """
            invoke-static {p1, p2}, $SLINK->openConnection(Ljava/lang/String;Ljava/lang/String;)Ljava/net/HttpURLConnection;
            move-result-object p1
            return-object p1
        """.trimIndent())
        // Replace the URL-logging worker with validated resolution and the original package-scoped intent.
        worker.resetBody(6, """
            iget-object v0, p0, $SLINK_BASE->accessToken:Ljava/lang/String;
            invoke-static {p1, v0}, $SLINK->resolveOrBypass(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v0
            if-eqz v0, :done
            invoke-static {v0}, Landroid/net/Uri;->parse(Ljava/lang/String;)Landroid/net/Uri;
            move-result-object v0
            new-instance v1, Landroid/content/Intent;
            const-string v2, "android.intent.action.VIEW"
            invoke-direct {v1, v2, v0}, Landroid/content/Intent;-><init>(Ljava/lang/String;Landroid/net/Uri;)V
            invoke-virtual {p2}, Landroid/content/Context;->getPackageName()Ljava/lang/String;
            move-result-object v0
            invoke-virtual {v1, v0}, Landroid/content/Intent;->setPackage(Ljava/lang/String;)Landroid/content/Intent;
            const v0, 0x10000000
            invoke-virtual {v1, v0}, Landroid/content/Intent;->setFlags(I)Landroid/content/Intent;
            invoke-virtual {p2, v1}, Landroid/content/Context;->startActivity(Landroid/content/Intent;)V
            :done
            return-void
        """.trimIndent())
    }
}

val fixSyncGalleries = bytecodePatch(
    name = "Sync: fix Reddit galleries",
    description = "Load native Reddit galleries through the comment-page API, preserve unavailable item slots and captions, resolve matching crosspost media and refresh explicitly expired URLs once.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        val target = classes.singleOrNull { it.type == "Ly8/q;" && it.sourceFile == "OAuthGalleryRequest.java" }
            ?: throw PatchException("Expected Sync OAuthGalleryRequest was not found. This patch targets build 23033 only.")
        val clazz = proxy(target).mutableClass
        val url = clazz.methods.single { it.name == "b" && it.parameterTypes == listOf("Ljava/lang/String;") }
        val parse = clazz.methods.single { it.name == "parseNetworkResponse" && it.parameterTypes == listOf(NETWORK) }
        if (url.implementation!!.instructions.any {
            it is ReferenceInstruction && it.reference.toString().contains("synccompat/RequestCompat")
        } || parse.implementation!!.instructions.any { it.methodRef()?.definingClass == GALLERY })
            throw PatchException("Gallery compatibility patch is already installed.")
        val model = classes.singleOrNull { it.type == "Lo8/b;" && it.sourceFile == "Gallery.java" }
            ?: throw PatchException("Expected Sync Gallery model was not found.")
        layout(listOf("a" to "I", "b" to "[Ljava/lang/String;", "c" to "[Ljava/lang/String;",
            "d" to "[Ljava/lang/String;").all { (name, type) ->
            model.fields.any { it.name == name && it.type == type && AccessFlags.PUBLIC.isSet(it.accessFlags) }
        } && model.methods.any { it.name == "<init>" && it.parameterTypes == listOf("I") }, "Gallery model")
        val original = parse.implementation!!.instructions
        val cache = original.mapNotNull { it.methodRef() }.singleOrNull {
            it.definingClass == "Ld9/a;" && it.parameterTypes == listOf(NETWORK, "J") &&
                it.returnType == "Lcom/android/volley/Cache\$Entry;"
        }
        layout(cache != null && listOf("media_metadata", "gallery_data", "media_id", "Could not load gallery").all { value ->
            original.any { it.stringValue() == value }
        }, "gallery request parser")
        url.resetBody(1, """
            invoke-static {p0}, $EXT->galleryUrl(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p0
            return-object p0
        """.trimIndent())
        // Replace the strict parser and its raw-response logger. Cache the canonical listing
        // so MultiImageActivity can still save/reopen its position; a failed refresh is uncached.
        parse.resetBody(6, """
            invoke-static {p1, p0}, $GALLERY->parseGallery(${NETWORK}Lcom/android/volley/Request;)$GALLERY_RESULT
            move-result-object v0
            iget-object v1, v0, $GALLERY_RESULT->error:$VOLLEY_ERROR
            if-eqz v1, :success
            invoke-static {v1}, Lcom/android/volley/Response;->error($VOLLEY_ERROR)Lcom/android/volley/Response;
            move-result-object v0
            return-object v0
            :success
            iget-object v1, v0, $GALLERY_RESULT->gallery:Lo8/b;
            iget-object v0, v0, $GALLERY_RESULT->response:$NETWORK
            if-nez v0, :cache
            const/4 v0, 0x0
            goto :ready
            :cache
            const-wide/32 v2, 0x36ee80
            invoke-static {v0, v2, v3}, $cache
            move-result-object v0
            :ready
            invoke-static {v1, v0}, Lcom/android/volley/Response;->success(Ljava/lang/Object;Lcom/android/volley/Cache${'$'}Entry;)Lcom/android/volley/Response;
            move-result-object v0
            return-object v0
        """.trimIndent())
    }
}

val fixSyncMoreComments = bytecodePatch(
    name = "Sync: load more comments in batches",
    description = "Experimental: batch-load hidden comments through the normal thread endpoint, retaining failed requests for retry. Each tap makes a bounded number of requests, shows what has loaded after about five seconds, follows Reddit's rate limits and stops when Sync cancels the load.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        val target = classes.singleOrNull { it.type == "Ly8/f;" && it.sourceFile == "OAuthCommentsMoreRequest.java" }
            ?: throw PatchException("Expected Sync OAuthCommentsMoreRequest was not found. This patch targets build 23033 only.")
        // The extension reports its extra requests to Sync's OAuthRateHelper and reads its
        // stored window, so the helper's static methods must have exactly these signatures.
        val rateHelper = classes.singleOrNull { it.type == "Ld9/d;" && it.sourceFile == "OAuthRateHelper.java" }
            ?: throw PatchException("Expected Sync OAuthRateHelper was not found. This patch targets build 23033 only.")
        for ((name, parameters, returns) in listOf(
            Triple("e", listOf(NETWORK, "Ljava/lang/String;"), "V"),
            Triple("b", emptyList(), "I"),
            Triple("c", emptyList(), "J"),
        )) {
            if (rateHelper.methods.none {
                    it.name == name && it.parameterTypes == parameters && it.returnType == returns &&
                        AccessFlags.STATIC.isSet(it.accessFlags) && AccessFlags.PUBLIC.isSet(it.accessFlags)
                }) throw PatchException("Sync OAuthRateHelper.$name has an unexpected signature.")
        }
        val clazz = proxy(target).mutableClass
        val parentField = "${clazz.type}->patch_continuationParent:Ljava/lang/String;"
        clazz.fields.add(MutableField(ImmutableField(clazz.type, "patch_continuationParent", "Ljava/lang/String;",
            AccessFlags.PRIVATE.value, null, emptySet(), emptySet())))
        val setter = MutableMethod(ImmutableMethod(clazz.type, "patch_setContinuationParent",
            listOf(com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter("Ljava/lang/String;", null, null)),
            "V", AccessFlags.PUBLIC.value, emptySet(), emptySet(), null))
        setter.resetBody(2, """
            iput-object p1, p0, $parentField
            return-void
        """.trimIndent())
        clazz.methods.add(setter)
        clazz.addOverride("getMethod", "I", 2, """
            const/4 v0, 0x0
            return v0
        """.trimIndent())
        clazz.addOverride("getUrl", "Ljava/lang/String;", 3, """
            invoke-super {p0}, Lcom/android/volley/Request;->getUrl()Ljava/lang/String;
            move-result-object v0
            invoke-super {p0}, Lx8/a;->getParams()Ljava/util/Map;
            move-result-object v1
            invoke-static {v0, v1}, $BATCH->getUrl(Ljava/lang/String;Ljava/util/Map;)Ljava/lang/String;
            move-result-object v0
            return-object v0
        """.trimIndent())
        val adapter = MutableMethod(ImmutableMethod(clazz.type, "patch_getMoreChildrenResponse",
            listOf(com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter(NETWORK, null, null)),
            NETWORK, AccessFlags.PUBLIC.value, emptySet(), emptySet(), null))
        // Passing the request itself lets the bounded fetcher stop when Sync cancels
        // it, and read Sync's refreshed headers once after a 401.
        adapter.resetBody(8, """
            move-object v0, p1
            invoke-super {p0}, Lcom/android/volley/Request;->getUrl()Ljava/lang/String;
            move-result-object v1
            invoke-super {p0}, Lx8/a;->getParams()Ljava/util/Map;
            move-result-object v2
            invoke-super {p0}, Lx8/a;->getHeaders()Ljava/util/Map;
            move-result-object v3
            iget-object v4, p0, $parentField
            move-object v5, p0
            invoke-static/range {v0 .. v5}, $BATCH->getMoreChildrenResponse(${NETWORK}Ljava/lang/String;Ljava/util/Map;Ljava/util/Map;Ljava/lang/String;Lcom/android/volley/Request;)$NETWORK
            move-result-object v0
            return-object v0
        """.trimIndent())
        clazz.methods.add(adapter)
        val parse = clazz.methods.single { it.name == "parseNetworkResponse" && it.parameterTypes == listOf(NETWORK) }
        parse.addInstructions(0, """
            invoke-virtual/range {p0 .. p1}, ${clazz.type}->patch_getMoreChildrenResponse($NETWORK)$NETWORK
            move-result-object p1
        """.trimIndent())

        val presenter = classes.singleOrNull { it.type == "Lya/d;" && it.sourceFile == "CommentsPresenterImpl.java" }
            ?: throw PatchException("Expected Sync comments presenter was not found.")
        val load = proxy(presenter).mutableClass.methods.single {
            it.name == "V" && it.parameterTypes == listOf("Lxa/d;") && it.returnType == "V"
        }
        // Preserve the original enqueue flow, capturing the clicked row's parent
        // before the compiler reuses its parameter register for the main post.
        val successCallback = "Lya/d\$e;"
        val failureCallback = "Lya/d\$f;"
        val requestConstructor = "(Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;IILjava/lang/String;Lcom/android/volley/Response\$Listener;Lcom/android/volley/Response\$ErrorListener;)V"
        load.resetBody(15, """
            new-instance v0, Ljava/lang/StringBuilder;
            invoke-direct {v0}, Ljava/lang/StringBuilder;-><init>()V
            const-string v1, "Requesting more: "
            invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;
            invoke-virtual {p1}, Lxa/d;->U()Ljava/lang/String;
            move-result-object v1
            invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;
            invoke-virtual {v0}, Ljava/lang/StringBuilder;->toString()Ljava/lang/String;
            move-result-object v0
            const-string v1, "CommentsPresenterImpl"
            invoke-static {v1, v0}, Lwc/i;->f(Ljava/lang/String;Ljava/lang/String;)V
            invoke-virtual {p0}, Lya/d;->K0()V
            invoke-virtual {p0}, Lya/d;->J0()V
            iget-object v0, p0, Lya/d;->b:Lza/b;
            invoke-interface {v0}, Lza/b;->I()V
            new-instance v0, Ly8/f;
            iget-object v2, p0, Lya/d;->a:Landroid/content/Context;
            iget-object v1, p0, Lya/d;->c:Ljava/lang/String;
            iget-object v3, p0, Lya/d;->d:Ljava/lang/String;
            invoke-static {v1, v3}, Lt7/l;->a(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v3
            iget-object v4, p0, Lya/d;->c:Ljava/lang/String;
            invoke-virtual {p1}, Lxa/d;->U()Ljava/lang/String;
            move-result-object v5
            invoke-virtual {p1}, Lxa/d;->u()Ljava/lang/String;
            move-result-object v6
            invoke-virtual {p1}, Lxa/d;->l0()I
            move-result v7
            invoke-virtual {p1}, Lxa/d;->d0()I
            move-result v8
            invoke-virtual {p1}, Lxa/d;->t0()Ljava/lang/String;
            move-result-object v12
            invoke-virtual {p0}, Lya/d;->e0()Lxa/d;
            move-result-object p1
            invoke-virtual {p1}, Lxa/d;->X0()Ljava/lang/String;
            move-result-object v9
            new-instance v10, $successCallback
            invoke-direct {v10, p0}, $successCallback-><init>(Lya/d;)V
            new-instance v11, $failureCallback
            invoke-direct {v11, p0}, $failureCallback-><init>(Lya/d;)V
            move-object v1, v0
            invoke-direct/range {v1 .. v11}, Ly8/f;-><init>$requestConstructor
            invoke-virtual {v0, v12}, Ly8/f;->patch_setContinuationParent(Ljava/lang/String;)V
            iput-object v0, p0, Lya/d;->u:Ly8/f;
            iget-object p1, p0, Lya/d;->a:Landroid/content/Context;
            invoke-static {p1, v0}, Lm8/a;->c(Landroid/content/Context;Lx8/a;)V
            return-void
        """.trimIndent())
        val candidates = classes.flatMap { c -> c.methods.map { c to it } }.filter { (_, m) ->
            m.name == "onErrorResponse" && m.parameterTypes == listOf(VOLLEY_ERROR) &&
                m.implementation?.instructions?.any { instruction ->
                    ((instruction as? ReferenceInstruction)?.reference as? StringReference)?.string == "Error loading more comments"
                } == true
        }
        if (candidates.size != 1) throw PatchException("Expected one more-comments error handler, found ${candidates.size}.")
        val (errorClass, errorMethod) = candidates.single()
        val mutableError = proxy(errorClass).mutableClass.methods.single {
            it.name == errorMethod.name && it.parameterTypes == errorMethod.parameterTypes
        }
        // The original callback reuses its error argument register immediately.
        // Rebuild the small callback so the error is read before that register is reused.
        val references = mutableError.implementation!!.instructions.mapNotNull {
            (it as? ReferenceInstruction)?.reference
        }
        val fields = references.filterIsInstance<FieldReference>().distinctBy { it.toString() }
        val outer = fields.single { it.definingClass == errorClass.type }
        val loading = fields.single { it.type == "Ly8/f;" }
        val context = fields.single { it.type == "Landroid/content/Context;" }
        val view = fields.single { it.type == "Lza/b;" }
        val calls = references.filterIsInstance<MethodReference>()
        val toast = calls.single { it.parameterTypes == listOf("Landroid/content/Context;", "Ljava/lang/String;") }
        val complete = calls.single { it.definingClass == "Lza/b;" }
        mutableError.resetBody(4, """
            iget-object v0, p0, $outer
            const/4 v1, 0x0
            iput-object v1, v0, $loading
            iget-object v1, v0, $context
            invoke-static {v1, p1}, $EXT->showCommentsError(Landroid/content/Context;$VOLLEY_ERROR)V
            iget-object v0, v0, $view
            invoke-interface {v0}, $complete
            return-void
        """.trimIndent())
    }
}

private const val SETTINGS = "Lcom/laurencedawson/reddit_sync/singleton/SettingsSingleton;"
private const val SETTINGS_VALUES = "Lcom/laurencedawson/reddit_sync/singleton/SettingsSingleton\$Settings;"

internal fun Instruction.stringValue(): String? =
    ((this as? ReferenceInstruction)?.reference as? StringReference)?.string

internal fun Instruction.methodRef(): MethodReference? =
    (this as? ReferenceInstruction)?.reference as? MethodReference

internal fun Instruction.registerA(): Int? = (this as? OneRegisterInstruction)?.registerA

private fun Instruction.branchTarget(): Instruction =
    (this as BuilderOffsetInstruction).target.location.instruction
        ?: throw PatchException("Unsupported comment media branch layout.")

internal fun List<BuilderInstruction>.singleIndex(what: String, predicate: (Int) -> Boolean): Int {
    val matches = indices.filter(predicate)
    if (matches.size != 1) throw PatchException("Expected one $what in Sync 23033, found ${matches.size}.")
    return matches.single()
}

internal fun layout(valid: Boolean, what: String) {
    if (!valid) throw PatchException("Unsupported $what layout. This patch targets Sync build 23033 only.")
}

val preserveSyncMarkdownLiterals = bytecodePatch(
    name = "Sync: preserve literal Markdown replacements",
    description = "Preserve dollar signs and backslashes in fenced code, spoiler links and emote URLs without treating content as regex replacement groups.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun target(type: String, source: String) = proxy(classes.singleOrNull {
            it.type == type && it.sourceFile == source
        } ?: throw PatchException("Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        val helper = target("Ld7/f;", "RedditHelper.java")
        val parser = target("Lc9/c;", "PostParserHelper.java")
        val code = helper.methods.singleOrNull {
            it.name == "e" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == "Ljava/lang/String;"
        } ?: throw PatchException("Unsupported Sync fenced-code method.")
        val spoilers = helper.methods.singleOrNull {
            it.name == "g" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == "Ljava/lang/String;"
        } ?: throw PatchException("Unsupported Sync spoiler-link method.")
        val posts = parser.methods.singleOrNull {
            it.name == "a" && it.parameterTypes == listOf("Landroid/content/Context;", "I", "Lorg/json/JSONObject;",
                "Ljava/util/ArrayList;", "I", "Z", "Z", "Ljava/lang/String;") && it.returnType == "V"
        } ?: throw PatchException("Unsupported Sync post parser.")
        val methods = listOf(code, spoilers, posts)
        if (methods.any { m -> m.implementation?.instructions?.any { it.methodRef()?.definingClass == MARKDOWN } == true }) {
            throw PatchException("Literal Markdown patch is already installed.")
        }
        val append = "Ljava/util/regex/Matcher;->appendReplacement(Ljava/lang/StringBuffer;Ljava/lang/String;)Ljava/util/regex/Matcher;"
        val replace = "Ljava/lang/String;->replaceAll(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"
        val quote = "Ljava/util/regex/Pattern;->quote(Ljava/lang/String;)Ljava/lang/String;"
        // Validate every site before editing. Replace the invoke itself so branch targets,
        // try ranges, register counts and move-result consumers keep their original positions.
        fun appendSites(method: MutableMethod, count: Int): List<Int> {
            val sites = method.implementation!!.instructions.indices.filter {
                method.implementation!!.instructions[it].methodRef()?.toString() == append
            }
            layout(sites.size == count, "literal Markdown appendReplacement")
            return sites
        }
        val codeSites = appendSites(code, 1)
        val spoilerSites = appendSites(spoilers, 3)
        val instructions = posts.implementation!!.instructions
        val emoteSites = instructions.indices.filter { instructions[it].methodRef()?.toString() == quote }.map { index ->
            layout(index + 2 < instructions.size && instructions[index].opcode == Opcode.INVOKE_STATIC &&
                instructions[index + 1].opcode == Opcode.MOVE_RESULT_OBJECT &&
                instructions[index + 2].methodRef()?.toString() == replace &&
                (instructions[index + 2] as? FiveRegisterInstruction)?.registerD == instructions[index + 1].registerA(),
                "emote literal search")
            index + 2
        }
        layout(emoteSites.size == 2 && instructions.any { it.stringValue() == "emote|" }, "emote replacements")
        val edits = listOf(Triple(code, codeSites, "$MARKDOWN->appendReplacement(Ljava/util/regex/Matcher;Ljava/lang/StringBuffer;Ljava/lang/String;)Ljava/util/regex/Matcher;"),
            Triple(spoilers, spoilerSites, "$MARKDOWN->appendReplacement(Ljava/util/regex/Matcher;Ljava/lang/StringBuffer;Ljava/lang/String;)Ljava/util/regex/Matcher;"),
            Triple(posts, emoteSites, "$MARKDOWN->replaceAll(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"))
        for ((method, sites, _) in edits) for (index in sites) {
            val invoke = method.implementation!!.instructions[index]
            layout(invoke.opcode == Opcode.INVOKE_VIRTUAL && (invoke as? FiveRegisterInstruction)?.registerCount == 3,
                "literal replacement invoke")
        }
        for ((method, sites, destination) in edits) for (index in sites) {
            val invoke = method.implementation!!.instructions[index] as FiveRegisterInstruction
            method.replaceInstruction(index, "invoke-static {v${invoke.registerC}, v${invoke.registerD}, v${invoke.registerE}}, $destination")
        }
    }
}

private fun inlineImageParser(parser: MutableClassDef): MutableMethod =
    parser.methods.singleOrNull {
        it.name == "a" && it.returnType == "V" && it.parameterTypes == listOf(
            "Landroid/content/Context;", "I", "Lorg/json/JSONObject;", "Ljava/util/ArrayList;",
            "I", "Z", "Z", "Ljava/lang/String;")
    } ?: throw PatchException("Unsupported comment image parser method.")

/** Capture dimensions for both text posts and comments, including URLs without a height. */
@Throws(PatchException::class)
fun captureSyncInlineImageMetadata(parser: MutableClassDef) {
    val parse = inlineImageParser(parser)
    val code = parse.implementation!!.instructions
    if (code.any { it.methodRef()?.let { ref -> ref.definingClass == MEDIA && ref.name == "rememberItemMetadata" } == true }) {
        throw PatchException("Inline image metadata capture is already installed.")
    }
    val itemRegister = parse.implementation!!.registerCount - parse.parameterTypes.size + 2
    layout(AccessFlags.STATIC.isSet(parse.accessFlags) && code.take(5).any {
        it.opcode == Opcode.MOVE_OBJECT_FROM16 && (it as TwoRegisterInstruction).registerA == 2 &&
            it.registerB == itemRegister
    }, "inline image parser item parameter")
    // p2 is the item's data object in Sync 23033, not a listing/thing wrapper. The original
    // comment-only read never runs for selftext posts. No scratch registers or URL changes.
    parse.addInstructions(0, "invoke-static/range {p2 .. p2}, $MEDIA->rememberItemMetadata(Lorg/json/JSONObject;)V")
}

/** Keep the signed source URL when Sync prepares comment image links for its renderer. */
@Throws(PatchException::class)
fun preserveSyncCommentImageUrls(parser: MutableClassDef) {
    val parse = inlineImageParser(parser)
    val code = parse.implementation!!.instructions
    val height = code.singleIndex("comment image height suffix") { code[it].stringValue() == "&height=" }
    fun call(index: Int, name: String, parameters: List<String>, registers: List<Int>): Boolean {
        val instruction = code.getOrNull(index) ?: return false
        val ref = instruction.methodRef() ?: return false
        val args = instruction as? FiveRegisterInstruction ?: return false
        return instruction.opcode == Opcode.INVOKE_VIRTUAL && ref.name == name &&
            ref.parameterTypes == parameters && args.registerCount == registers.size &&
            listOf(args.registerC, args.registerD, args.registerE).take(registers.size) == registers
    }
    layout(height >= 3 && height + 6 < code.size && code[height].registerA() == 9 &&
        code[height - 3].opcode == Opcode.NEW_INSTANCE && code[height - 3].registerA() == 4 &&
        call(height - 1, "append", listOf("Ljava/lang/String;"), listOf(4, 0)) &&
        call(height + 1, "append", listOf("Ljava/lang/String;"), listOf(4, 9)) &&
        call(height + 2, "append", listOf("I"), listOf(4, 1)) &&
        call(height + 3, "toString", emptyList(), listOf(4)) &&
        call(height + 5, "replace", listOf("Ljava/lang/CharSequence;", "Ljava/lang/CharSequence;"), listOf(14, 0, 1)) &&
        code[height + 6].opcode == Opcode.MOVE_RESULT_OBJECT && code[height + 6].registerA() == 14 &&
        (height - 1..height + 3).filter { it != height }.all {
            code[it].methodRef()?.definingClass == "Ljava/lang/StringBuilder;"
        } && code[height + 5].methodRef()?.definingClass == "Ljava/lang/String;", "comment image height suffix")
    val result = code[height + 4]
    if (result.opcode == Opcode.MOVE_OBJECT && result.registerA() == 1 &&
        (result as TwoRegisterInstruction).registerB == 0) {
        throw PatchException("Comment image URL preservation is already installed.")
    }
    layout(result.opcode == Opcode.MOVE_RESULT_OBJECT && result.registerA() == 1, "comment image height result")
    // Sync appends &height=<metadata y> to a signed CDN URL, which Reddit rejects with 403.
    // Reuse the source URL as the replacement instead. Keep instruction widths, branches and
    // try blocks unchanged; rememberMetadata already supplies the renderer's dimensions.
    parse.replaceInstruction(height + 4, "move-object v1, v0")
}

@Throws(PatchException::class)
fun installInlineFailure(span: MutableClassDef) {
    val drawable = "Landroid/graphics/drawable/Drawable;"
    val failure = span.methods.singleOrNull {
        it.name == "f" && it.parameterTypes == listOf(drawable) && it.returnType == "V" &&
            !AccessFlags.STATIC.isSet(it.accessFlags)
    } ?: throw PatchException("Unsupported inline image failure method")
    val code = failure.implementation!!.instructions
    val fields = span.fields.map { "${it.name}:${it.type}" }
    layout(span.type == "Lnb/c;" && span.sourceFile == "EmoteImageSpan.java" &&
        fields.containsAll(listOf("c:Ljava/lang/ref/WeakReference;", "s:I", "t:I")) &&
        code.any { it.stringValue() == "Load failed: " } &&
        listOf("o($drawable)V", "l()V", "d()V").all { signature ->
            code.any { it.methodRef()?.toString() == "Lnb/c;->$signature" }
        }, "inline image failure")
    val ready = span.methods.singleOrNull {
        it.name == "n" && it.parameterTypes == listOf(drawable, "Lv3/d;") && it.returnType == "V" &&
            !AccessFlags.STATIC.isSet(it.accessFlags) && it.implementation?.registerCount == 4 &&
            it.implementation!!.instructions.any { i -> i.methodRef()?.toString() == "Lnb/c;->o($drawable)V" }
    } ?: throw PatchException("Unsupported inline image success method")
    ready.addInstructionsWithLabels(0, """
        iget-object v0, p0, Lnb/c;->c:Ljava/lang/ref/WeakReference;
        invoke-static {p0, v0}, Lapp/revanced/extension/synccompat/InlineMediaFallback;->current(Ljava/lang/Object;Ljava/lang/ref/WeakReference;)Z
        move-result v0
        if-nez v0, :current
        return-void
    """.trimIndent(), ExternalLabel("current", ready.implementation!!.instructions.first()))
    failure.resetBody(5, """
        iget-object v0, p0, Lnb/c;->c:Ljava/lang/ref/WeakReference;
        iget v1, p0, Lnb/c;->s:I
        iget v2, p0, Lnb/c;->t:I
        invoke-static {p0, v0, v1, v2}, Lapp/revanced/extension/synccompat/InlineMediaFallback;->failed(Ljava/lang/Object;Ljava/lang/ref/WeakReference;II)$drawable
        move-result-object v0
        invoke-virtual {p0, v0}, Lnb/c;->o($drawable)V
        invoke-direct {p0}, Lnb/c;->l()V
        if-nez v0, :done
        invoke-direct {p0}, Lnb/c;->d()V
        :done
        return-void
    """.trimIndent())
}

private val inlineMediaFailure = bytecodePatch {
    dependsOn(extensionPatch)
    apply {
        val target = classes.singleOrNull { it.type == "Lnb/c;" }
            ?: throw PatchException("Missing Sync inline image span")
        layout(classes.any { it.type == CUSTOM_URL_SPAN && it.sourceFile == "CustomUrlSpan.java" &&
            it.methods.any { m -> m.name == "onClick" && m.parameterTypes == listOf("Landroid/view/View;") } },
            "inline media tap target")
        installInlineFailure(proxy(target).mutableClass)
    }
}

val improveSyncCommentMedia = bytecodePatch(
    name = "Sync: improve inline comment media",
    description = "Size Reddit comment pictures from URL parameters in any order or from media_metadata, preserving aspect ratio, reply width and signed links; draw Giphy links inline from media_metadata; inline WebP and other parsed picture formats; keep malformed Giphy markers usable.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(inlineMediaFailure)
    apply {
        val target = classes.singleOrNull { it.type == "Lnc/d;" && it.sourceFile == "SyncHtmlToSpannedConverter.java" }
            ?: throw PatchException("Expected Sync comment HTML converter was not found. This patch targets build 23033 only.")
        val converter = proxy(target).mutableClass
        fun method(name: String, parameters: List<String>): MutableMethod =
            converter.methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == "V" }
                ?: throw PatchException("Unsupported comment HTML converter method: $name")
        val link = method("e", listOf("Loc/c;", "Lnc/a;", "Lnc/b;"))
        val image = method("y", listOf("Loc/c;", "Lorg/xml/sax/Attributes;"))
        if (link.implementation!!.instructions.any { it.methodRef()?.definingClass == MEDIA }) {
            throw PatchException("Comment media patch is already installed.")
        }

        // Register roles below are fixed by build 23033 and checked before any change:
        // v0 = link span, v2 = href, v6 = object replacement character, v7/v8/v9 = 2/0/1.
        run {
            val code = link.implementation!!.instructions
            layout(code.any {
                it.opcode == Opcode.IGET_OBJECT && it.registerA() == 2 &&
                    ((it as ReferenceInstruction).reference as FieldReference).let { f -> f.definingClass == "Lnc/d\$h;" && f.name == "a" }
            }, "comment link URL")
            val tenor = code.singleIndex("Tenor inline check") { code[it].stringValue() == "tenor.com" }
            layout(code[tenor].registerA() == 5 && code[tenor + 1].methodRef()?.name == "contains" &&
                code[tenor + 2].opcode == Opcode.MOVE_RESULT && code[tenor + 2].registerA() == 5 &&
                code[tenor + 3].opcode == Opcode.IF_EQZ && code[tenor + 3].registerA() == 5, "inline image gate")
            // Add parsed picture formats (WebP, format=, media_metadata MIME) to Sync's own decision,
            // which still requires its inline-preview preference and comment context.
            link.addInstructions(tenor + 3, """
                invoke-static {v2, v5}, $MEDIA->inlineImageOr(Ljava/lang/String;Z)Z
                move-result v5
            """.trimIndent())
        }
        run {
            val code = link.implementation!!.instructions
            val preview = code.singleIndex("preview image branch") { code[it].stringValue() == "preview.redd.it" }
            layout(code[preview].registerA() == 4 && code[preview + 1].methodRef()?.name == "contains" &&
                code[preview + 2].opcode == Opcode.MOVE_RESULT && code[preview + 3].opcode == Opcode.CONST_HIGH16 &&
                code[preview + 3].registerA() == 5 && code[preview + 4].opcode == Opcode.IF_EQZ &&
                code[preview + 4].registerA() == 4, "preview image branch")
            fun constant(register: Int, value: Int) = code.subList(0, preview).any {
                it.opcode == Opcode.CONST_4 && it.registerA() == register && (it as NarrowLiteralInstruction).narrowLiteral == value
            }
            layout(constant(7, 2) && constant(8, 0) && constant(9, 1) &&
                code.subList(0, preview).any { it.registerA() == 6 && it.stringValue() == "￼" }, "preview image registers")
            val fallback = code[preview + 4].branchTarget()
            layout(fallback.methodRef()?.let { it.definingClass == SETTINGS && it.name == "x" } == true, "comment link fallback")
            // Replace the old preview branch (integer parsing and "&height" slicing) with a parsed,
            // validated size. Giphy links sized by media_metadata draw inline when animated images
            // are enabled. Unknown sizes take Sync's normal link, preview card and inline-preview path.
            // The span draws displayUrl (Reddit's Giphy rendition) while the tap target stays the link.
            link.addInstructionsWithLabels(preview + 4, """
                invoke-static {}, $SETTINGS->x()$SETTINGS_VALUES
                move-result-object v4
                iget-boolean v10, v4, $SETTINGS_VALUES->commentsAnimatedImages:Z
                iget-boolean v4, v4, $SETTINGS_VALUES->inlineImagePreviews:Z
                if-eqz v4, :fallback
                iget v4, p1, Lnc/a;->e:I
                invoke-static {v2, v4, v10}, $MEDIA->inlineImageSize(Ljava/lang/String;IZ)[I
                move-result-object v4
                if-eqz v4, :fallback
                invoke-static {v2}, $MEDIA->displayUrl(Ljava/lang/String;)Ljava/lang/String;
                move-result-object v3
                invoke-virtual {p0, v0}, Loc/c;->r(Loc/c${'$'}a;)Ljava/lang/String;
                invoke-virtual {p0, v0}, Loc/c;->q(Loc/c${'$'}a;)V
                aget v10, v4, v8
                aget v11, v4, v9
                new-array v4, v7, [Ljava/lang/Object;
                new-instance v1, Lnb/c;
                invoke-direct {v1, v3, v10, v11}, Lnb/c;-><init>(Ljava/lang/String;II)V
                aput-object v1, v4, v8
                new-instance v1, Lmb/d;
                invoke-direct {v1, v2}, Lmb/d;-><init>(Ljava/lang/String;)V
                aput-object v1, v4, v9
                invoke-virtual {p0, v6, v4}, Loc/c;->c(Ljava/lang/String;[Ljava/lang/Object;)V
                return-void
            """.trimIndent(), ExternalLabel("fallback", fallback))
        }
        run {
            val code = image.implementation!!.instructions
            val giphy = code.indexOfFirst { it.methodRef()?.let { m -> m.definingClass == "Lnc/d;" && m.name == "a" } == true }
            layout(giphy >= 0 && code[giphy + 1].opcode in setOf(Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32), "Giphy image")
            val end = code[giphy + 1].branchTarget()
            layout(end.opcode == Opcode.RETURN_VOID, "Giphy image end")
            val sized = code.singleIndex("sized Giphy check") {
                it + 2 < code.size && code[it].opcode == Opcode.ARRAY_LENGTH &&
                    (code[it] as TwoRegisterInstruction).registerB == 0 &&
                    code[it + 1].opcode == Opcode.CONST_4 && (code[it + 1] as NarrowLiteralInstruction).narrowLiteral == 3 &&
                    code[it + 1].registerA() == 1 && code[it + 2].opcode == Opcode.IF_NE
            }
            // id|width|height markers with missing or non-numeric sizes used to throw from
            // Integer.parseInt; show them through Sync's unsized Giphy path instead.
            image.addInstructionsWithLabels(sized + 1, """
                invoke-static {v0}, $MEDIA->hasGiphySize([Ljava/lang/String;)Z
                move-result v1
                if-nez v1, :sized
                const/4 v1, 0x0
                aget-object v1, v0, v1
                invoke-static {p0, v1}, Lnc/d;->a(Loc/c;Ljava/lang/String;)V
                goto/16 :end
                :sized
                nop
            """.trimIndent(), ExternalLabel("end", end))
        }

        // Reddit comment GIFs arrive as ![gif](giphy|ID). Sync renders that as an img tag and draws
        // a 100px-tall 100.gif preview in nc.d.a, whose static handler has no reply width. Record
        // the converter's width just before the img handler, then draw full size once the size is known.
        val start = method("q", listOf("Ljava/lang/String;", "Lorg/xml/sax/Attributes;"))
        run {
            val code = start.implementation!!.instructions
            val img = code.singleIndex("img tag handler call") { i ->
                code[i].methodRef()?.let { it.definingClass == "Lnc/d;" && it.name == "y" } == true
            }
            layout(img > 0 && code[img - 1].opcode == Opcode.IGET_OBJECT &&
                ((code[img - 1] as ReferenceInstruction).reference as FieldReference).name == "c", "img tag handler call")
            start.addInstructions(img, """
                iget-object v0, p0, Lnc/d;->d:Lnc/a;
                iget v0, v0, Lnc/a;->e:I
                invoke-static {v0}, $MEDIA->setImageWidth(I)V
            """.trimIndent())
        }
        val giphyMarker = converter.methods.singleOrNull {
            it.name == "a" && it.parameterTypes == listOf("Loc/c;", "Ljava/lang/String;") && it.returnType == "V"
        } ?: throw PatchException("Unsupported comment HTML converter method: a")
        run {
            val code = giphyMarker.implementation!!.instructions
            layout(code.firstOrNull()?.opcode == Opcode.NEW_INSTANCE &&
                code.any { it.stringValue() == "https://media.giphy.com/media/" } &&
                code.any { it.stringValue() == "/100.gif" }, "unsized Giphy marker")
            giphyMarker.addInstructionsWithLabels(0, """
                invoke-static {p1}, $MEDIA->giphyInlineSize(Ljava/lang/String;)[I
                move-result-object v0
                if-eqz v0, :preview
                invoke-static {p1}, $MEDIA->giphyDisplayUrl(Ljava/lang/String;)Ljava/lang/String;
                move-result-object p1
                const/4 v1, 0x0
                aget v1, v0, v1
                const/4 v2, 0x1
                aget v2, v0, v2
                new-instance v0, Lnb/c;
                invoke-direct {v0, p1, v1, v2}, Lnb/c;-><init>(Ljava/lang/String;II)V
                const/4 v1, 0x2
                new-array v1, v1, [Ljava/lang/Object;
                const/4 v2, 0x0
                aput-object v0, v1, v2
                new-instance v0, Lmb/d;
                invoke-direct {v0, p1}, Lmb/d;-><init>(Ljava/lang/String;)V
                const/4 v2, 0x1
                aput-object v0, v1, v2
                const-string v0, "￼"
                invoke-virtual {p0, v0, v1}, Loc/c;->c(Ljava/lang/String;[Ljava/lang/Object;)V
                const-string v0, "\n"
                invoke-virtual {p0, v0}, Loc/c;->b(Ljava/lang/CharSequence;)V
                return-void
                :preview
                nop
            """.trimIndent())
        }

        val parserTarget = classes.singleOrNull { it.type == "Lc9/c;" && it.sourceFile == "PostParserHelper.java" }
            ?: throw PatchException("Expected Sync PostParserHelper was not found.")
        val parser = proxy(parserTarget).mutableClass
        preserveSyncCommentImageUrls(parser)
        captureSyncInlineImageMetadata(parser)
    }
}

private const val VIDEO = "Lapp/revanced/extension/synccompat/CommentVideo;"

/**
 * Link router (y7.b.c). Reddit redirects reddit.com/link/POST/video/MEDIA/player to a
 * placeholder post, so the link is mapped to v.redd.it/MEDIA, which reaches Sync's own
 * "reddit video" route. Every other URL passes through unchanged. The hook always goes
 * first; "normalize Reddit links" places its own hook after it, whichever runs first.
 */
@Throws(PatchException::class)
fun installSyncCommentVideoLinkHook(helper: MutableClassDef) {
    val router = helper.methods.singleOrNull { m ->
        m.name == "c" && m.returnType == "Z" &&
            m.implementation?.instructions?.any { it.stringValue() == "Opening strange reddit video link" } == true
    } ?: throw PatchException("Unsupported Sync link router.")
    val routerCode = router.implementation!!.instructions
    if (routerCode.any { it.methodRef()?.definingClass == VIDEO }) throw PatchException("Comment video patch is already installed.")
    // Static method: p3 is the URL only when parameters 0-2 are single-register types.
    layout(AccessFlags.STATIC.isSet(router.accessFlags) && router.parameterTypes.size == 10 &&
        router.parameterTypes.take(4).map { it.toString() } ==
            listOf("Landroid/content/Context;", "[Lr0/d;", "Ljava/lang/String;", "Ljava/lang/String;") &&
        routerCode.any { it.stringValue() == "reddit.com/link/" } &&
        routerCode.any { it.stringValue() == "Was reddit video" }, "link router")
    router.addInstructions(0, """
        invoke-static {p3}, $VIDEO->tapUrl(Ljava/lang/String;)Ljava/lang/String;
        move-result-object p3
    """.trimIndent())
}

val showSyncCommentVideoPreviews = bytecodePatch(
    name = "Sync: show comment video previews",
    description = "Draw Reddit-hosted and Imgur MP4/gifv comment videos as a still frame with a play button within the reply width, and open reddit.com/link/.../video/... links in Sync's video viewer instead of a browser redirect to a missing post.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(inlineMediaFailure, fixSLinksPatch)
    apply {
        val helper = classes.singleOrNull { it.type == "Ly7/b;" && it.sourceFile == "LinkHelper.java" }
            ?: throw PatchException("Expected Sync LinkHelper was not found. This patch targets build 23033 only.")
        installSyncCommentVideoLinkHook(proxy(helper).mutableClass)

        // Comment link handler (nc.d.e). Register roles are fixed by build 23033 and checked:
        // p0 = builder, p1 = layout (reply width in e), v0 = link span, v2 = href,
        // v4 = "href starts with sync-settings", v6 = object replacement character, v7/v8/v9 = 2/0/1.
        val target = classes.singleOrNull { it.type == "Lnc/d;" && it.sourceFile == "SyncHtmlToSpannedConverter.java" }
            ?: throw PatchException("Expected Sync comment HTML converter was not found. This patch targets build 23033 only.")
        val link = proxy(target).mutableClass.methods.singleOrNull {
            it.name == "e" && it.parameterTypes == listOf("Loc/c;", "Lnc/a;", "Lnc/b;") && it.returnType == "V"
        } ?: throw PatchException("Unsupported comment HTML converter method: e")
        val code = link.implementation!!.instructions
        if (code.any { it.methodRef()?.definingClass == VIDEO }) throw PatchException("Comment video patch is already installed.")
        val settings = code.singleIndex("settings link check") { code[it].stringValue() == "sync-settings" }
        fun literal(i: Int, register: Int, value: Int) = code[i].opcode == Opcode.CONST_4 &&
            code[i].registerA() == register && (code[i] as NarrowLiteralInstruction).narrowLiteral == value
        layout(link.implementation!!.registerCount == 15 && settings + 8 < code.size &&
            code.subList(0, settings).any {
                it.opcode == Opcode.IGET_OBJECT && it.registerA() == 2 &&
                    ((it as ReferenceInstruction).reference as FieldReference).let { f -> f.definingClass == "Lnc/d\$h;" && f.name == "a" }
            } &&
            code[settings].registerA() == 4 &&
            code[settings + 1].methodRef()?.let { it.name == "startsWith" } == true &&
            (code[settings + 1] as FiveRegisterInstruction).let { it.registerCount == 2 && it.registerC == 2 && it.registerD == 4 } &&
            code[settings + 2].opcode == Opcode.MOVE_RESULT && code[settings + 2].registerA() == 4 &&
            code[settings + 3].registerA() == 5 && code[settings + 3].stringValue() == "\n\n" &&
            code[settings + 4].registerA() == 6 && code[settings + 4].stringValue() == "￼" &&
            literal(settings + 5, 7, 2) && literal(settings + 6, 8, 0) && literal(settings + 7, 9, 1) &&
            code[settings + 8].opcode == Opcode.IF_EQZ && code[settings + 8].registerA() == 4, "comment link handler")
        layout(code.subList(0, settings).let { start ->
            start.indices.any { i ->
                i + 1 < start.size && start[i].methodRef()?.let { it.definingClass == "Lnc/d;" && it.name == "i" } == true &&
                    start[i + 1].opcode == Opcode.MOVE_RESULT_OBJECT && start[i + 1].registerA() == 0
            }
        }, "comment link span")
        // Only v4 changes on the fall-through path. It is false there already: a video link
        // never starts with sync-settings, and a settings link skips the new code.
        link.addInstructionsWithLabels(settings + 8, """
            if-nez v4, :continue
            invoke-static {v2}, $VIDEO->isVideoLink(Ljava/lang/String;)Z
            move-result v4
            if-eqz v4, :continue
            iget v4, p1, Lnc/a;->e:I
            invoke-static {v2, v4}, $VIDEO->posterSize(Ljava/lang/String;I)[I
            move-result-object v4
            if-nez v4, :poster
            const/4 v4, 0x0
            goto :continue
            :poster
            aget v10, v4, v8
            aget v11, v4, v9
            invoke-static {v2, v10, v11}, $VIDEO->posterUrl(Ljava/lang/String;II)Ljava/lang/String;
            move-result-object v3
            invoke-virtual {p0, v0}, Loc/c;->r(Loc/c${'$'}a;)Ljava/lang/String;
            invoke-virtual {p0, v0}, Loc/c;->q(Loc/c${'$'}a;)V
            new-array v5, v7, [Ljava/lang/Object;
            new-instance v1, Lnb/c;
            invoke-direct {v1, v3, v10, v11}, Lnb/c;-><init>(Ljava/lang/String;II)V
            invoke-static {v1, v2, v10, v11}, $VIDEO->track(Ljava/lang/Object;Ljava/lang/String;II)V
            aput-object v1, v5, v8
            new-instance v1, Lmb/d;
            invoke-direct {v1, v2}, Lmb/d;-><init>(Ljava/lang/String;)V
            aput-object v1, v5, v9
            invoke-virtual {p0, v6, v5}, Loc/c;->c(Ljava/lang/String;[Ljava/lang/Object;)V
            return-void
            :continue
            nop
        """.trimIndent())

        // Inline image span (nb.c): add syncCompatLoad(path), which loads another file into an
        // existing span exactly as Sync's builder (oc.c.o) loads it, so a placeholder or poster
        // replaces what the span shows without waiting for Sync to redraw the comment.
        val builderTarget = classes.singleOrNull { it.type == "Loc/c;" && it.sourceFile == "SpannableTextViewStringBuilder.java" }
            ?: throw PatchException("Expected Sync span builder was not found. This patch targets build 23033 only.")
        val loader = proxy(builderTarget).mutableClass.methods.singleOrNull {
            it.name == "o" && it.parameterTypes.size == 1 && it.returnType == "V" &&
                it.implementation?.instructions?.any { i -> i.opcode == Opcode.INSTANCE_OF &&
                    (i as ReferenceInstruction).reference.toString() == "Lnb/c;" } == true
        } ?: throw PatchException("Unsupported Sync span loader.")
        val load = loader.implementation!!.instructions
        val k = load.singleIndex("inline image span load") {
            load[it].opcode == Opcode.INSTANCE_OF && (load[it] as ReferenceInstruction).reference.toString() == "Lnb/c;"
        }
        val expected = listOf(Opcode.INSTANCE_OF, Opcode.IF_EQZ, Opcode.CHECK_CAST, Opcode.INVOKE_VIRTUAL,
            Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT_OBJECT, Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT_OBJECT,
            Opcode.INVOKE_VIRTUAL, Opcode.MOVE_RESULT_OBJECT, Opcode.INVOKE_VIRTUAL, Opcode.MOVE_RESULT_OBJECT,
            Opcode.INVOKE_VIRTUAL, Opcode.MOVE_RESULT, Opcode.INVOKE_VIRTUAL, Opcode.MOVE_RESULT,
            Opcode.INVOKE_VIRTUAL, Opcode.MOVE_RESULT_OBJECT, Opcode.CHECK_CAST, Opcode.SGET_OBJECT,
            Opcode.INVOKE_VIRTUAL, Opcode.MOVE_RESULT_OBJECT, Opcode.CHECK_CAST, Opcode.NEW_INSTANCE,
            Opcode.CONST_16, Opcode.INVOKE_STATIC, Opcode.MOVE_RESULT, Opcode.INVOKE_DIRECT,
            Opcode.INVOKE_VIRTUAL, Opcode.MOVE_RESULT_OBJECT, Opcode.CHECK_CAST, Opcode.INVOKE_VIRTUAL)
        layout(k + expected.size <= load.size && expected.indices.all { load[k + it].opcode == expected[it] }, "inline image span load")
        fun ref(offset: Int) = (load[k + offset] as ReferenceInstruction).reference.toString()
        val span = "Lnb/c;"
        layout(load[k + 3].methodRef()?.let { it.definingClass == span && it.name == "p" } == true &&
            load[k + 8].methodRef()?.let { it.definingClass == span && it.name == "h" && it.returnType == "Ljava/lang/String;" } == true &&
            load[k + 12].methodRef()?.let { it.definingClass == span && it.name == "e" } == true &&
            load[k + 14].methodRef()?.let { it.definingClass == span && it.name == "e" } == true &&
            load[k + 10].methodRef()?.parameterTypes?.map { it.toString() } == listOf("Ljava/lang/String;") &&
            load[k + 31].methodRef()?.parameterTypes?.size == 1, "inline image span load calls")
        val radius = (load[k + 24] as NarrowLiteralInstruction).narrowLiteral
        val spanClass = proxy(classes.singleOrNull { it.type == span && it.sourceFile == "EmoteImageSpan.java" }
            ?: throw PatchException("Expected Sync inline image span was not found.")).mutableClass
        // CommentVideo.load preserves this binding across Glide's target-clear callback.
        layout(spanClass.fields.any { it.name == "c" && it.type == "Ljava/lang/ref/WeakReference;" } &&
            spanClass.methods.any { it.name == "p" && it.parameterTypes == listOf("Landroid/widget/TextView;") &&
                it.returnType == "V" }, "inline image span weak TextView binding")
        // Verified against nb.c's constructor, getSize and draw: s/t are the actual box metrics.
        val dimensions = listOf("s", "t").map { name ->
            spanClass.fields.singleOrNull { it.name == name && it.type == "I" && AccessFlags.FINAL.isSet(it.accessFlags) }
                ?: throw PatchException("Unsupported Sync image span dimension: $name")
        }
        val constructor = spanClass.methods.singleOrNull {
            it.name == "<init>" && it.parameterTypes == listOf("Ljava/lang/String;", "I", "I", "Z")
        } ?: throw PatchException("Unsupported Sync image span constructor.")
        val writes = constructor.implementation!!.instructions.filter { it.opcode == Opcode.IPUT }
        layout(writes.size == 2 && writes.indices.all { i ->
            val instruction = writes[i] as TwoRegisterInstruction
            instruction.registerA == i + 2 && instruction.registerB == 0 &&
                ((writes[i] as ReferenceInstruction).reference as FieldReference).name == dimensions[i].name
        }, "inline image span dimensions")
        dimensions.forEach { it.accessFlags = it.accessFlags and AccessFlags.FINAL.value.inv() }
        if (spanClass.methods.any { it.name == "syncCompatResize" }) throw PatchException("Comment video resize patch is already installed.")
        val resizeMethod = MutableMethod(ImmutableMethod(span, "syncCompatResize",
            listOf("I", "I").map { com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter(it, null, null) },
            "Z", AccessFlags.PUBLIC.value, emptySet(), emptySet(), null))
        resizeMethod.resetBody(4, """
            if-lez p1, :unchanged
            if-lez p2, :unchanged
            iget v0, p0, $span->s:I
            if-ne v0, p1, :resize
            iget v0, p0, $span->t:I
            if-eq v0, p2, :unchanged
            :resize
            iput p1, p0, $span->s:I
            iput p2, p0, $span->t:I
            const/4 v0, 0x1
            return v0
            :unchanged
            const/4 v0, 0x0
            return v0
        """.trimIndent())
        spanClass.methods.add(resizeMethod)
        if (spanClass.methods.any { it.name == "syncCompatLoad" }) throw PatchException("Comment video patch is already installed.")
        val loadMethod = MutableMethod(ImmutableMethod(span, "syncCompatLoad",
            listOf(com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter("Ljava/lang/String;", null, null)),
            "V", AccessFlags.PUBLIC.value, emptySet(), emptySet(), null))
        loadMethod.resetBody(6, """
            invoke-static {}, ${ref(4)}
            move-result-object v0
            invoke-static {v0}, ${ref(6)}
            move-result-object v0
            invoke-virtual {v0, p1}, ${ref(10)}
            move-result-object v0
            invoke-virtual {p0}, ${ref(12)}
            move-result v1
            invoke-virtual {v0, v1, v1}, ${ref(16)}
            move-result-object v0
            check-cast v0, ${ref(18)}
            sget-object v1, ${ref(19)}
            invoke-virtual {v0, v1}, ${ref(20)}
            move-result-object v0
            check-cast v0, ${ref(22)}
            new-instance v1, ${ref(23)}
            const/16 v2, $radius
            invoke-static {v2}, ${ref(25)}
            move-result v2
            invoke-direct {v1, v2}, ${ref(27)}
            invoke-virtual {v0, v1}, ${ref(28)}
            move-result-object v0
            check-cast v0, ${ref(30)}
            invoke-virtual {v0, p0}, ${ref(31)}
            return-void
        """.trimIndent())
        spanClass.methods.add(loadMethod)

        // Comment parser (c9.c): record video sizes and queue posters from media_metadata, so
        // the box is reserved and the poster is usually ready before the comment is drawn.
        val parserTarget = classes.singleOrNull { it.type == "Lc9/c;" && it.sourceFile == "PostParserHelper.java" }
            ?: throw PatchException("Expected Sync PostParserHelper was not found.")
        val parser = proxy(parserTarget).mutableClass
        val sites = parser.methods.flatMap { m ->
            val body = m.implementation?.instructions ?: return@flatMap emptyList()
            body.indices.filter { i ->
                body[i].stringValue() == "media_metadata" && i + 2 < body.size &&
                    body[i + 1].methodRef()?.name == "optJSONObject" && body[i + 2].opcode == Opcode.MOVE_RESULT_OBJECT &&
                    body.subList(maxOf(0, i - 8), i).any { it.stringValue() == "body" }
            }.map { m to it }
        }
        if (sites.size != 1) throw PatchException("Expected one comment media_metadata read, found ${sites.size}.")
        val (parse, index) = sites.single()
        val metadata = parse.implementation!!.instructions[index + 2].registerA()!!
        parse.addInstructions(index + 3,
            "invoke-static/range {v$metadata .. v$metadata}, $VIDEO->rememberMetadata(Lorg/json/JSONObject;)V")
    }
}

private const val AWARD = "Lo8/a;"
private const val POST = "Lxa/d;"
private const val AWARDS_VIEW = "Lcom/laurencedawson/reddit_sync/ui/views/text/spannable/children/image_components/awards/AwardsTextView;"
private const val SELECTION_ITEM = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/bottom/material_dialogs/base/AbstractSelectionDialogBottomSheet\$h;"
private const val SHEET_DISMISS = "Lcom/google/android/material/bottomsheet/BottomSheetDialogFragment;->x3()V"
private const val JSON_OBJECT = "Lorg/json/JSONObject;"

val handleSyncAwardData = bytecodePatch(
    name = "Sync: handle unavailable award data",
    description = "Treat missing or changed award metadata as optional: listings stay usable, the awards sheet loads from the item's comment page instead of /api/info, shows an accurate message for failed, empty or unavailable award data, and offers the item on reddit.com when Reddit doesn't list its awards.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        val model = classes.singleOrNull { it.type == AWARD && it.sourceFile == "Award.java" }
            ?: throw PatchException("Expected Sync Award model was not found. This patch targets build 23033 only.")
        layout(listOf("a" to "I", "b" to "Ljava/lang/String;", "c" to "Ljava/lang/String;",
            "q" to "Ljava/lang/String;", "r" to "Ljava/lang/String;").all { (name, type) ->
            model.fields.any { it.name == name && it.type == type && AccessFlags.PUBLIC.isSet(it.accessFlags) }
        } && model.methods.any { it.name == "<init>" && it.parameterTypes.isEmpty() }, "Award model")

        // Awards sheet lookup (y8.c). The original requested GET /api/info/?id=, threw on any
        // missing field and reported "Could not load gallery".
        val request = classes.singleOrNull { it.type == "Ly8/c;" && it.sourceFile == "OAuthAwardsRequest.java" }
            ?: throw PatchException("Expected Sync OAuthAwardsRequest was not found. This patch targets build 23033 only.")
        val requestClass = proxy(request).mutableClass
        val parse = requestClass.methods.singleOrNull {
            it.name == "parseNetworkResponse" && it.parameterTypes == listOf(NETWORK)
        } ?: throw PatchException("Unsupported awards request parser.")
        val original = parse.implementation!!.instructions
        if (original.any { it.methodRef()?.definingClass == AWARDS }) throw PatchException("Award data patch is already installed.")
        val cache = original.mapNotNull { it.methodRef() }.singleOrNull {
            it.definingClass == "Ld9/a;" && it.parameterTypes == listOf(NETWORK, "J") && it.returnType == "Lcom/android/volley/Cache\$Entry;"
        }
        layout(cache != null && original.any { it.stringValue() == "all_awardings" } &&
            original.any { it.stringValue() == "Could not load gallery" } &&
            original.any { it.opcode == Opcode.CONST_WIDE_32 }, "awards request parser")
        // Its URL builder, b("t3_" or "t1_", id), appended both to /api/info/?id= (issue #48).
        val lookupUrl = requestClass.methods.singleOrNull {
            it.name == "b" && it.parameterTypes == listOf("Ljava/lang/String;", "Ljava/lang/String;") &&
                it.returnType == "Ljava/lang/String;" && AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported awards request URL builder.")
        layout(lookupUrl.implementation!!.instructions.any { it.stringValue() == "https://oauth.reddit.com/api/info/?id=" },
            "awards request URL builder")
        // The comment sheet knows only the comment ID, so record its post where Sync opens the
        // sheet: AwardsTextView.H launches t9.g with Post.U() for a comment (kind 11).
        val view = classes.singleOrNull { it.type == AWARDS_VIEW && it.sourceFile == "AwardsTextView.java" }
            ?: throw PatchException("Expected Sync AwardsTextView was not found. This patch targets build 23033 only.")
        val viewClass = proxy(view).mutableClass
        val opener = viewClass.methods.singleOrNull {
            it.name == "H" && it.parameterTypes == listOf("Landroid/view/View;") && it.returnType == "V"
        } ?: throw PatchException("Unsupported awards sheet opener.")
        val openCode = opener.implementation!!.instructions
        val commentSheet = openCode.singleIndex("comment awards sheet launch") {
            openCode[it].opcode == Opcode.CONST_CLASS && (openCode[it] as ReferenceInstruction).reference.toString() == "Lt9/g;"
        }
        val launch = openCode.drop(commentSheet).take(12).mapNotNull { it.methodRef()?.toString() }
        layout(viewClass.fields.any { it.name == "E" && it.type == POST } && opener.implementation!!.registerCount >= 4 &&
            commentSheet > 0 && openCode[commentSheet - 1].opcode == Opcode.IF_NE &&
            openCode.none { it is BuilderOffsetInstruction && it.target.location.index == commentSheet } &&
            "$POST->U()Ljava/lang/String;" in launch &&
            "Ls9/g;->g(Ljava/lang/Class;Landroidx/fragment/app/FragmentManager;Ljava/lang/String;)V" in launch &&
            openCode.none { it.methodRef()?.definingClass == AWARDS }, "awards sheet opener")
        // Post.U() is the item's _id and Post.j0() its link_id (AutoValue_Post's column mapping).
        val post = classes.singleOrNull { it.type == POST && it.sourceFile == "Post.java" }
            ?: throw PatchException("Expected Sync Post model was not found. This patch targets build 23033 only.")
        val columns = classes.singleOrNull { it.type == "Lxa/c;" && it.sourceFile == "AutoValue_Post.java" }?.methods?.singleOrNull {
            it.name == "c1" && it.parameterTypes.isEmpty() && it.returnType == "Landroid/content/ContentValues;"
        }?.implementation?.instructions?.toList() ?: emptyList()
        fun column(getter: String): String? = columns.indexOfFirst {
            it.methodRef()?.let { call -> call.name == getter && call.parameterTypes.isEmpty() } == true
        }.takeIf { it >= 0 }?.let { index -> columns.drop(index).take(4).firstNotNullOfOrNull { it.stringValue() } }
        layout(listOf("U", "j0").all { name ->
            post.methods.any { it.name == name && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" }
        } && column("U") == "_id" && column("j0") == "link_id", "Post model")

        parse.resetBody(5, """
            invoke-virtual {p0}, Lcom/android/volley/Request;->getUrl()Ljava/lang/String;
            move-result-object v0
            invoke-static {p1, v0}, $AWARDS->parseAwards(${NETWORK}Ljava/lang/String;)$AWARDS_RESULT
            move-result-object v0
            iget-object v1, v0, $AWARDS_RESULT->error:$VOLLEY_ERROR
            if-eqz v1, :success
            invoke-static {v1}, Lcom/android/volley/Response;->error($VOLLEY_ERROR)Lcom/android/volley/Response;
            move-result-object p1
            return-object p1
            :success
            iget-object v0, v0, $AWARDS_RESULT->awards:[$AWARD
            const-wide/32 v1, 0x36ee80
            invoke-static {p1, v1, v2}, $cache
            move-result-object p1
            invoke-static {v0, p1}, Lcom/android/volley/Response;->success(Ljava/lang/Object;Lcom/android/volley/Cache${'$'}Entry;)Lcom/android/volley/Response;
            move-result-object p1
            return-object p1
        """.trimIndent())
        lookupUrl.resetBody(2, """
            invoke-static {p0, p1}, $AWARDS->awardsUrl(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
            move-result-object p0
            return-object p0
        """.trimIndent())
        // E is non-null here (H returned earlier otherwise); v0 and v1 are rewritten right after.
        opener.addInstructions(commentSheet, """
            iget-object v0, p0, $AWARDS_VIEW->E:$POST
            invoke-virtual {v0}, $POST->U()Ljava/lang/String;
            move-result-object v1
            invoke-virtual {v0}, $POST->j0()Ljava/lang/String;
            move-result-object v0
            invoke-static {v1, v0}, $AWARDS->rememberComment(Ljava/lang/String;Ljava/lang/String;)V
        """.trimIndent())

        // Post and comment awards sheets: accurate error text, and "Open on Reddit" rows.
        for ((type, source) in listOf("Lt9/g;" to "AwardsCommentAsyncSelectionDialogBottomSheet.java",
                                      "Lt9/i;" to "AwardsPostAsyncSelectionDialogBottomSheet.java")) {
            val target = classes.singleOrNull { it.type == type && it.sourceFile == source }
                ?: throw PatchException("Expected Sync $source was not found.")
            val sheet = proxy(target).mutableClass
            val error = sheet.methods.singleOrNull { m ->
                m.parameterTypes == listOf(VOLLEY_ERROR) && m.returnType == "V" &&
                    m.implementation?.instructions?.any { it.stringValue() == "Error loading awards" } == true
            } ?: throw PatchException("Unsupported awards sheet error handler in $source.")
            val calls = error.implementation!!.instructions.mapNotNull { it.methodRef() }
            val toast = calls.singleOrNull { it.definingClass == "Lgb/p;" }
            val ready = calls.singleOrNull { it.definingClass == "Ls9/f;" && it.name == "e4" && it.parameterTypes.isEmpty() }
            layout(toast != null && ready != null && calls.any { it.toString() == SHEET_DISMISS }, "awards sheet error handler")
            val show = when (toast!!.parameterTypes) {
                listOf("Landroid/content/Context;", "Ljava/lang/String;") -> """
                    invoke-virtual {p0}, Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;
                    move-result-object p1
                    invoke-static {p1, v0}, $toast
                """.trimIndent()
                listOf("Ljava/lang/String;") -> "invoke-static {v0}, $toast"
                else -> throw PatchException("Unsupported awards sheet toast in $source.")
            }
            // The original reuses its error register before reading it; read the message first.
            error.resetBody(3, """
                invoke-static {p1}, $AWARDS->errorMessage($VOLLEY_ERROR)Ljava/lang/String;
                move-result-object v0
                invoke-virtual {p0}, $ready
                move-result p1
                if-eqz p1, :done
                $show
                invoke-virtual {p0}, $SHEET_DISMISS
                :done
                return-void
            """.trimIndent())
            val select = sheet.methods.singleOrNull {
                it.name == "r0" && it.parameterTypes == listOf(SELECTION_ITEM) && it.returnType == "V"
            } ?: throw PatchException("Unsupported awards sheet selection handler in $source.")
            val code = select.implementation!!.instructions
            layout(select.implementation!!.registerCount >= 4 &&
                code.any { it.opcode == Opcode.CHECK_CAST && (it as ReferenceInstruction).reference.toString() == AWARD },
                "awards sheet selection handler")
            // Rows made by AwardCompat for unlisted awards open the item with Sync's own
            // "Open in browser" helper; real awards keep the award detail sheet.
            select.addInstructionsWithLabels(0, """
                iget-object v0, p1, $SELECTION_ITEM->c:Ljava/lang/Object;
                invoke-static {v0}, $AWARDS->handoffUrl(Ljava/lang/Object;)Ljava/lang/String;
                move-result-object v0
                if-eqz v0, :award
                invoke-virtual {p0}, Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;
                move-result-object v1
                invoke-static {v1, v0}, Ly7/a;->X(Landroid/content/Context;Ljava/lang/String;)V
                invoke-virtual {p0}, $SHEET_DISMISS
                return-void
                :award
                nop
            """.trimIndent())
        }

        // Listing parser (c9.c): award entries without icon arrays, or gildings that isn't an
        // object, threw from the post/comment parse.
        val parserTarget = classes.singleOrNull { it.type == "Lc9/c;" && it.sourceFile == "PostParserHelper.java" }
            ?: throw PatchException("Expected Sync PostParserHelper was not found.")
        val parser = proxy(parserTarget).mutableClass
        fun sites(key: String, call: String) = parser.methods.flatMap { m ->
            val code = m.implementation?.instructions ?: return@flatMap emptyList()
            code.indices.filter { i ->
                code[i].stringValue() == key && i + 2 < code.size &&
                    code[i + 1].methodRef()?.let { it.definingClass == JSON_OBJECT && it.name == call } == true
            }.map { m to it }
        }
        val gildings = sites("gildings", "has")
        if (gildings.size != 1) throw PatchException("Expected one gildings check, found ${gildings.size}.")
        run {
            val (method, index) = gildings.single()
            val code = method.implementation!!.instructions
            val invoke = code[index + 1] as FiveRegisterInstruction
            val key = code[index].registerA()!!
            layout(code[index + 2].opcode == Opcode.MOVE_RESULT && invoke.registerCount == 2 &&
                invoke.registerD == key && invoke.registerC < 16 && key < 16 &&
                (index + 3 until minOf(code.size, index + 8)).any { i ->
                    code[i].methodRef()?.let { it.name == "getJSONObject" } == true
                }, "gildings check")
            val result = code[index + 2].registerA()!!
            method.addInstructions(index + 3, """
                invoke-static {v${invoke.registerC}, v$key}, $AWARDS->hasObject(${JSON_OBJECT}Ljava/lang/String;)Z
                move-result v$result
            """.trimIndent())
        }
        val awardings = sites("all_awardings", "optJSONArray")
        if (awardings.size != 1) throw PatchException("Expected one listing all_awardings read, found ${awardings.size}.")
        run {
            val (method, index) = awardings.single()
            val code = method.implementation!!.instructions
            layout(code[index + 2].opcode == Opcode.MOVE_RESULT_OBJECT &&
                code.subList(index, minOf(code.size, index + 40)).any { it.stringValue() == "resized_static_icons" },
                "listing all_awardings read")
            val list = code[index + 2].registerA()!!
            method.addInstructions(index + 3, """
                invoke-static/range {v$list .. v$list}, $AWARDS->listingAwardings(Lorg/json/JSONArray;)Lorg/json/JSONArray;
                move-result-object v$list
            """.trimIndent())
        }
    }
}

private const val PROXY = "Lapp/revanced/extension/synccompat/MediaProxyCompat;"
private const val LISTENER = "Lcom/android/volley/Response\$Listener;"
private const val ERROR_LISTENER = "Lcom/android/volley/Response\$ErrorListener;"
private const val GLIDE_REQUEST = "Lcom/bumptech/glide/f;"

val replaceSyncMediaProxies = bytecodePatch(
    name = "Sync: replace legacy media proxies",
    description = "Resolve Imgur albums, gallery posts and album link-card thumbnails directly over HTTPS instead of the defunct images.syncforreddit.com and ap.syncforreddit.com proxies; resolve enhanced autoplay of RedGifs posts through Sync's RedGifs resolver; show link cards instead of proxy website previews, Gfycat thumbnails and web pages handed to the image decoder.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun target(type: String, source: String): MutableClassDef = proxy(
            classes.singleOrNull { it.type == type && it.sourceFile == source }
                ?: throw PatchException("Expected Sync $source was not found. This patch targets build 23033 only.")
        ).mutableClass
        fun MutableClassDef.method(name: String, parameters: List<String>, returns: String): MutableMethod =
            methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns }
                ?: throw PatchException("Unsupported Sync method $type->$name.")
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(owner: String, name: String) = code().any {
            it.methodRef()?.let { m -> m.definingClass == owner && m.name == name } == true
        }
        fun MutableMethod.hasString(value: String) = code().any { it.stringValue() == value }
        fun MutableMethod.requireUnpatched() {
            if (code().any { it.methodRef()?.definingClass == PROXY }) {
                throw PatchException("Media proxy patch is already installed.")
            }
        }

        // Imgur albums and gallery posts (s8.b): images.syncforreddit.com/a/<md5>/<id> becomes the
        // album's public embed page; its item list is adapted to the JSON shape parsed below.
        val album = target("Ls8/b;", "ImgurGalleryRequest.java")
        val albumUrl = album.method("a", listOf("Ljava/lang/String;"), "Ljava/lang/String;")
        val albumParse = album.method("parseNetworkResponse", listOf(NETWORK), "Lcom/android/volley/Response;")
        val albumError = album.method("parseNetworkError", listOf(VOLLEY_ERROR), VOLLEY_ERROR)
        listOf(albumUrl, albumParse, albumError).forEach { it.requireUnpatched() }
        layout(albumUrl.calls("Lg8/b;", "a") && albumParse.hasString("images") && albumParse.hasString("mp4") &&
            albumParse.hasString("description") && albumError.hasString("Unable to find an album with the id"), "Imgur album request")
        albumUrl.resetBody(1, """
            invoke-static {p0}, $PROXY->albumRequestUrl(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p0
            return-object p0
        """.trimIndent())
        albumParse.addInstructions(0, """
            invoke-static/range {p1 .. p1}, $PROXY->albumResponse($NETWORK)$NETWORK
            move-result-object p1
        """.trimIndent())
        // A missing album (HTTP 404) takes Sync's existing "single image" fallback below.
        albumError.addInstructions(0, """
            invoke-static/range {p1 .. p1}, $PROXY->albumError($VOLLEY_ERROR)$VOLLEY_ERROR
            move-result-object p1
        """.trimIndent())

        // Single Imgur items (s8.d), Sync's fallback when a gallery link is not an album.
        val image = target("Ls8/d;", "ImgurSingleImageRequest.java")
        val imageUrl = image.method("a", listOf("Ljava/lang/String;"), "Ljava/lang/String;")
        val imageParse = image.method("parseNetworkResponse", listOf(NETWORK), "Lcom/android/volley/Response;")
        listOf(imageUrl, imageParse).forEach { it.requireUnpatched() }
        layout(imageUrl.calls("Lg8/d;", "a") && imageParse.hasString("link") &&
            imageParse.implementation!!.registerCount <= 15, "Imgur single image request")
        imageUrl.resetBody(1, """
            invoke-static {p0}, $PROXY->imageRequestUrl(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p0
            return-object p0
        """.trimIndent())
        // v0 is written before it is read in the original body.
        imageParse.addInstructions(0, """
            invoke-virtual {p0}, Lcom/android/volley/Request;->getUrl()Ljava/lang/String;
            move-result-object v0
            invoke-static {p1, v0}, $PROXY->imageResponse(${NETWORK}Ljava/lang/String;)$NETWORK
            move-result-object p1
        """.trimIndent())

        // Website previews (wc.q): ap.syncforreddit.com/image?url=<page> rendered a page as a
        // picture. Only YouTube's own thumbnail stays; other links get Sync's link card.
        val website = target("Lwc/q;", "WebsitePreviewHelper.java")
        val previewAllowed = website.method("a", listOf("Ljava/lang/String;"), "Z")
        val previewImage = website.method("b", listOf("Ljava/lang/String;"), "Ljava/lang/String;")
        listOf(previewAllowed, previewImage).forEach { it.requireUnpatched() }
        layout(previewAllowed.code().any { (it as? ReferenceInstruction)?.reference.let { r ->
                r is FieldReference && r.name == "ultra_website_previews" } } &&
            previewAllowed.calls("Lwc/q;", "c") &&
            previewImage.hasString("https://ap.syncforreddit.com/image?url=") &&
            previewImage.hasString("https://i.ytimg.com/vi/") && previewImage.hasString("/hqdefault.jpg") &&
            previewImage.calls("Ly7/c;", "K") && previewImage.calls("Ly7/a;", "v"), "website preview helper")
        previewAllowed.addInstructionsWithLabels(0, """
            invoke-static {p0}, $PROXY->websitePreviewAllowed(Ljava/lang/String;)Z
            move-result v0
            if-nez v0, :original
            const/4 v0, 0x0
            return v0
            :original
            nop
        """.trimIndent())
        previewImage.resetBody(3, """
            invoke-static {p0}, Ly7/c;->K(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :link
            invoke-static {p0}, Ly7/a;->v(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p0
            new-instance v0, Ljava/lang/StringBuilder;
            invoke-direct {v0}, Ljava/lang/StringBuilder;-><init>()V
            const-string v1, "https://i.ytimg.com/vi/"
            invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;
            invoke-virtual {v0, p0}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;
            const-string v1, "/hqdefault.jpg"
            invoke-virtual {v0, v1}, Ljava/lang/StringBuilder;->append(Ljava/lang/String;)Ljava/lang/StringBuilder;
            invoke-virtual {v0}, Ljava/lang/StringBuilder;->toString()Ljava/lang/String;
            move-result-object p0
            return-object p0
            :link
            const-string p0, ""
            return-object p0
        """.trimIndent())

        // Link-card thumbnails (oc.c.o, nb.d branch). Register roles are fixed by build 23033 and
        // checked: v1 = card span, v9 = thumbnail model, v2 = Glide context, v10 free.
        val builder = target("Loc/c;", "SpannableTextViewStringBuilder.java")
        val load = builder.methods.singleOrNull {
            it.name == "o" && it.parameterTypes.size == 1 && it.returnType == "V" &&
                it.implementation?.instructions?.any { i -> i.opcode == Opcode.INSTANCE_OF &&
                    (i as ReferenceInstruction).reference.toString() == "Lnb/d;" } == true
        } ?: throw PatchException("Unsupported Sync span loader.")
        load.requireUnpatched()
        val code = load.code()
        val albumProxy = code.singleIndex("album thumbnail proxy") {
            code[it].stringValue() == "https://ap.syncforreddit.com/image?url=imgur-album-"
        }
        val context = (albumProxy until code.size).firstOrNull {
            code[it].methodRef()?.let { m -> m.definingClass == "Lcom/laurencedawson/reddit_sync/RedditApplication;" && m.name == "f" } == true
        } ?: throw PatchException("Unsupported link-card thumbnail load.")
        val into = (context until code.size).firstOrNull {
            code[it].methodRef()?.let { m -> m.definingClass == GLIDE_REQUEST && m.name == "y0" } == true
        } ?: throw PatchException("Unsupported link-card thumbnail load.")
        fun FiveRegisterInstruction.registers() = listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
        val chain = code.subList(context, into + 1).mapNotNull { it.methodRef()?.toString() }
        val glideWith = "Lcom/bumptech/glide/b;->u(Landroid/content/Context;)Lcom/bumptech/glide/g;"
        val glideLoad = "Lcom/bumptech/glide/g;->w(Ljava/lang/Object;)$GLIDE_REQUEST"
        val dp = "Lt7/f0;->c(I)I"
        val size = "Lt3/a;->Y(II)Lt3/a;"
        val priority = "Lt3/a;->Z(Lw2/c;)Lt3/a;"
        val transforms = "Lt3/a;->n0([La3/m;)Lt3/a;"
        val crop = "Lk3/i;-><init>()V"
        val corners = "Lk3/s;-><init>(FFFF)V"
        val glideInto = "$GLIDE_REQUEST->y0(Lu3/j;)Lu3/j;"
        val loadIndex = (context until into).firstOrNull { code[it].methodRef()?.toString() == glideLoad }
        layout(load.implementation!!.registerCount == 14 &&
            code[context + 1].opcode == Opcode.MOVE_RESULT_OBJECT && code[context + 1].registerA() == 2 &&
            code[context + 2].methodRef()?.toString() == glideWith &&
            (code[context + 2] as FiveRegisterInstruction).registers() == listOf(2) &&
            loadIndex != null && (code[loadIndex] as FiveRegisterInstruction).registers() == listOf(2, 9) &&
            (code[into] as FiveRegisterInstruction).registers() == listOf(2, 1) &&
            code[into + 1].opcode in setOf(Opcode.GOTO, Opcode.GOTO_16, Opcode.GOTO_32) &&
            listOf(dp, size, priority, transforms, crop, corners, glideInto).all { it in chain } &&
            code.subList(context, into).any { it.opcode == Opcode.SGET_OBJECT &&
                (it as ReferenceInstruction).reference.toString() == "Lw2/c;->q:Lw2/c;" } &&
            code.subList(0, albumProxy).any { it.opcode == Opcode.CHECK_CAST && it.registerA() == 1 &&
                (it as ReferenceInstruction).reference.toString() == "Lnb/d;" } &&
            code.subList(0, albumProxy).any { it.opcode == Opcode.CONST_16 && it.registerA() == 8 &&
                (it as NarrowLiteralInstruction).narrowLiteral == 0x38 } &&
            code.subList(0, albumProxy).any { it.opcode == Opcode.CONST_16 && it.registerA() == 7 &&
                (it as NarrowLiteralInstruction).narrowLiteral == 0xc }, "link-card thumbnail load")
        val next = code[into + 1].branchTarget()
        // After Sync's own model choice and its Glide context: no branch targets this point.
        load.addInstructionsWithLabels(context + 2, """
            invoke-virtual {v1}, Lnb/d;->n()Ljava/lang/String;
            move-result-object v10
            invoke-static {v1, v10, v9}, $PROXY->thumbnail(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/Object;)Ljava/lang/Object;
            move-result-object v9
            if-nez v9, :load
            goto/16 :next
            :load
            nop
        """.trimIndent(), ExternalLabel("next", next))

        // Link-card span (nb.d): syncCompatThumbnail(model) repeats the card's Glide request above
        // (56dp, low priority, centre crop, 12dp left corners) once an album cover is resolved.
        val card = target("Lnb/d;", "InlineImageSpan.java")
        layout(card.interfaces.contains("Lu3/j;") &&
            card.methods.any { it.name == "n" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" } &&
            card.methods.any { it.name == "s" && it.parameterTypes == listOf("Landroid/widget/TextView;") }, "link-card span")
        if (card.methods.any { it.name == "syncCompatThumbnail" }) throw PatchException("Media proxy patch is already installed.")
        val thumbnail = MutableMethod(ImmutableMethod(card.type, "syncCompatThumbnail",
            listOf(com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter("Ljava/lang/Object;", null, null)),
            "V", AccessFlags.PUBLIC.value, emptySet(), emptySet(), null))
        thumbnail.resetBody(7, """
            invoke-static {}, Lcom/laurencedawson/reddit_sync/RedditApplication;->f()Landroid/content/Context;
            move-result-object v0
            invoke-static {v0}, $glideWith
            move-result-object v0
            invoke-virtual {v0, p1}, $glideLoad
            move-result-object v0
            const/16 v1, 0x38
            invoke-static {v1}, $dp
            move-result v1
            invoke-virtual {v0, v1, v1}, $size
            move-result-object v0
            check-cast v0, $GLIDE_REQUEST
            sget-object v1, Lw2/c;->q:Lw2/c;
            invoke-virtual {v0, v1}, $priority
            move-result-object v0
            check-cast v0, $GLIDE_REQUEST
            const/4 v1, 0x2
            new-array v1, v1, [La3/m;
            new-instance v2, Lk3/i;
            invoke-direct {v2}, $crop
            const/4 v3, 0x0
            aput-object v2, v1, v3
            new-instance v2, Lk3/s;
            const/16 v3, 0xc
            invoke-static {v3}, $dp
            move-result v3
            int-to-float v3, v3
            const/4 v4, 0x0
            invoke-direct {v2, v3, v4, v4, v3}, $corners
            const/4 v3, 0x1
            aput-object v2, v1, v3
            invoke-virtual {v0, v1}, $transforms
            move-result-object v0
            check-cast v0, $GLIDE_REQUEST
            invoke-virtual {v0, p0}, $glideInto
            return-void
        """.trimIndent())
        card.methods.add(thumbnail)

        // Enhanced autoplay (lc.f.z): ap.syncforreddit.com/image?url=redgifs-<id> and gfycat-<id>.
        // RedGifs posts go through Sync's own resolver (t8.d via m8.a.e), whose RedGifs token is
        // separate from Reddit's; the player starts from its callback. Others use Sync's normal URL.
        val player = target("Llc/f;", "SimpleExoPlayerTextureView.java")
        val autoplay = player.method("z", listOf("Lxa/d;", "Z", "Z"), "V")
        autoplay.requireUnpatched()
        val wrapper = classes.singleOrNull { it.type == "Lt8/d;" && it.sourceFile == "RedgifRequestWrapper.java" }
        val manager = classes.singleOrNull { it.type == "Lm8/a;" && it.sourceFile == "OAuthRequestManager.java" }
        val settings = classes.singleOrNull { it.type == SETTINGS_VALUES }
        layout(autoplay.hasString("https://ap.syncforreddit.com/image?url=redgifs-") &&
            autoplay.hasString("https://ap.syncforreddit.com/image?url=gfycat-") &&
            autoplay.calls("Llc/f;", "x") && autoplay.calls("Lxa/d;", "e1") && autoplay.calls("Lxa/d;", "g1") &&
            player.methods.any { it.name == "x" && it.parameterTypes == listOf("Ljava/lang/String;", "Z", "Z") &&
                AccessFlags.PUBLIC.isSet(it.accessFlags) } &&
            wrapper?.methods?.any { it.name == "<init>" &&
                it.parameterTypes == listOf("Ljava/lang/String;", "Z", LISTENER, ERROR_LISTENER) } == true &&
            manager?.methods?.any { it.name == "e" && it.parameterTypes == listOf("Lt8/d;") &&
                AccessFlags.STATIC.isSet(it.accessFlags) } == true &&
            settings?.fields?.any { it.name == "enhancedAutoPlay" && it.type == "Z" } == true, "enhanced autoplay")
        autoplay.resetBody(13, """
            invoke-virtual {p1}, Lxa/d;->e1()Ljava/lang/String;
            move-result-object v4
            invoke-virtual {p1}, Lxa/d;->g1()Ljava/lang/String;
            move-result-object v5
            invoke-static {}, $SETTINGS->x()$SETTINGS_VALUES
            move-result-object v6
            iget-boolean v6, v6, $SETTINGS_VALUES->enhancedAutoPlay:Z
            move-object v3, p0
            move v7, p2
            move v8, p3
            invoke-static/range {v3 .. v8}, $PROXY->autoplayUrl(Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;ZZZ)Ljava/lang/String;
            move-result-object v0
            if-eqz v0, :wait
            invoke-virtual {p0, v0, p2, p3}, Llc/f;->x(Ljava/lang/String;ZZ)V
            return-void
            :wait
            invoke-static {p0}, $PROXY->takeRedgifsRequest(Ljava/lang/Object;)Ljava/lang/String;
            move-result-object v0
            if-eqz v0, :done
            invoke-static {v0}, $PROXY->redgifsListener(Ljava/lang/String;)$LISTENER
            move-result-object v1
            invoke-static {v0}, $PROXY->redgifsErrorListener(Ljava/lang/String;)$ERROR_LISTENER
            move-result-object v2
            new-instance v3, Lt8/d;
            const/4 v4, 0x0
            invoke-direct {v3, v0, v4, v1, v2}, Lt8/d;-><init>(Ljava/lang/String;Z${LISTENER}$ERROR_LISTENER)V
            invoke-static {v3}, Lm8/a;->e(Lt8/d;)V
            :done
            return-void
        """.trimIndent())

        // The replaced builders no longer reach either proxy host.
        for (method in listOf(albumUrl, imageUrl, previewImage, autoplay)) {
            layout(method.code().none { it.stringValue()?.contains("syncforreddit.com") == true } &&
                method.code().none { it.methodRef()?.definingClass in setOf("Lg8/b;", "Lg8/d;") }, "proxy-free media builder")
        }
    }
}

private const val LINKS = "Lapp/revanced/extension/synccompat/LinkNormalizer;"
private const val LINK_HELPER = "Ly7/b;"
private const val LINK_TYPES = "Ly7/c;"
private const val INHERITED_SLINK_HOOK = "Lapp/revanced/extension/syncforreddit/FixSLinksPatch;"
private const val MAIN_ACTIVITY = "Lcom/laurencedawson/reddit_sync/ui/activities/MainActivity;"

val normalizeSyncRedditLinks = bytecodePatch(
    name = "Sync: normalize Reddit links",
    description = "Open equivalent Reddit post, comment, share, gallery, profile, subreddit, redd.it and media-wrapper " +
        "links at the same place in Sync; keep context, sort and signed media parameters and drop known tracking parameters.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch, fixSLinksPatch)
    apply {
        fun mutable(type: String, what: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type } ?: throw PatchException(
                "Expected Sync $what was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.hasString(value: String) = code().any { it.stringValue() == value }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target }
        }
        val strings = List(5) { "Ljava/lang/String;" }

        // Every in-app tap, VIEW/SEND intent and warm start reaches this LinkHelper entry.
        val helper = mutable(LINK_HELPER, "LinkHelper").methods.singleOrNull {
            it.name == "c" && it.returnType == "Z" && it.parameterTypes == listOf("Landroid/content/Context;", "[Lr0/d;") +
                strings + listOf("Z", "Z", "Z")
        } ?: throw PatchException("Unsupported Sync LinkHelper entry. This patch targets build 23033 only.")
        if (helper.code().any { it.methodRef()?.definingClass == LINKS })
            throw PatchException("Reddit link normalization is already installed.")
        // Stock Sync has no share-link hook at all; that is a missing prerequisite, not a different build.
        if (helper.code().none { it.methodRef()?.definingClass == INHERITED_SLINK_HOOK })
            throw officialPatchMissing("Fix /s/ links")
        // p3 is the link. The inherited share-link hook is first in Sync 23033. Other patches in
        // this bundle may already have put their own p3 rewrites (invoke-static {p3} returning a
        // String, then move-result-object p3) ahead of it; skip only those, then normalize just
        // before the share-link hook, so the result is the same whichever patch runs first.
        val url = helper.implementation!!.registerCount - 10 + 3
        val entry = helper.code()
        fun rewritesUrl(i: Int): Boolean {
            val call = entry.getOrNull(i) as? FiveRegisterInstruction ?: return false
            val ref = entry[i].methodRef() ?: return false
            val result = entry.getOrNull(i + 1) ?: return false
            return entry[i].opcode == Opcode.INVOKE_STATIC && call.registerCount == 1 && call.registerC == url &&
                ref.definingClass.startsWith("Lapp/revanced/extension/synccompat/") && ref.definingClass != LINKS &&
                ref.parameterTypes.map { it.toString() } == listOf("Ljava/lang/String;") &&
                ref.returnType == "Ljava/lang/String;" &&
                result.opcode == Opcode.MOVE_RESULT_OBJECT && result.registerA() == url
        }
        var hook = 0
        while (rewritesUrl(hook)) hook += 2
        val first = entry.getOrNull(hook)
        layout(first?.opcode == Opcode.INVOKE_STATIC && first.methodRef()?.let {
            it.definingClass == INHERITED_SLINK_HOOK && it.name == "patchResolveSLink"
        } == true && (first as FiveRegisterInstruction).registerC == url && !helper.targeted(hook) &&
            listOf("LinkHelper", "Was gallery", "Was shortened", "Was comments", "Was reddit user").all(helper::hasString) &&
            helper.code().any { it.methodRef()?.let { m -> m.definingClass == LINK_TYPES && m.name == "q" } == true },
            "Sync LinkHelper")

        // Sync's gallery classifier only knows its own synthetic ?is_gallery=true form.
        val gallery = mutable(LINK_TYPES, "link classifier").methods.singleOrNull {
            it.name == "q" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == "Z"
        } ?: throw PatchException("Unsupported Sync gallery link classifier.")
        layout(gallery.implementation!!.registerCount >= 2 && gallery.hasString("?is_gallery=true") &&
            gallery.hasString("https://www.reddit.com/r/"), "Sync gallery link classifier")

        // Cold start checks for a subreddit before handing the link to LinkHelper.
        val start = mutable(MAIN_ACTIVITY, "MainActivity").methods.singleOrNull {
            it.name == "onCreate" && it.parameterTypes == listOf("Landroid/os/Bundle;") && it.returnType == "V"
        } ?: throw PatchException("Unsupported Sync MainActivity.")
        val startCode = start.code()
        val subreddit = startCode.singleIndex("cold-start subreddit check") { i ->
            startCode[i].methodRef()?.let { it.definingClass == LINK_TYPES && it.name == "B" } == true
        }
        val coldLink = (startCode[subreddit] as FiveRegisterInstruction).registerC
        layout(startCode.subList(maxOf(0, subreddit - 4), subreddit).any {
            it.methodRef()?.name == "removeExtra"
        } && startCode.drop(subreddit).any {
            it is FiveRegisterInstruction && it.registerCount == 2 && it.registerD == coldLink &&
                it.methodRef()?.let { m -> m.definingClass == LINK_HELPER && m.name == "b" } == true
        } && !start.targeted(subreddit), "cold-start link handoff")

        // Resolve the parsed href only. No Markdown text, code, labels or escapes are rewritten.
        val renderer = mutable("Lnc/d;", "SyncHtmlToSpannedConverter")
        val anchor = renderer.methods.singleOrNull {
            it.name == "t" && it.parameterTypes == listOf("Loc/c;", "Lorg/xml/sax/Attributes;") &&
                it.returnType == "V" && AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported Sync HTML anchor")
        val body = anchor.code()
        val read = body.singleIndex("anchor href") {
            body[it].methodRef()?.toString() ==
                "Lorg/xml/sax/Attributes;->getValue(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"
        }
        layout(renderer.sourceFile == "SyncHtmlToSpannedConverter.java" && anchor.hasString("href") &&
            anchor.implementation!!.registerCount == 4 && body.getOrNull(read + 1)?.opcode == Opcode.MOVE_RESULT_OBJECT &&
            body[read + 1].registerA() == 3 && body.getOrNull(read + 2)?.opcode == Opcode.NEW_INSTANCE &&
            body.getOrNull(read + 3)?.methodRef()?.toString() == "Lnc/d\$h;-><init>(Ljava/lang/String;)V" &&
            (body[read + 3] as FiveRegisterInstruction).registerD == 3, "Sync rendered anchor")

        anchor.addInstructions(read + 2, """
            invoke-static {p1}, $LINKS->anchor(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p1
        """.trimIndent())
        // All layouts verified; edit.
        helper.addInstructions(hook, """
            invoke-static {p3}, $LINKS->normalize(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p3
        """.trimIndent())
        gallery.addInstructionsWithLabels(0, """
            invoke-static {p0}, $LINKS->isGalleryLink(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :original
            const/4 v0, 0x1
            return v0
        """.trimIndent(), ExternalLabel("original", gallery.code()[0]))
        start.addInstructions(subreddit, """
            invoke-static {v$coldLink}, $LINKS->normalize(Ljava/lang/String;)Ljava/lang/String;
            move-result-object v$coldLink
        """.trimIndent())
    }
}

private const val REDGIFS_REFRESH = "Lapp/revanced/extension/synccompat/RedgifsTokenRefresh;"
private const val OKHTTP_HELPER = "La8/a;"
private const val REDGIFS_INSTALLER = "Lapp/revanced/extension/syncforreddit/FixRedgifsApiPatch;"
private const val REDGIFS_INTERCEPTOR = "Lapp/revanced/extension/shared/fixes/redgifs/BaseFixRedgifsApiPatch;"
private const val REDGIFS_TOKENS = "Lapp/revanced/extension/shared/fixes/redgifs/RedgifsTokenManager;"
private const val REDGIFS_TOKEN = "Lapp/revanced/extension/shared/fixes/redgifs/RedgifsTokenManager\$RedgifsToken;"
private const val OKHTTP_CLIENT = "Lokhttp3/OkHttpClient;"
private const val OKHTTP_BUILDER = "Lokhttp3/OkHttpClient\$Builder;"
private const val OKHTTP_RESPONSE_BUILDER = "Lokhttp3/Response\$Builder;"
private const val REDGIFS_IP_REQUEST = "Lt8/a;"

/** OkHttp members the refresh calls; each must exist in the base's OkHttp. */
private val REDGIFS_OKHTTP_MEMBERS = mapOf(
    OKHTTP_CLIENT to listOf("newBuilder()$OKHTTP_BUILDER", "newCall(Lokhttp3/Request;)Lokhttp3/Call;"),
    OKHTTP_BUILDER to listOf("interceptors()Ljava/util/List;", "networkInterceptors()Ljava/util/List;",
        "addInterceptor(Lokhttp3/Interceptor;)$OKHTTP_BUILDER", "followRedirects(Z)$OKHTTP_BUILDER",
        "followSslRedirects(Z)$OKHTTP_BUILDER", "connectTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER",
        "readTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER", "writeTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER",
        "callTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER", "build()$OKHTTP_CLIENT"),
    "Lokhttp3/Interceptor;" to listOf("intercept(Lokhttp3/Interceptor\$Chain;)Lokhttp3/Response;"),
    "Lokhttp3/Interceptor\$Chain;" to listOf("request()Lokhttp3/Request;", "proceed(Lokhttp3/Request;)Lokhttp3/Response;"),
    "Lokhttp3/Call;" to listOf("execute()Lokhttp3/Response;"),
    "Lokhttp3/Request;" to listOf("url()Lokhttp3/HttpUrl;", "method()Ljava/lang/String;",
        "header(Ljava/lang/String;)Ljava/lang/String;", "newBuilder()Lokhttp3/Request\$Builder;"),
    "Lokhttp3/Request\$Builder;" to listOf("<init>()V", "url(Ljava/lang/String;)Lokhttp3/Request\$Builder;",
        "header(Ljava/lang/String;Ljava/lang/String;)Lokhttp3/Request\$Builder;", "get()Lokhttp3/Request\$Builder;",
        "build()Lokhttp3/Request;"),
    "Lokhttp3/HttpUrl;" to listOf("isHttps()Z", "host()Ljava/lang/String;", "encodedPath()Ljava/lang/String;"),
    "Lokhttp3/Response;" to listOf("code()I", "body()Lokhttp3/ResponseBody;", "request()Lokhttp3/Request;", "close()V"),
    "Lokhttp3/ResponseBody;" to listOf("contentLength()J", "byteStream()Ljava/io/InputStream;",
        "create(Ljava/lang/String;Lokhttp3/MediaType;)Lokhttp3/ResponseBody;"),
    "Lokhttp3/MediaType;" to listOf("get(Ljava/lang/String;)Lokhttp3/MediaType;"),
    OKHTTP_RESPONSE_BUILDER to listOf("<init>()V", "request(Lokhttp3/Request;)$OKHTTP_RESPONSE_BUILDER",
        "protocol(Lokhttp3/Protocol;)$OKHTTP_RESPONSE_BUILDER", "code(I)$OKHTTP_RESPONSE_BUILDER",
        "message(Ljava/lang/String;)$OKHTTP_RESPONSE_BUILDER",
        "header(Ljava/lang/String;Ljava/lang/String;)$OKHTTP_RESPONSE_BUILDER",
        "body(Lokhttp3/ResponseBody;)$OKHTTP_RESPONSE_BUILDER", "build()Lokhttp3/Response;"),
)

val refreshSyncRedgifsTokens = bytecodePatch(
    name = "Sync: refresh RedGifs tokens",
    description = "Answer Sync's RedGifs address lookup (RedGifs retired /info) from a temporary-token response, and when " +
        "RedGifs rejects the base's cached RedGifs token with HTTP 401 or 403, fetch one new temporary token " +
        "(shared by concurrent requests, bounded in time and size, never logged) and retry the request once.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch, fixRedgifsApiPatch)
    apply {
        @Suppress("UNUSED_PARAMETER")
        fun inherited(type: String, what: String) = classes.singleOrNull { it.type == type }
            ?: throw officialPatchMissing("Fix Redgifs API")
        fun Iterable<Instruction>.calls(owner: String, name: String) =
            any { it.methodRef()?.let { m -> m.definingClass == owner && m.name == name } == true }
        val public = AccessFlags.PUBLIC
        val static = AccessFlags.STATIC

        // The inherited cache the refresh updates by reflection: User-Agent -> RedgifsToken.
        val tokens = inherited(REDGIFS_TOKENS, "RedGifs token cache")
        layout(tokens.fields.any { it.name == "tokenMap" && it.type == "Ljava/util/Map;" && static.isSet(it.accessFlags) } &&
            tokens.methods.any { it.name == "refreshToken" && it.parameterTypes == listOf("Ljava/lang/String;") &&
                it.returnType == REDGIFS_TOKEN && static.isSet(it.accessFlags) }, "inherited RedGifs token cache")
        val token = inherited(REDGIFS_TOKEN, "RedGifs token")
        layout(public.isSet(token.accessFlags) && token.methods.any {
            it.name == "<init>" && it.parameterTypes == listOf("Ljava/lang/String;", "J") && public.isSet(it.accessFlags)
        } && token.methods.any {
            it.name == "getAccessToken" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;" && public.isSet(it.accessFlags)
        }, "inherited RedGifs token")

        // The inherited interceptor whose cached-token retry this refresh completes.
        val interceptor = inherited(REDGIFS_INTERCEPTOR, "RedGifs interceptor")
        val intercept = interceptor.methods.singleOrNull {
            it.name == "intercept" && it.parameterTypes == listOf("Lokhttp3/Interceptor\$Chain;") && it.returnType == "Lokhttp3/Response;"
        }?.implementation?.instructions?.toList()
        layout(interceptor.interfaces.contains("Lokhttp3/Interceptor;") && intercept != null &&
            listOf("api.redgifs.com", "/v2/oauth/client", "Authorization", "User-Agent").all { s -> intercept.any { it.stringValue() == s } } &&
            intercept.calls(REDGIFS_TOKENS, "refreshToken") && intercept.calls("Lokhttp3/Response;", "isSuccessful"),
            "inherited RedGifs interceptor")
        val installer = inherited(REDGIFS_INSTALLER, "Sync RedGifs installer")
        val install = installer.methods.singleOrNull {
            it.name == "install" && it.parameterTypes == listOf(OKHTTP_BUILDER) && it.returnType == OKHTTP_CLIENT &&
                static.isSet(it.accessFlags) && public.isSet(it.accessFlags)
        }?.implementation?.instructions?.toList()
        layout(installer.superclass == REDGIFS_INTERCEPTOR && install != null &&
            install.calls(OKHTTP_BUILDER, "addInterceptor") && install.calls(OKHTTP_BUILDER, "build"), "inherited RedGifs installer")

        // Every OkHttp member the refresh calls must exist in this base's OkHttp.
        for ((type, members) in REDGIFS_OKHTTP_MEMBERS) {
            val clazz = classes.singleOrNull { it.type == type }
                ?: throw PatchException("Sync's OkHttp lacks $type. This patch targets Sync build 23033 only.")
            val present = clazz.methods.map { "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }.toSet()
            for (member in members) if (member !in present) {
                throw PatchException("Sync's OkHttp lacks $type->$member. This patch targets Sync build 23033 only.")
            }
        }

        val protocol = classes.singleOrNull { it.type == "Lokhttp3/Protocol;" }
        layout(protocol?.fields?.any { it.name == "HTTP_1_1" && it.type == "Lokhttp3/Protocol;" && static.isSet(it.accessFlags) } == true,
            "Sync OkHttp Protocol")

        // Sync's GrabIpRequest asks the retired /info endpoint for remote-addr; the refresh answers it locally.
        val ipRequest = classes.singleOrNull { it.type == REDGIFS_IP_REQUEST } ?: throw PatchException(
            "Expected Sync GrabIpRequest was not found. This patch targets build 23033 only.")
        layout(ipRequest.superclass == "Lcom/android/volley/Request;" && listOf("https://api.redgifs.com/info", "remote-addr").all { s ->
            ipRequest.methods.any { m -> m.implementation?.instructions?.any { it.stringValue() == s } == true }
        }, "Sync GrabIpRequest")

        // OkHttpHelper builds the client Sync's Volley network uses and installs the inherited interceptor once.
        val helper = proxy(classes.singleOrNull { it.type == OKHTTP_HELPER } ?: throw PatchException(
            "Expected Sync OkHttpHelper was not found. This patch targets build 23033 only.")).mutableClass
        if (helper.methods.any { m -> m.implementation?.instructions?.any { it.methodRef()?.definingClass == REDGIFS_REFRESH } == true }) {
            throw PatchException("RedGifs token refresh is already installed.")
        }
        val sites = helper.methods.flatMap { m ->
            m.implementation?.instructions?.withIndex()?.filter { (_, insn) ->
                insn.methodRef()?.let { it.definingClass == REDGIFS_INSTALLER && it.name == "install" } == true
            }?.map { m to it.index } ?: emptyList()
        }
        if (sites.size != 1) throw PatchException("Expected one inherited RedGifs install in Sync's OkHttpHelper, found ${sites.size}.")
        val (method, index) = sites.single()
        val code = method.implementation!!.instructions
        val call = code[index] as? FiveRegisterInstruction
        val result = code.getOrNull(index + 1)
        val store = code.getOrNull(index + 2)
        val stored = (store as? ReferenceInstruction)?.reference as? FieldReference
        layout(call != null && code[index].opcode == Opcode.INVOKE_STATIC && call.registerCount == 1 &&
            code[index].methodRef()?.let { m ->
                m.parameterTypes.map { it.toString() } == listOf(OKHTTP_BUILDER) && m.returnType == OKHTTP_CLIENT
            } == true &&
            result?.opcode == Opcode.MOVE_RESULT_OBJECT && store?.opcode == Opcode.SPUT_OBJECT &&
            result?.registerA() != null && store?.registerA() == result?.registerA() &&
            stored?.definingClass == OKHTTP_HELPER && stored?.type == OKHTTP_CLIENT,
            "Sync OkHttpHelper RedGifs install")

        // All layouts verified; edit. The refresh calls the inherited install, then adds itself inside it.
        method.replaceInstruction(index,
            "invoke-static {v${call!!.registerC}}, $REDGIFS_REFRESH->install($OKHTTP_BUILDER)$OKHTTP_CLIENT")
    }
}

private const val REDDIT_VIDEO = "Lapp/revanced/extension/synccompat/RedditVideoCompat;"
private const val VIDEO_PLAYER = "Lcom/laurencedawson/reddit_sync/ui/views/video/CustomExoPlayerView;"
private const val EXO_UTILS = "Lxc/a;"
private const val MEDIA_SOURCE = "Lcom/google/android/exoplayer2/source/MediaSource;"
private const val DASH_FACTORY = "Lcom/google/android/exoplayer2/source/dash/DashMediaSource\$Factory;"
private const val HLS_FACTORY = "Lcom/google/android/exoplayer2/source/hls/HlsMediaSource\$Factory;"

val playSyncRedditVideosViaDash = bytecodePatch(
    name = "Sync: play Reddit videos via DASH",
    description = "Open Reddit-hosted videos through their DASH manifest, which Reddit still serves without a signature, " +
        "instead of the unsigned HLS playlist Sync builds, which Reddit now refuses (HTTP 403).",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, what: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type } ?: throw PatchException(
                "Expected Sync $what was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(owner: String, name: String) =
            code().any { it.methodRef()?.let { m -> m.definingClass == owner && m.name == name } == true }
        fun MutableMethod.hasString(value: String) = code().any { it.stringValue() == value }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target }
        }

        // Sync's player picks DASH for v.redd.it + .mpd (y7.c.s) and HLS for v.redd.it + .m3u8 (y7.c.t).
        val types = mutable(LINK_TYPES, "link classifier")
        val dash = types.methods.singleOrNull { it.name == "s" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == "Z" }
        val hls = types.methods.singleOrNull { it.name == "t" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == "Z" }
        layout(dash != null && dash.hasString("v.redd.it") && dash.hasString(".mpd") &&
            hls != null && hls.hasString("v.redd.it") && hls.hasString(".m3u8"), "Sync Reddit video classifier")

        // Full-screen viewer, pager and peek: rc.b.setSource stores the source, then starts the player.
        val player = mutable(VIDEO_PLAYER, "video player")
        val setSource = player.methods.singleOrNull {
            it.name == "setSource" && it.parameterTypes == listOf("Ljava/lang/String;", "Z", "Z") && it.returnType == "V"
        } ?: throw PatchException("Unsupported Sync video player setSource.")
        val initPlayer = player.methods.singleOrNull {
            it.name == "initPlayer" && it.parameterTypes == listOf("Z") && it.returnType == "V"
        } ?: throw PatchException("Unsupported Sync video player initPlayer.")
        // Feed autoplay: ExoplayerUtils.a(String) builds the media source itself.
        val utils = mutable(EXO_UTILS, "ExoplayerUtils")
        val autoplay = utils.methods.singleOrNull {
            it.name == "a" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == MEDIA_SOURCE &&
                AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported Sync ExoplayerUtils media source helper.")

        if (setSource.code().any { it.methodRef()?.definingClass == REDDIT_VIDEO } ||
            autoplay.code().any { it.methodRef()?.definingClass == REDDIT_VIDEO }) {
            throw PatchException("Reddit video DASH playback is already installed.")
        }
        val source = setSource.implementation!!.registerCount - 4 + 1
        val store = setSource.code().firstOrNull()
        val stored = (store as? ReferenceInstruction)?.reference as? FieldReference
        layout(store?.opcode == Opcode.IPUT_OBJECT && store?.registerA() == source && stored?.definingClass == VIDEO_PLAYER &&
            stored?.name == "mSource" && stored?.type == "Ljava/lang/String;" && !setSource.targeted(0) &&
            setSource.calls(VIDEO_PLAYER, "initPlayer"), "Sync video player setSource")
        for ((method, what) in listOf(initPlayer to "Sync video player initPlayer", autoplay to "Sync ExoplayerUtils media source")) {
            layout(method.calls(LINK_TYPES, "s") && method.calls(LINK_TYPES, "t") &&
                method.calls(DASH_FACTORY, "createMediaSource") && method.calls(HLS_FACTORY, "createMediaSource"), what)
        }
        val url = autoplay.implementation!!.registerCount - 1
        layout(!autoplay.targeted(0) && autoplay.code().any { insn ->
            insn.methodRef()?.let { it.definingClass == LINK_TYPES && it.name == "s" } == true &&
                (insn as? FiveRegisterInstruction)?.registerC == url
        }, "Sync ExoplayerUtils media source")

        // All layouts verified; edit.
        setSource.addInstructions(0, """
            invoke-static {p1}, $REDDIT_VIDEO->playbackSource(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p1
        """.trimIndent())
        autoplay.addInstructions(0, """
            invoke-static {p0}, $REDDIT_VIDEO->playbackSource(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p0
        """.trimIndent())
    }
}

private const val REDGIFS_LINKS = "Lapp/revanced/extension/synccompat/RedgifsLinkCompat;"
private const val LINK_HANDLER = "Ly7/a;"

val fixSyncRedgifsLinkIds = bytecodePatch(
    name = "Sync: fix RedGifs link IDs",
    description = "Read the RedGifs video ID from links with a slash before their query or fragment, such as " +
        "redgifs.com/watch/<id>/?92, which Sync read as an empty ID (\"Error connecting to Redgifs\").",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        // LinkHandler.d (getGfycatId) gives the RedGifs ID for full screen, peek, downloads and autoplay.
        val handler = proxy(classes.singleOrNull { it.type == LINK_HANDLER && it.sourceFile == "LinkHandler.java" }
            ?: throw PatchException("Expected Sync LinkHandler was not found. This patch targets build 23033 only.")).mutableClass
        val id = handler.methods.singleOrNull {
            it.name == "d" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == "Ljava/lang/String;" &&
                AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported Sync RedGifs ID reader.")
        val code = id.implementation!!.instructions
        if (code.any { it.methodRef()?.definingClass == REDGIFS_LINKS }) throw PatchException("RedGifs link ID fix is already installed.")
        // p0 is the link: Sync takes the text after its last "/", then cuts at "?" and "#".
        layout(id.implementation!!.registerCount == 9 &&
            listOf("/", "?", "#", ".webm", "-size_restricted", "-max-1mb-poster", "Crashing getGfycatId() URL: ")
                .all { s -> code.any { it.stringValue() == s } } &&
            code.any { it.methodRef()?.let { m -> m.definingClass == "Ljava/lang/String;" && m.name == "lastIndexOf" } == true },
            "Sync RedGifs ID reader")
        id.addInstructions(0, """
            invoke-static {p0}, $REDGIFS_LINKS->normalize(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p0
        """.trimIndent())
    }
}

private const val RETIRED = "Lapp/revanced/extension/synccompat/RetiredMediaHosts;"
private const val TYPE_HELPER = "Lc8/e;"
private const val IMAGE_HELPER = "Lc8/a;"
private const val VOLLEY_REQUEST = "Lcom/android/volley/Request;"

/** Sync's resolver requests for retired services: class, source file, URL marker, replacement URL. */
private val RETIRED_REQUESTS = listOf(
    listOf("Lr8/a;", "CheckDeviantArtRequest.java", "http://backend.deviantart.com/oembed?url=", "sync-compat-retired:deviantart"),
    listOf("Lr8/c;", "EroshareGalleryRequest.java", "https://api.eroshare.com/api/v1/albums/", "sync-compat-retired:eroshare"),
    listOf("Lr8/j;", "TumblrRequest.java", "https://api.tumblr.com/v2/blog/", "sync-compat-retired:tumblr"),
)

val skipSyncRetiredMediaHosts = bytecodePatch(
    name = "Sync: skip retired media hosts",
    description = "Show links to Gfycat, vid.me, sli.mg, Eroshare, picsarus, Tumblr posts and DeviantArt pages as ordinary link " +
        "cards that open the original URL, instead of sending them to the shut-down resolvers (or DeviantArt's plain-HTTP " +
        "oEmbed lookup) and failing.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableClassDef.method(name: String, parameters: List<String>, returns: String): MutableMethod =
            methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns &&
                AccessFlags.STATIC.isSet(it.accessFlags) } ?: throw PatchException("Unsupported Sync method $type->$name.")
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(owner: String, name: String) =
            code().any { it.methodRef()?.let { m -> m.definingClass == owner && m.name == name } == true }
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target }
        }
        val string = listOf("Ljava/lang/String;")

        // LinkTypeHelper (y7.c). j is Sync's "is this media?" check for taps, posts, comments and previews.
        val types = mutable(LINK_TYPES, "LinkTypeHelper.java")
        val media = types.method("j", string, "Z")
        if (media.code().any { it.methodRef()?.definingClass == RETIRED }) throw PatchException("Retired media host skip is already installed.")
        layout(media.implementation!!.registerCount >= 2 && media.hasStrings("i.reddituploads.com", "v.redd.it") &&
            listOf("H", "z", "e").all { media.calls(LINK_TYPES, it) }, "Sync media link classifier")
        // Each classifier only routes to a shut-down resolver: vid.me (H), sli.mg (z), DeviantArt's
        // plain-HTTP oEmbed (e) and Tumblr's v2 blog API (C). All read the host with y7.c.a.
        val dead = mapOf(
            "h" to listOf("gfycat.com"),
            "H" to listOf("vid.me", "https://vid.me/"),
            "z" to listOf("sli.mg", "https://sli.mg/"),
            "e" to listOf("deviantart.com", "/gallery/"),
            "C" to listOf("tumblr.com", "post"),
        ).map { (name, strings) ->
            types.method(name, string, "Z").also {
                layout(it.hasStrings(*strings.toTypedArray()) && it.calls(LINK_TYPES, "a") &&
                    it.implementation!!.registerCount <= 4, "Sync $name link classifier")
            }
        }

        // SyncTypeHelper.h (c8.e.h): kind 3 is a link post; .gif/.gifv links become GIF posts before j runs.
        val typeHelper = mutable(TYPE_HELPER, "SyncTypeHelper.java")
        val postType = typeHelper.method("h", listOf("Lorg/json/JSONObject;", "I"), "I")
        layout(postType.implementation!!.registerCount == 8 && postType.hasStrings("url", "imgur.com/gallery/xIolo", ".gifv") &&
            postType.calls(LINK_TYPES, "j") && postType.code().first().let { it.opcode == Opcode.CONST_4 && it.registerA() == 0 },
            "Sync post type helper")

        // ImageHelper.b (c8.a.b): rewrites picsarus links to plain-HTTP image URLs and sli.mg to i.sli.mg.
        val image = mutable(IMAGE_HELPER, "ImageHelper.java").method("b", string + string, "Ljava/lang/String;")
        layout(image.implementation!!.registerCount >= 3 && image.hasStrings("http://picsarus.com/", "https://i.sli.mg/") &&
            image.calls(LINK_TYPES, "z") && image.code().first().opcode == Opcode.INVOKE_VIRTUAL, "Sync image URL helper")

        // The resolver requests themselves: replace the URL just before Volley's Request constructor.
        val requests = RETIRED_REQUESTS.map { (type, source, marker, replacement) ->
            val request = mutable(type, source)
            val init = request.methods.singleOrNull {
                it.name == "<init>" && it.parameterTypes == listOf("Ljava/lang/String;", LISTENER, ERROR_LISTENER)
            } ?: throw PatchException("Unsupported Sync $source constructor.")
            val superCall = init.code().singleIndex("$source Request constructor call") { i ->
                init.code()[i].methodRef()?.toString() == "$VOLLEY_REQUEST-><init>(ILjava/lang/String;$ERROR_LISTENER)V"
            }
            val call = init.code()[superCall] as FiveRegisterInstruction
            layout(request.superclass == VOLLEY_REQUEST && call.registerCount == 4 && !init.targeted(superCall) &&
                request.methods.any { m -> m.implementation?.instructions?.any { it.stringValue() == marker } == true },
                "Sync $source")
            Triple(init, superCall, "const-string v${call.registerE}, \"$replacement\"")
        }

        // Cached viewer items can reach the Gfycat resolver without reclassifying the link.
        val gfycat = mutable(
            "Lcom/laurencedawson/reddit_sync/reddit/requests/external/requests/gfycat/GrabGfycatRequest;",
            "GrabGfycatRequest.java"
        ).method("a", string, "Ljava/lang/String;")
        layout(gfycat.hasStrings("https://api.gfycat.com/v1/gfycats/") && gfycat.calls("Ly7/a;", "d"),
            "Sync Gfycat request URL")

        // An API failure normally queues a second request scraping the original Gfycat URL.
        // Finish with the viewer's own load failure action instead, retaining the attachment guard.
        val viewer = "Lcom/laurencedawson/reddit_sync/ui/fragments/ImageViewerFragment"
        val callback = mutable("$viewer\$a;", "ImageViewerFragment.java")
        val failure = callback.methods.singleOrNull {
            it.name == "onErrorResponse" && it.parameterTypes == listOf(VOLLEY_ERROR) && it.returnType == "V" &&
                !AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported Gfycat error listener")
        val attached = "Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;"
        val field = "${callback.type}->b:$viewer;"
        val scrape = "Lcom/laurencedawson/reddit_sync/reddit/requests/external/requests/gfycat/ScrapeGfycatRequest;"
        mutable("$viewer;", "ImageViewerFragment.java").method("N3", listOf("$viewer;"), "V")
        layout(failure.hasStrings("Gfycat API failed, trying alt method...") && failure.calls(scrape, "<init>") &&
            failure.code().any { it.methodRef()?.toString() == attached } &&
            failure.code().any { (it as? ReferenceInstruction)?.reference?.toString() == field }, "Sync Gfycat scrape")

        // All layouts verified; edit.
        failure.resetBody(4, """
            iget-object v0, p0, $field
            invoke-virtual {v0}, $attached
            move-result-object v1
            if-eqz v1, :done
            invoke-static {v0}, $viewer;->N3($viewer;)V
            :done
            return-void
        """.trimIndent())
        gfycat.resetBody(2, """
            const-string v0, "sync-compat-retired:gfycat"
            return-object v0
        """.trimIndent())
        for (classifier in dead) classifier.resetBody(classifier.implementation!!.registerCount, """
            const/4 v0, 0x0
            return v0
        """.trimIndent())
        media.addInstructionsWithLabels(0, """
            invoke-static {p0}, $RETIRED->isRetired(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :original
            const/4 v0, 0x0
            return v0
        """.trimIndent(), ExternalLabel("original", media.code()[0]))
        postType.addInstructionsWithLabels(0, """
            invoke-static {p0, p1}, $RETIRED->postType(Lorg/json/JSONObject;I)I
            move-result v0
            if-ltz v0, :original
            return v0
        """.trimIndent(), ExternalLabel("original", postType.code()[0]))
        image.addInstructionsWithLabels(0, """
            invoke-static {p0}, $RETIRED->isRetired(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :original
            return-object p0
        """.trimIndent(), ExternalLabel("original", image.code()[0]))
        for ((init, index, replacement) in requests) init.addInstructions(index, replacement)
    }
}

private const val RANDOM = "Lapp/revanced/extension/synccompat/RandomSubreddit;"
private const val RANDOM_MESSAGE = "Random subreddit is no longer available from Reddit."
private const val RANDOM_SHEET = "Lt9/m1;"
private const val STATIC_TOAST = "Lgb/p;->e(Ljava/lang/String;Landroid/content/Context;)V"
private const val SHOW_SHEET = "Ls9/g;->e(Ljava/lang/Class;Landroidx/fragment/app/FragmentManager;Landroid/os/Bundle;)V"
private const val FRAGMENT_ACTIVITY = "Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;"
private const val SUBREDDIT_SELECTED = "Lh7/d0;"
private const val CHIPS = "Lcom/laurencedawson/reddit_sync/sections/posts/toolbar/chip_groups/"

val hideSyncRandomSubreddit = bytecodePatch(
    name = "Sync: hide random subreddit",
    description = "Hide the Random chip, the Random and Random NSFW actions and their visibility toggles, and show " +
        "\"$RANDOM_MESSAGE\" for r/random and r/randnsfw links instead of asking Reddit's retired random endpoints.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableClassDef.method(name: String, parameters: List<String>, returns: String): MutableMethod =
            methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns }
                ?: throw PatchException("Unsupported Sync method $type->$name.")
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(ref: String) = code().any { it.methodRef()?.toString() == ref }
        fun MutableMethod.callsNamed(owner: String, name: String) =
            code().any { it.methodRef()?.let { m -> m.definingClass == owner && m.name == name } == true }
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }
        fun MutableMethod.usesClass(type: String) = code().any {
            it.opcode == Opcode.CONST_CLASS && (it as ReferenceInstruction).reference.toString() == type
        }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target }
        }
        fun FiveRegisterInstruction.registers() = listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount)
        fun Instruction.fieldEndsWith(suffix: String) =
            (this as? ReferenceInstruction)?.reference?.toString()?.endsWith(suffix) == true

        // The only request: RandomProgressDialogBottomSheet (t9.m1).v4 sends RandomRequest (r8.d).
        val request = mutable("Lr8/d;", "RandomRequest.java")
        layout(request.methods.any { m -> m.implementation?.instructions?.let { code ->
            code.any { it.stringValue() == "r/random.json" } && code.any { it.stringValue() == "r/randnsfw.json" } } == true
        }, "Sync RandomRequest")
        val sheet = mutable(RANDOM_SHEET, "RandomProgressDialogBottomSheet.java")
        val send = sheet.method("v4", emptyList(), "V")
        if (send.code().none { it.opcode == Opcode.NEW_INSTANCE && (it as ReferenceInstruction).reference.toString() == "Lr8/d;" })
            throw PatchException("Random subreddit is already hidden.")
        val error = mutable("Lt9/m1\$b;", "RandomProgressDialogBottomSheet.java").method("onErrorResponse", listOf(VOLLEY_ERROR), "V")
        val dialog = "Landroidx/fragment/app/c;->z3()Landroid/app/Dialog;"
        val dismiss = "Lcom/google/android/material/bottomsheet/BottomSheetDialogFragment;->x3()V"
        layout(send.implementation!!.registerCount >= 2 && send.callsNamed("Lm8/a;", "c") &&
            error.hasStrings("Error grabbing random subreddit") && error.calls(dialog) && error.calls(dismiss) &&
            error.calls(STATIC_TOAST) && error.calls(FRAGMENT_ACTIVITY), "Sync random subreddit sheet")

        // Tapped links: LinkHandler.T (y7.a.T) opens the sheet for r/random and r/random_nsfw.
        val links = mutable(LINK_HANDLER, "LinkHandler.java").method("T", listOf("Landroid/content/Context;", "Ljava/lang/String;"), "V")
        layout(links.implementation!!.registerCount >= 3 && links.hasStrings("random", "random_nsfw") &&
            links.usesClass(RANDOM_SHEET) && links.calls(SHOW_SHEET) &&
            links.calls("$LINK_TYPES->n(Ljava/lang/String;)Z") && links.calls("$LINK_HANDLER->o(Ljava/lang/String;)Ljava/lang/String;") &&
            links.callsNamed("Lcom/laurencedawson/reddit_sync/ui/activities/CasualActivity;", "c1") &&
            links.code().first().let { it.opcode == Opcode.NEW_INSTANCE && it.registerA() == 0 }, "Sync subreddit link handler")

        // Selections (chip, actions, a user's own "random" entry): VerticalPostsFragment.onSubredditSelected.
        val posts = mutable("Lcom/laurencedawson/reddit_sync/ui/fragments/posts/VerticalPostsFragment;", "VerticalPostsFragment.java")
        val selected = posts.method("onSubredditSelected", listOf(SUBREDDIT_SELECTED), "V")
        layout(selected.implementation!!.registerCount >= 4 && selected.hasStrings("random", "random_nsfw") &&
            selected.usesClass(RANDOM_SHEET) && selected.calls(SHOW_SHEET) &&
            selected.code().first().let { first -> first.opcode == Opcode.IGET_OBJECT && first.registerA() == 0 &&
                first.fieldEndsWith("$SUBREDDIT_SELECTED->a:Ljava/lang/String;") },
            "Sync subreddit selection")

        // Actions (ActionsManager, t7.b): 5 = Random, 6 = Random NSFW. f says whether an action is on;
        // c is the list the actions sheet shows, edits and saves.
        val actions = mutable("Lt7/b;", "ActionsManager.java")
        val enabled = actions.method("f", listOf("I"), "Z")
        val list = actions.method("c", emptyList(), "Ljava/util/ArrayList;")
        layout(enabled.implementation!!.registerCount == 2 && enabled.hasStrings("Unknown action") &&
            enabled.code().first().let { it.opcode == Opcode.CONST_4 && it.registerA() == 0 } &&
            enabled.code().any { it.fieldEndsWith("->actionsRandom:Z") } &&
            enabled.code().any { it.fieldEndsWith("->actionsRandomNsfw:Z") } &&
            list.code().size == 2 && list.code()[0].opcode == Opcode.IGET_OBJECT && list.code()[0].registerA() == 0 &&
            list.code()[0].fieldEndsWith("Lt7/b;->a:Ljava/util/ArrayList;") &&
            list.code()[1].opcode == Opcode.RETURN_OBJECT && list.code()[1].registerA() == 0, "Sync ActionsManager")

        // The "Action visibility" menu (ActionsBottomSheetFragment.showMore): hide its Random toggles before it shows.
        val sheetActions = mutable("Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/bottom/ActionsBottomSheetFragment;",
            "ActionsBottomSheetFragment.java")
        val more = sheetActions.method("showMore", listOf("Landroid/view/View;"), "V")
        val moreCode = more.code()
        val show = moreCode.size - 2
        val listener = moreCode.getOrNull(show - 1) as? FiveRegisterInstruction
        val popup = (moreCode.getOrNull(show) as? FiveRegisterInstruction)?.registers()
        layout(more.hasStrings("Action visibility", "Random", "Random nsfw") &&
            moreCode.last().opcode == Opcode.RETURN_VOID && moreCode[show].methodRef()?.toString() == "Lm/e;->e()V" &&
            moreCode[show - 1].methodRef()?.let { it.definingClass == "Lm/e;" && it.name == "d" } == true &&
            listener?.registerCount == 2 && popup?.size == 1 && listener.registerC == popup.single() &&
            listener.registerD < 16 && popup.single() < 16 && !more.targeted(show) &&
            moreCode.any { it.methodRef()?.toString() == "Lm/e;->a()Landroid/view/Menu;" &&
                (it as FiveRegisterInstruction).registerC == popup.single() },
            "Sync action visibility menu")

        // The toolbar chip: ButterKnife binds the view whose click handler (onPreviewsClicked) selects "random".
        val chips = mutable("${CHIPS}DefaultSubredditChipGroup;", "DefaultSubredditChipGroup.java")
        val previews = chips.method("onPreviewsClicked", emptyList(), "V")
        layout(previews.hasStrings("random") && previews.code().any {
            it.opcode == Opcode.NEW_INSTANCE && (it as ReferenceInstruction).reference.toString() == SUBREDDIT_SELECTED
        }, "Sync random chip")
        val binding = mutable("${CHIPS}DefaultSubredditChipGroup_ViewBinding;", "DefaultSubredditChipGroup_ViewBinding.java")
        val bind = binding.methods.singleOrNull { it.name == "<init>" } ?: throw PatchException("Unsupported Sync chip binding.")
        val bindCode = bind.code()
        val label = bindCode.singleIndex("random chip binding") { bindCode[it].stringValue() == "method 'onPreviewsClicked'" }
        val stored = label + 3
        val chip = bindCode.getOrNull(label + 2)?.registerA()
        val spare = bindCode.getOrNull(stored + 1)
        val spareRegister = spare?.registerA()
        layout(bindCode.getOrNull(label + 1)?.methodRef()?.toString() == "Lq2/c;->c(Landroid/view/View;ILjava/lang/String;)Landroid/view/View;" &&
            bindCode[label + 2].opcode == Opcode.MOVE_RESULT_OBJECT && chip != null && chip < 16 &&
            bindCode.getOrNull(stored)?.let { it.opcode == Opcode.IPUT_OBJECT && it.registerA() == chip } == true &&
            spare?.opcode == Opcode.NEW_INSTANCE && spareRegister != null && spareRegister != chip && spareRegister < 16 &&
            !bind.targeted(stored + 1), "Sync random chip binding")

        // All layouts verified; edit.
        send.resetBody(send.implementation!!.registerCount, """
            invoke-virtual {p0}, $FRAGMENT_ACTIVITY
            move-result-object v0
            const-string v1, "$RANDOM_MESSAGE"
            invoke-static {v1, v0}, $STATIC_TOAST
            if-eqz v0, :done
            invoke-virtual {p0}, $dialog
            move-result-object v0
            if-eqz v0, :done
            invoke-virtual {p0}, $dismiss
            :done
            return-void
        """.trimIndent())
        links.addInstructionsWithLabels(0, """
            invoke-static {p1}, $LINK_TYPES->n(Ljava/lang/String;)Z
            move-result v0
            if-nez v0, :original
            invoke-static {p1}, $LINK_HANDLER->o(Ljava/lang/String;)Ljava/lang/String;
            move-result-object v0
            invoke-static {v0}, $RANDOM->isRandom(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :original
            const-string v0, "$RANDOM_MESSAGE"
            invoke-static {v0, p0}, $STATIC_TOAST
            return-void
        """.trimIndent(), ExternalLabel("original", links.code()[0]))
        selected.addInstructionsWithLabels(0, """
            iget-object v0, p1, $SUBREDDIT_SELECTED->a:Ljava/lang/String;
            invoke-static {v0}, $RANDOM->isRandom(Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :original
            invoke-virtual {p0}, $FRAGMENT_ACTIVITY
            move-result-object v1
            const-string v0, "$RANDOM_MESSAGE"
            invoke-static {v0, v1}, $STATIC_TOAST
            return-void
        """.trimIndent(), ExternalLabel("original", selected.code()[0]))
        enabled.addInstructionsWithLabels(0, """
            invoke-static {p0}, $RANDOM->isRandomAction(I)Z
            move-result v0
            if-eqz v0, :original
            const/4 v0, 0x0
            return v0
        """.trimIndent(), ExternalLabel("original", enabled.code()[0]))
        list.addInstructions(1, "invoke-static {v0}, $RANDOM->removeRandomActions(Ljava/util/List;)V")
        val menu = listener!!.registerD
        more.addInstructions(show, """
            invoke-virtual {v${popup!!.single()}}, Lm/e;->a()Landroid/view/Menu;
            move-result-object v$menu
            invoke-static {v$menu}, $RANDOM->hideRandomItems(Landroid/view/Menu;)V
        """.trimIndent())
        bind.addInstructions(stored + 1, """
            const/16 v$spareRegister, 0x8
            invoke-virtual {v$chip, v$spareRegister}, Landroid/view/View;->setVisibility(I)V
        """.trimIndent())
    }
}

private const val ARCHIVE_RESTORE = "Lapp/revanced/extension/synccompat/ArcticShiftRestore;"
private const val ARCHIVE_MESSAGE = "This comment isn't in the Arctic Shift archive."
private const val RESTORE_REQUEST = "Lr8/h;"
private const val COMMENT_SHEET = "Lt9/s;"
private const val SYNC_POST = "Lxa/d;"
private const val SHEET_ITEM = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/bottom/material_dialogs/base/AbstractSelectionDialogBottomSheet\$h;"
private const val QUEUE_REQUEST = "Lm8/a;->a(Lcom/android/volley/Request;)V"
private const val RESTORE_SWITCH = "Lt7/d0;->e()Z"
private const val AUTHOR_CHECK = "Lorg/apache/commons/lang3/StringUtils;->equalsAnyIgnoreCase(Ljava/lang/CharSequence;[Ljava/lang/CharSequence;)Z"

/** OkHttp and Volley members ArcticShiftRestore calls; each must exist in the base. */
private val ARCHIVE_MEMBERS = mapOf(
    OKHTTP_BUILDER to listOf("<init>()V", "followRedirects(Z)$OKHTTP_BUILDER", "followSslRedirects(Z)$OKHTTP_BUILDER",
        "connectTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER", "readTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER",
        "writeTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER", "callTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER",
        "build()$OKHTTP_CLIENT"),
    OKHTTP_CLIENT to listOf("newCall(Lokhttp3/Request;)Lokhttp3/Call;"),
    "Lokhttp3/Call;" to listOf("execute()Lokhttp3/Response;"),
    "Lokhttp3/Request;" to listOf("url()Lokhttp3/HttpUrl;"),
    "Lokhttp3/Request\$Builder;" to listOf("<init>()V", "url(Ljava/lang/String;)Lokhttp3/Request\$Builder;",
        "header(Ljava/lang/String;Ljava/lang/String;)Lokhttp3/Request\$Builder;", "get()Lokhttp3/Request\$Builder;",
        "build()Lokhttp3/Request;"),
    "Lokhttp3/HttpUrl;" to listOf("isHttps()Z", "host()Ljava/lang/String;", "encodedPath()Ljava/lang/String;"),
    "Lokhttp3/Response;" to listOf("code()I", "body()Lokhttp3/ResponseBody;", "request()Lokhttp3/Request;", "close()V"),
    "Lokhttp3/ResponseBody;" to listOf("contentLength()J", "byteStream()Ljava/io/InputStream;"),
    NETWORK to listOf("<init>([B)V"),
    "Lcom/android/volley/Response;" to listOf("isSuccess()Z"),
)

val restoreSyncCommentsFromArcticShift = bytecodePatch(
    name = "Sync: restore comments from Arctic Shift",
    description = "Send Sync's \"Restore comment\" lookup to the Arctic Shift archive instead of the retired Pushshift API, " +
        "show the action on every comment, not only [deleted] or [removed] ones, so an edited or Reddit-removed " +
        "comment's archived text can be shown too (without Sync Ultra, which can no longer be activated, " +
        "or Sync's retired server switch), and show \"$ARCHIVE_MESSAGE\" " +
        "when the archive has no copy. Only the comment ID is sent, over HTTPS, without Reddit authorization or cookies; " +
        "the restored text comes from that third-party archive.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableClassDef.method(name: String, parameters: List<String>, returns: String): MutableMethod =
            methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns }
                ?: throw PatchException("Unsupported Sync method $type->$name.")
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(ref: String) = code().any { it.methodRef()?.toString() == ref }
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target }
        }
        fun Instruction.fieldRef() = ((this as? ReferenceInstruction)?.reference as? FieldReference)?.toString()
        fun Instruction.registers() = (this as? FiveRegisterInstruction)?.let {
            listOf(it.registerC, it.registerD, it.registerE, it.registerF, it.registerG).take(it.registerCount)
        }

        // RestoreCommentRequest (r8.h): builds the Pushshift URL from Post.U() and parses
        // {"data":[{"id","author","body"}]}, the shape Arctic Shift answers in.
        val postId = "$SYNC_POST->U()Ljava/lang/String;"
        val request = mutable(RESTORE_REQUEST, "RestoreCommentRequest.java")
        val url = request.method("a", listOf(SYNC_POST), "Ljava/lang/String;")
        val parse = request.method("parseNetworkResponse", listOf(NETWORK), "Lcom/android/volley/Response;")
        request.method("<init>", listOf(SYNC_POST), "V")
        layout(request.superclass == "Lcom/android/volley/Request;" && AccessFlags.PUBLIC.isSet(parse.accessFlags) &&
            url.hasStrings("https://api.pushshift.io/reddit/comment/search/", "?ids=") && url.calls(postId) &&
            parse.hasStrings("data", "id", "author", "body") && parse.calls(postId) &&
            parse.calls("Lorg/json/JSONObject;->getJSONArray(Ljava/lang/String;)Lorg/json/JSONArray;"),
            "Sync RestoreCommentRequest")

        for ((type, members) in ARCHIVE_MEMBERS) {
            val clazz = classes.singleOrNull { it.type == type }
                ?: throw PatchException("Sync lacks $type. This patch targets Sync build 23033 only.")
            val present = clazz.methods.map { "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }.toSet()
            for (member in members) if (member !in present) {
                throw PatchException("Sync lacks $type->$member. This patch targets Sync build 23033 only.")
            }
        }

        // CommentMoreDialogBottomSheet (t9.s): r0 handles the tapped item; for "Restore comment" it
        // builds RestoreCommentRequest for Q0 (the comment) and queues it.
        val sheet = mutable(COMMENT_SHEET, "CommentMoreDialogBottomSheet.java")
        val click = sheet.method("r0", listOf(SHEET_ITEM), "V")
        val clickCode = click.code()
        if (clickCode.any { it.methodRef()?.definingClass == ARCHIVE_RESTORE })
            throw PatchException("Comments are already restored from Arctic Shift.")
        val queued = clickCode.singleIndex("RestoreCommentRequest queue call") {
            clickCode[it].methodRef()?.toString() == QUEUE_REQUEST &&
                clickCode.getOrNull(it - 1)?.methodRef()?.toString() == "$RESTORE_REQUEST-><init>($SYNC_POST)V"
        }
        val made = clickCode.getOrNull(queued - 3)
        val requestRegister = made?.registerA()
        val post = clickCode.getOrNull(queued - 2)
        val postRegister = post?.registerA()
        val leave = clickCode.getOrNull(queued + 1) as? BuilderOffsetInstruction
        val after = leave?.target?.location?.index
        layout(made?.opcode == Opcode.NEW_INSTANCE && (made as ReferenceInstruction).reference.toString() == RESTORE_REQUEST &&
            post?.opcode == Opcode.IGET_OBJECT && post?.fieldRef() == "$COMMENT_SHEET->Q0:$SYNC_POST" &&
            (post as TwoRegisterInstruction).registerB == click.implementation!!.registerCount - 2 &&
            requestRegister != null && postRegister != null && requestRegister != postRegister && requestRegister < 16 && postRegister < 16 &&
            clickCode[queued - 1].registers() == listOf(requestRegister, postRegister) && clickCode[queued].registers() == listOf(requestRegister) &&
            clickCode.subList(maxOf(0, queued - 9), queued - 3).any { it.fieldRef() == "$COMMENT_SHEET->e1:$SHEET_ITEM" } &&
            (leave?.opcode == Opcode.GOTO || leave?.opcode == Opcode.GOTO_16) && after != null &&
            clickCode.getOrNull(after)?.methodRef()?.name == "x3" && clickCode.getOrNull(after + 1)?.opcode == Opcode.RETURN_VOID &&
            !click.targeted(queued - 2) && !click.targeted(queued - 1) && !click.targeted(queued),
            "Sync restore comment action")

        // A4 builds the sheet: "Restore comment" needs Sync Ultra (uc.b.j) and the remote-config switch
        // ultra_restore (t7.d0.e), which only governed Sync's own Pushshift lookup. Sync records Ultra only
        // when its retired server sends a purchase message, so neither can be turned on any more: both
        // results are overridden for this item only. Between them Sync checks the author (Post.e) for
        // [deleted]/[removed]; that result is overridden too, so every comment offers the archive's copy
        // (an edited comment's first-archived text, or one Reddit removed but kept the author of).
        val menu = sheet.method("A4", emptyList(), "V")
        val menuCode = menu.code()
        val gate = menuCode.singleIndex("Restore comment server switch") { menuCode[it].methodRef()?.toString() == RESTORE_SWITCH }
        val switch = menuCode.getOrNull(gate + 1)?.takeIf { it.opcode == Opcode.MOVE_RESULT }?.registerA()
        val ultra = menuCode.indices.lastOrNull { it < gate && menuCode[it].methodRef()?.toString() == "Luc/b;->j()Z" }
        val ultraResult = ultra?.let { menuCode.getOrNull(it + 1) }?.takeIf { it.opcode == Opcode.MOVE_RESULT }?.registerA()
        fun Instruction.branch() = (this as? BuilderOffsetInstruction)?.target?.location?.instruction
        val label = menuCode.indices.firstOrNull { it > gate && menuCode[it].stringValue() == "Restore comment" }
        val stored = menuCode.indices.firstOrNull { it > gate && menuCode[it].fieldRef() == "$COMMENT_SHEET->e1:$SHEET_ITEM" }
        val author = ultra?.let { u -> menuCode.indices.singleOrNull { it in u + 3 until gate && menuCode[it].methodRef()?.toString() == AUTHOR_CHECK } }
        val authorResult = author?.let { menuCode.getOrNull(it + 1) }?.takeIf { it.opcode == Opcode.MOVE_RESULT }?.registerA()
        val loaded = author?.let { a -> menuCode.indices.lastOrNull { it < a && menuCode[it].methodRef()?.toString() == "$SYNC_POST->e()Ljava/lang/String;" } }
        val sheetPost = loaded?.let { menuCode.getOrNull(it - 1) }?.takeIf { it.opcode == Opcode.IGET_OBJECT && it.fieldRef() == "$COMMENT_SHEET->Q0:$SYNC_POST" }
        layout(author != null && authorResult != null && authorResult < 16 && sheetPost != null &&
            menuCode.getOrNull(author + 2)?.let { it.opcode == Opcode.IF_EQZ && it.registerA() == authorResult &&
                it.branch() != null && it.branch() === menuCode.getOrNull(gate + 2)?.branch() } == true &&
            !menu.targeted(author + 1) && !menu.targeted(author + 2),
            "Sync restore comment author check")
        layout(switch != null && switch < 16 && menuCode.getOrNull(gate + 2)?.let {
                it.opcode == Opcode.IF_EQZ && it.registerA() == switch } == true &&
            ultra != null && gate - ultra < 24 && label != null && label - gate < 6 && stored != null && stored - gate < 12 &&
            ultraResult != null && ultraResult < 16 && menuCode.getOrNull(ultra + 2)?.let {
                it.opcode == Opcode.IF_EQZ && it.registerA() == ultraResult && it.branch() != null &&
                    it.branch() === menuCode[gate + 2].branch() } == true &&
            menuCode.subList(ultra + 3, gate).any { it.stringValue() == "[deleted]" } &&
            menu.hasStrings("[removed]", "[deleted]") && !menu.targeted(gate + 2) && !menu.targeted(ultra + 2),
            "Sync restore comment menu")

        // All layouts verified; edit.
        menu.addInstructions(gate + 2, "const/4 v$switch, 0x1")
        menu.addInstructions(author!! + 2, "const/4 v$authorResult, 0x1")
        menu.addInstructions(ultra!! + 2, "const/4 v$ultraResult, 0x1")
        click.replaceInstruction(queued, "invoke-virtual {v$postRegister}, $postId")
        click.addInstructions(queued + 1, """
            move-result-object v$postRegister
            invoke-static {v$requestRegister, v$postRegister}, $ARCHIVE_RESTORE->restore(Ljava/lang/Object;Ljava/lang/String;)V
        """.trimIndent())
    }
}

private const val POST_SHEET = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/bottom/PostMoreBottomSheetFragment;"
private const val MATERIAL_ROW = "Lcom/laurencedawson/reddit_sync/ui/views/core/MaterialRow;"
private const val REDDIT_PROVIDER = "Lcom/laurencedawson/reddit_sync/provider/RedditProvider;"
private const val POST_NOT_ARCHIVED = "This post isn't in the Arctic Shift archive."

/** Sync members ArcticShiftRestore calls to add and run "Restore post"; each must exist, public, in the base. */
private val POST_RESTORE_MEMBERS = mapOf(
    MATERIAL_ROW to listOf("<init>(Landroid/content/Context;)V", "k(Ljava/lang/CharSequence;)V", "d(I)V"),
    "Lcom/google/android/material/bottomsheet/BottomSheetDialogFragment;" to listOf("x3()V"),
    "Ld7/f;" to listOf("r(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"),
    "Lwc/p;" to listOf("a(Ljava/lang/String;)Ljava/lang/String;"),
    "Lc9/f;" to listOf("a(Ljava/lang/String;)Ljava/lang/String;"),
)

val restoreSyncPostsFromArcticShift = bytecodePatch(
    name = "Sync: restore posts from Arctic Shift",
    description = "Add \"Restore post\" to Sync's post options for every post, not only [deleted] or [removed] ones, " +
        "and fill in the author, title and text from the Arctic Shift archive, " +
        "as Restore comment does for comments; show \"$POST_NOT_ARCHIVED\" when the archive has no copy. " +
        "Only the post ID is sent, over HTTPS, without Reddit authorization or cookies; the restored text comes from that " +
        "third-party archive.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun Instruction.fieldRef() = ((this as? ReferenceInstruction)?.reference as? FieldReference)?.toString()
        fun Instruction.registers() = (this as? FiveRegisterInstruction)?.let {
            listOf(it.registerC, it.registerD, it.registerE, it.registerF, it.registerG).take(it.registerCount)
        }

        // The archive client and the Sync members the helper calls for posts.
        for ((type, members) in ARCHIVE_MEMBERS + POST_RESTORE_MEMBERS) {
            val clazz = classes.singleOrNull { it.type == type }
                ?: throw PatchException("Sync lacks $type. This patch targets Sync build 23033 only.")
            val present = clazz.methods.filter { AccessFlags.PUBLIC.isSet(it.accessFlags) }
                .map { "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }.toSet()
            for (member in members) if (member !in present) {
                throw PatchException("Sync lacks $type->$member. This patch targets Sync build 23033 only.")
            }
        }
        val provider = classes.singleOrNull { it.type == REDDIT_PROVIDER && it.sourceFile == "RedditProvider.java" }
        val row = classes.singleOrNull { it.type == MATERIAL_ROW && it.sourceFile == "MaterialRow.java" }
        val post = classes.singleOrNull { it.type == SYNC_POST }
        layout(provider != null && listOf("q", "B").all { name -> provider.fields.any {
                it.name == name && it.type == "Landroid/net/Uri;" &&
                    AccessFlags.PUBLIC.isSet(it.accessFlags) && AccessFlags.STATIC.isSet(it.accessFlags) } } &&
            row?.superclass == "Landroid/widget/LinearLayout;" &&
            post != null && listOf("U()Ljava/lang/String;", "Y0()I").all { getter ->
                post.methods.any { "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" == getter } },
            "Sync post restore members")

        // PostMoreBottomSheetFragment.o2 builds the post options sheet: each MaterialRow is bound, then
        // Share gets its more-button listener and o2 returns. "Restore post" is added there, above Share.
        val sheetClass = classes.singleOrNull { it.type == POST_SHEET && it.sourceFile == "PostMoreBottomSheetFragment.java" }
            ?: throw PatchException("Expected Sync PostMoreBottomSheetFragment.java was not found. This patch targets build 23033 only.")
        val sheet = proxy(sheetClass).mutableClass
        val built = sheet.methods.singleOrNull {
            it.name == "o2" && it.parameterTypes == listOf("Landroid/view/View;", "Landroid/os/Bundle;") && it.returnType == "V"
        } ?: throw PatchException("Unsupported Sync method $POST_SHEET->o2.")
        val code = built.implementation!!.instructions
        if (code.any { it.methodRef()?.definingClass == ARCHIVE_RESTORE })
            throw PatchException("Posts are already restored from Arctic Shift.")
        val end = code.lastIndex
        val registers = built.implementation!!.registerCount
        val self = registers - 3
        // Sync ends: iget-object row, p0, mShare; new-instance + <init> of the listener; row.f(listener); return-void.
        val listener = code.getOrNull(end - 1)
        val share = code.getOrNull(end - 4)
        layout(code.getOrNull(end)?.opcode == Opcode.RETURN_VOID &&
            listener?.registers()?.firstOrNull() == share?.registerA() &&
            code.getOrNull(end - 3)?.opcode == Opcode.NEW_INSTANCE &&
            code.getOrNull(end - 2)?.methodRef()?.name == "<init>" &&
            (end - 3 until end).none { n -> code[n].registerA() == share?.registerA() && code[n].opcode != Opcode.INVOKE_VIRTUAL } &&
            code.count { it.opcode == Opcode.RETURN_VOID } == 1 &&
            code.none { it is BuilderOffsetInstruction && it.target.location.instruction === code[end] } &&
            !AccessFlags.STATIC.isSet(built.accessFlags) && registers <= 16 && self >= 4 &&
            listener?.methodRef()?.toString() == "$MATERIAL_ROW->f(Landroid/view/View\$OnClickListener;)V" &&
            share?.opcode == Opcode.IGET_OBJECT && share.fieldRef() == "$POST_SHEET->mShare:$MATERIAL_ROW" &&
            (share as TwoRegisterInstruction).registerB == self &&
            sheet.fields.any { it.name == "mShare" && it.type == MATERIAL_ROW } &&
            sheet.fields.any { it.name == "P0" && it.type == SYNC_POST } &&
            code.any { it.opcode == Opcode.IGET_OBJECT && it.fieldRef() == "$POST_SHEET->P0:$SYNC_POST" },
            "Sync post options sheet")

        // All layouts verified; edit. v0-v3 are free once o2 has finished.
        built.addInstructions(end, """
            move-object/from16 v0, p0
            iget-object v1, p0, $POST_SHEET->mShare:$MATERIAL_ROW
            iget-object v3, p0, $POST_SHEET->P0:$SYNC_POST
            invoke-virtual {v3}, $SYNC_POST->U()Ljava/lang/String;
            move-result-object v2
            invoke-virtual {v3}, $SYNC_POST->Y0()I
            move-result v3
            invoke-static/range {v0 .. v3}, $ARCHIVE_RESTORE->offerPost(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;I)V
        """.trimIndent())
    }
}

private const val ARCHIVED_PROFILE = "Lapp/revanced/extension/synccompat/ArchivedProfile;"
private const val POSTS_REQUEST = "Ly8/k0;"
private const val POSTS_HELPER = "Ld7/d;"

/** NetworkResponse members ArchivedProfile reads or calls; each must exist in the base. */
private val PROFILE_RESPONSE_FIELDS = listOf("statusCode:I", "data:[B", "allHeaders:Ljava/util/List;", "networkTimeMs:J")

// Both named patches install the same hooks once. Without the automatic option, the
// parser may only use the archive after an explicit profile menu selection.
private val syncArchiveHooks = bytecodePatch {
    dependsOn(extensionPatch)
    apply {
        val found = classes.singleOrNull { it.type == POSTS_REQUEST && it.sourceFile == "OAuthPostsRequest.java" }
            ?: throw PatchException("Expected Sync OAuthPostsRequest.java was not found. This patch targets build 23033 only.")
        val request = proxy(found).mutableClass
        fun method(name: String, parameters: List<String>, returns: String): MutableMethod =
            request.methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns }
                ?: throw PatchException("Unsupported Sync method $POSTS_REQUEST->$name.")
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(ref: String) = code().any { it.methodRef()?.toString() == ref }
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }

        // OAuthPostsRequest.b turns the listing name user###<Section>###<name>###null (MaterialPostsHelper, d7.d)
        // into user/<name>/<Section>.json?sort=…[&after=<fullname>&limit=25], the URL ArchivedProfile reads.
        val url = method("b", listOf("Landroid/content/Context;", "Ljava/lang/String;", "Ljava/lang/String;", "Lo8/g;",
            "Ljava/lang/String;", "Ljava/lang/String;"), "Ljava/lang/String;")
        layout(AccessFlags.STATIC.isSet(url.accessFlags) && url.hasStrings("user/", "/", ".json", "?sort=", "after=", "&limit=25") &&
            listOf("J", "u", "v").all { name -> url.code().any {
                it.methodRef()?.let { m -> m.definingClass == POSTS_HELPER && m.name == name && m.parameterTypes == listOf("Ljava/lang/String;") } == true
            } }, "Sync profile listing URL")

        // parseNetworkResponse reads the listing (data.children by kind, data.after) and parses each child
        // with PostParserHelper (c9.c); Reddit's answer is first read from its parameter.
        val parse = method("parseNetworkResponse", listOf(NETWORK), "Lcom/android/volley/Response;")
        val code = parse.code()
        if (code.any { it.methodRef()?.definingClass == ARCHIVED_PROFILE })
            throw PatchException("Hidden profiles are already shown from Arctic Shift.")
        val registers = parse.implementation!!.registerCount
        val self = registers - 2
        val response = registers - 1
        layout(request.superclass == "Lx8/a;" && !AccessFlags.STATIC.isSet(parse.accessFlags) && registers >= 5 && code.isNotEmpty() &&
            code.none { it is BuilderOffsetInstruction && it.target.location.index == 0 } &&
            parse.implementation!!.tryBlocks.none { it.startCodeAddress == 0 } &&
            parse.hasStrings("data", "children", "kind", "after") &&
            code.any { (it as? ReferenceInstruction)?.reference?.toString() == "$NETWORK->data:[B" } &&
            code.any { it.methodRef()?.let { m -> m.definingClass == "Lc9/c;" && m.name == "b" } == true },
            "Sync OAuthPostsRequest parser")

        val network = classes.singleOrNull { it.type == NETWORK }
            ?: throw PatchException("Sync lacks $NETWORK. This patch targets Sync build 23033 only.")
        val fields = network.fields.map { "${it.name}:${it.type}" }.toSet()
        for (field in PROFILE_RESPONSE_FIELDS) if (field !in fields)
            throw PatchException("Sync lacks $NETWORK->$field. This patch targets Sync build 23033 only.")
        val members = ARCHIVE_MEMBERS.filterKeys { it != NETWORK && it != "Lcom/android/volley/Response;" } +
            (NETWORK to listOf("<init>(I[BZJLjava/util/List;)V")) +
            ("Lcom/android/volley/Request;" to listOf("getUrl()Ljava/lang/String;", "cancel()V"))
        for ((type, wanted) in members) {
            val clazz = classes.singleOrNull { it.type == type }
                ?: throw PatchException("Sync lacks $type. This patch targets Sync build 23033 only.")
            val present = clazz.methods.map { "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }.toSet()
            for (member in wanted) if (member !in present)
                throw PatchException("Sync lacks $type->$member. This patch targets Sync build 23033 only.")
        }

        val account = classes.singleOrNull { it.type == ACCOUNT_SINGLETON && it.sourceFile == "AccountSingleton.java" }
            ?: throw PatchException("Missing Sync account singleton")
        val change = proxy(account).mutableClass.methods.singleOrNull {
            it.name == "l" && it.parameterTypes == listOf("Ljava/lang/String;", "Ljava/lang/String;", "Z") &&
                it.returnType == "V" && !AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported Sync account switch")
        val username = change.implementation!!.registerCount - 3
        val assigned = change.code().indices.singleOrNull { i ->
            val insn = change.code()[i]
            insn.opcode == Opcode.IPUT_OBJECT && (insn as ReferenceInstruction).reference.toString() ==
                "$ACCOUNT_SINGLETON->a:Ljava/lang/String;" && (insn as TwoRegisterInstruction).registerA == username
        } ?: throw PatchException("Unsupported Sync username assignment")
        layout(change.hasStrings("username"), "Sync account username")
        val constructor = request.methods.singleOrNull { it.name == "<init>" }
            ?: throw PatchException("Unsupported Sync listing constructor")
        val init = constructor.code().indices.singleOrNull { i ->
            val insn = constructor.code()[i]
            insn.opcode == Opcode.INVOKE_DIRECT_RANGE &&
                (insn as com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction).startRegister == 0 &&
                insn.methodRef()?.toString() == "Lx8/a;-><init>(Landroid/content/Context;ILjava/lang/String;Lcom/android/volley/Response\$Listener;Lcom/android/volley/Response\$ErrorListener;)V"
        } ?: throw PatchException("Unsupported Sync listing request initialization")
        change.addInstructions(assigned + 1,
            "invoke-static {v$username}, $ARCHIVED_PROFILE->accountChanged(Ljava/lang/String;)V")
        // After super(), v0 is the initialized request and v3 is its URL.
        constructor.addInstructions(init + 1,
            "invoke-static {v0, v3}, $ARCHIVED_PROFILE->begin(Ljava/lang/Object;Ljava/lang/String;)V")
        // v0 through v2 are free at parser entry.
        parse.addInstructions(0, """
            invoke-virtual/range {v$self .. v$self}, Lcom/android/volley/Request;->getUrl()Ljava/lang/String;
            move-result-object v0
            move-object/from16 v1, v$response
            move-object/from16 v2, v$self
            invoke-static {v2, v0, v1}, $ARCHIVED_PROFILE->manualResponse(Ljava/lang/Object;Ljava/lang/String;$NETWORK)$NETWORK
            move-result-object v1
            if-nez v1, :current
            invoke-virtual {v2}, Lcom/android/volley/Request;->cancel()V
            new-instance v0, Lcom/android/volley/VolleyError;
            invoke-direct {v0}, Lcom/android/volley/VolleyError;-><init>()V
            invoke-static {v0}, Lcom/android/volley/Response;->error(Lcom/android/volley/VolleyError;)Lcom/android/volley/Response;
            move-result-object v0
            return-object v0
            :current
            move-object/from16 v$response, v1
        """.trimIndent())
    }
}

val showHiddenSyncProfilesFromArcticShift = bytecodePatch(
    name = "Sync: show hidden profile history from Arctic Shift",
    description = "Enabled by default. When Reddit answers a profile's Overview, Comments or Submitted tab with nothing, as it does for users who " +
        "hide their posts and comments, show that user's posts and comments archived by Arctic Shift instead, newest first, " +
        "read by Sync's own parser, with a message saying where they come from. Every other listing is unchanged. Only the " +
        "username (and, when scrolling, a timestamp or one post or comment ID) is sent, over HTTPS, without Reddit " +
        "authorization or cookies; the archived copies come from that third-party archive, not from Reddit.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(syncArchiveHooks)
    apply {
        val request = classes.singleOrNull { it.type == POSTS_REQUEST }
            ?: throw PatchException("Missing profile request")
        val parse = proxy(request).mutableClass.methods.singleOrNull {
            it.name == "parseNetworkResponse" && it.parameterTypes == listOf(NETWORK)
        } ?: throw PatchException("Missing profile parser")
        val signature = "(Ljava/lang/Object;Ljava/lang/String;$NETWORK)$NETWORK"
        val code = parse.implementation!!.instructions
        val index = code.indices.singleOrNull {
            code[it].methodRef()?.toString() == "$ARCHIVED_PROFILE->manualResponse$signature"
        } ?: throw PatchException("Missing manual profile hook or automatic fallback already installed")
        val call = code[index] as FiveRegisterInstruction
        parse.replaceInstruction(index,
            "invoke-static {v${call.registerC}, v${call.registerD}, v${call.registerE}}, $ARCHIVED_PROFILE->response$signature")
    }
}

private const val PROFILE_SHEET = "Lt9/l1;"
private const val SELECTION_SHEET = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/bottom/material_dialogs/base/AbstractSelectionDialogBottomSheet;"
private const val SHEET_USER = "Ls9/f;->Y3()Ljava/lang/String;"
private const val PROFILE_LISTING = "Ld7/d;->g(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;"

val showSyncProfilesFromArcticShiftOnDemand = bytecodePatch(
    name = "Sync: show profile history from Arctic Shift on demand",
    description = "For manual-only access, disable the separate hidden profile patch. Add \"Show Arctic Shift archive\" to a profile's section menu (Overview, Comments, Submitted...). It shows " +
        "that user's Overview, Comments and Submitted from the Arctic Shift archive even when Reddit lists some items, " +
        "so posts and comments the user hid from their profile (for example from chosen communities) appear; " +
        "\"Show Reddit's profile\" turns it off. Only the username (and, when scrolling, a timestamp or one ID) is sent, " +
        "as for empty profiles; the archived copies come from that third-party archive, not from Reddit.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(syncArchiveHooks)
    apply {
        fun Instruction.fieldRef() = ((this as? ReferenceInstruction)?.reference as? FieldReference)?.toString()
        fun Instruction.registers() = (this as? FiveRegisterInstruction)?.let {
            listOf(it.registerC, it.registerD, it.registerE, it.registerF, it.registerG).take(it.registerCount)
        }
        fun signatures(type: String) = (classes.singleOrNull { it.type == type }
            ?: throw PatchException("Sync lacks $type. This patch targets Sync build 23033 only."))
            .let { clazz -> clazz.methods.map { "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" to it.accessFlags } +
                clazz.fields.map { "${it.name}:${it.type}" to it.accessFlags } }
        fun need(type: String, member: String, static: Boolean = false) {
            val flags = signatures(type).firstOrNull { it.first == member }?.second
            if (flags == null || !AccessFlags.PUBLIC.isSet(flags) || AccessFlags.STATIC.isSet(flags) != static)
                throw PatchException("Sync lacks $type->$member. This patch targets Sync build 23033 only.")
        }
        // The section sheet's item: a title (b), an icon (a) and Sync's highlight for the chosen item (q).
        need(SELECTION_ITEM, "<init>(Ljava/lang/String;)V")
        need(SELECTION_ITEM, "a:I")
        need(SELECTION_ITEM, "b:Ljava/lang/String;")
        need(SELECTION_ITEM, "q:Z")
        need(SELECTION_SHEET, "t4($SELECTION_ITEM)$SELECTION_ITEM")
        need("Ls9/f;", "Y3()Ljava/lang/String;")

        // ProfileSectionSelectionDialogBottomSheet: A4 lists Overview, Comments, Submitted (and, on your own
        // profile, more); r0 posts the chosen section for the profile's user and closes the sheet.
        val found = classes.singleOrNull { it.type == PROFILE_SHEET && it.sourceFile == "ProfileSectionSelectionDialogBottomSheet.java" }
            ?: throw PatchException("Expected Sync ProfileSectionSelectionDialogBottomSheet.java was not found. This patch targets build 23033 only.")
        val sheet = proxy(found).mutableClass
        fun method(name: String, parameters: List<String>): MutableMethod =
            sheet.methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == "V" }
                ?: throw PatchException("Unsupported Sync method $PROFILE_SHEET->$name.")
        val items = method("A4", listOf())
        val chosen = method("r0", listOf(SELECTION_ITEM))
        if ((items.implementation!!.instructions + chosen.implementation!!.instructions)
                .any { it.methodRef()?.definingClass == ARCHIVED_PROFILE })
            throw PatchException("Profiles already offer the Arctic Shift archive.")

        val list = items.implementation!!.instructions
        val end = list.lastIndex
        layout(sheet.superclass == SELECTION_SHEET && !AccessFlags.STATIC.isSet(items.accessFlags) &&
            items.implementation!!.registerCount >= 3 && list.getOrNull(end)?.opcode == Opcode.RETURN_VOID &&
            list.count { it.opcode == Opcode.RETURN_VOID } == 1 && list.none { it.opcode == Opcode.THROW } &&
            items.implementation!!.tryBlocks.isEmpty() &&
            listOf("Overview", "Comments", "Submitted").all { name -> list.any { it.stringValue() == name } } &&
            list.any { it.methodRef()?.toString() == "$SELECTION_SHEET->t4($SELECTION_ITEM)$SELECTION_ITEM" } &&
            list.any { it.methodRef()?.toString() == SHEET_USER },
            "Sync profile section list")

        // r0: user = Y3(); title = item.b; Sync posts SubredditSelectedEvent(d7.d.g(user, title)).
        val code = chosen.implementation!!.instructions
        val read = code.indexOfFirst { it.opcode == Opcode.IGET_OBJECT && it.fieldRef() == "$SELECTION_ITEM->b:Ljava/lang/String;" }
        val title = code.getOrNull(read)?.registerA()
        val listing = code.getOrNull(read + 1)
        val user = listing?.registers()?.firstOrNull()
        val userSet = (0 until read).lastOrNull { n -> code[n].registerA() == user }
        layout(read > 0 && code.count { it.fieldRef() == "$SELECTION_ITEM->b:Ljava/lang/String;" } == 1 &&
            !AccessFlags.STATIC.isSet(chosen.accessFlags) &&
            listing?.opcode == Opcode.INVOKE_STATIC && listing.methodRef()?.toString() == PROFILE_LISTING &&
            listing.registers() == listOf(user, title) && user != null && title != null && user < 16 && title < 16 &&
            userSet != null && userSet > 0 && code[userSet].opcode == Opcode.MOVE_RESULT_OBJECT &&
            code[userSet - 1].methodRef()?.toString() == SHEET_USER &&
            code.none { it is BuilderOffsetInstruction && it.target.location.index in read + 1..read + 1 } &&
            chosen.implementation!!.tryBlocks.isEmpty() &&
            code.any { it.methodRef()?.toString() == SHEET_DISMISS },
            "Sync profile section choice")

        // All layouts verified; edit. A4's only return-void becomes the archive row, then the return, so
        // Sync's branch past the own-profile sections (Upvoted, Saved...) reaches the row too.
        items.replaceInstruction(end, "invoke-virtual {p0}, $SHEET_USER")
        items.addInstructions(end + 1, """
            move-result-object v0
            invoke-static {v0}, $ARCHIVED_PROFILE->archiveRow(Ljava/lang/String;)Ljava/lang/String;
            move-result-object v0
            if-eqz v0, :done
            new-instance v1, $SELECTION_ITEM
            invoke-direct {v1, v0}, $SELECTION_ITEM-><init>(Ljava/lang/String;)V
            invoke-static {v0}, $ARCHIVED_PROFILE->archiveShown(Ljava/lang/String;)Z
            move-result v0
            iput-boolean v0, v1, $SELECTION_ITEM->q:Z
            invoke-static {}, $ARCHIVED_PROFILE->archiveIcon()I
            move-result v0
            iput v0, v1, $SELECTION_ITEM->a:I
            invoke-virtual {p0, v1}, $SELECTION_SHEET->t4($SELECTION_ITEM)$SELECTION_ITEM
            :done
            return-void
        """.trimIndent())
        // The chosen title passes through the helper: a section unchanged, the archive row toggled and
        // replaced by the section to reload.
        chosen.addInstructions(read + 1, """
            invoke-static {v$user, v$title}, $ARCHIVED_PROFILE->section(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v$title
        """.trimIndent())
    }
}

private const val DOWNLOAD_MANIFEST = "Lapp/revanced/extension/synccompat/VideoDownloadManifest;"
private const val DOWNLOAD_PORT = "Lapp/revanced/extension/syncforreddit/FixRedditVideoDownloadPatch;"
private const val VIDEO_REQUEST = "Lr8/g;"
private const val VIDEO_DESCRIPTION = "Lo8/h;"
private const val VIDEO_JOB = "Lcom/laurencedawson/reddit_sync/jobs/media/DownloadRedditVideoJob"
private const val CACHE_ENTRY = "Lcom/android/volley/Cache\$Entry;"
private const val VOLLEY_RESPONSE = "Lcom/android/volley/Response;"

val fixSyncVideoDownloadManifests = bytecodePatch(
    name = "Sync: fix video download manifests",
    description = "Choose the video and audio files Sync's Reddit video download saves from DASH manifests with " +
        "namespace prefixes, mimeType or contentType on the AdaptationSet or Representation, and missing or invalid " +
        "bandwidths, before Sync's own manifest parser can fail. A silent video saves the video alone; a manifest " +
        "without a single-file video track shows Sync's \"No valid video files found\" instead of saving audio or a " +
        "broken file. Playback is not changed.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(fixVideoDownloadsPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableClassDef.method(name: String, parameters: List<String>, returns: String): MutableMethod =
            methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns }
                ?: throw PatchException("Unsupported Sync method $type->$name.")
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(ref: String) = code().any { it.methodRef()?.toString() == ref }
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }

        // RedditVideoRequest (r8.g): Sync's own MPD loop, then the bundled port's getLinks, then
        // RedditVideoDescription (o8.h) built from Sync's video ID (field c) and cached for an hour.
        val request = mutable(VIDEO_REQUEST, "RedditVideoRequest.java")
        val parse = request.method("parseNetworkResponse", listOf(NETWORK), VOLLEY_RESPONSE)
        val code = parse.code()
        if (code.any { it.methodRef()?.definingClass == DOWNLOAD_MANIFEST })
            throw PatchException("Video download manifests are already fixed.")
        layout(code.any { it.methodRef()?.toString() == "$DOWNLOAD_PORT->getLinks([B)[Ljava/lang/String;" },
            "Fix video downloads hook")
        layout(request.superclass == "Lcom/android/volley/Request;" && parse.implementation!!.registerCount == 10 &&
            request.fields.any { it.name == "c" && it.type == "Ljava/lang/String;" } &&
            code.first().let { it.opcode == Opcode.CONST_STRING && it.stringValue() == "RVD" } &&
            parse.hasStrings("AdaptationSet", "DASH_audio") &&
            parse.calls("$VIDEO_DESCRIPTION-><init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V") &&
            parse.calls("Ld9/a;->a(${NETWORK}J)$CACHE_ENTRY") &&
            parse.calls("$VOLLEY_RESPONSE->success(Ljava/lang/Object;$CACHE_ENTRY)$VOLLEY_RESPONSE") &&
            parse.calls("$VOLLEY_RESPONSE->error($VOLLEY_ERROR)$VOLLEY_RESPONSE"), "Sync video download parser")

        // The description keeps an http(s) URL as given and treats an empty audio as none; the job's
        // listener (DownloadRedditVideoJob$b) shows "No valid video files found" when it has no video.
        val description = mutable(VIDEO_DESCRIPTION, "RedditVideoDescription.java")
        description.method("<init>", listOf("Ljava/lang/String;", "Ljava/lang/String;", "Ljava/lang/String;"), "V").let {
            layout(it.hasStrings("http", "https://v.redd.it/") && description.fields.any { f -> f.name == "a" && f.type == "Ljava/lang/String;" },
                "Sync RedditVideoDescription")
        }
        val listener = mutable("$VIDEO_JOB\$b;", "DownloadRedditVideoJob.java").method("a", listOf(VIDEO_DESCRIPTION), "V")
        layout(listener.hasStrings("No valid video files found") && listener.calls("$VIDEO_DESCRIPTION->a()Z"),
            "Sync video download listener")
        val parseError = classes.singleOrNull { it.type == "Lcom/android/volley/ParseError;" }
        layout(parseError?.methods?.any { it.name == "<init>" && it.parameterTypes.isEmpty() } == true, "Volley ParseError")

        // All layouts verified; answer from the helper before Sync's own loop runs. Its result returns
        // directly, so Sync's loop and the port's hook after it are no longer reached.
        parse.addInstructionsWithLabels(0, """
            iget-object v0, p1, $NETWORK->data:[B
            invoke-virtual {p0}, Lcom/android/volley/Request;->getUrl()Ljava/lang/String;
            move-result-object v1
            invoke-static {v0, v1}, $DOWNLOAD_MANIFEST->links([BLjava/lang/String;)[Ljava/lang/String;
            move-result-object v0
            if-nez v0, :links
            new-instance v0, Lcom/android/volley/ParseError;
            invoke-direct {v0}, Lcom/android/volley/ParseError;-><init>()V
            invoke-static {v0}, $VOLLEY_RESPONSE->error($VOLLEY_ERROR)$VOLLEY_RESPONSE
            move-result-object v0
            return-object v0
            :links
            const/4 v1, 0x0
            aget-object v2, v0, v1
            const/4 v1, 0x1
            aget-object v3, v0, v1
            new-instance v0, $VIDEO_DESCRIPTION
            iget-object v1, p0, $VIDEO_REQUEST->c:Ljava/lang/String;
            invoke-direct {v0, v1, v2, v3}, $VIDEO_DESCRIPTION-><init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V
            if-nez v2, :cache
            const/4 v1, 0x0
            iput-object v1, v0, $VIDEO_DESCRIPTION->a:Ljava/lang/String;
            :cache
            const-wide/32 v1, 0x36ee80
            invoke-static {p1, v1, v2}, Ld9/a;->a(${NETWORK}J)$CACHE_ENTRY
            move-result-object v1
            invoke-static {v0, v1}, $VOLLEY_RESPONSE->success(Ljava/lang/Object;$CACHE_ENTRY)$VOLLEY_RESPONSE
            move-result-object v0
            return-object v0
        """.trimIndent())
    }
}

private const val IMAGE_UPLOAD = "Lapp/revanced/extension/synccompat/RedditImageUpload;"
private const val UPLOAD_MANAGER = "Lu8/d;"
private const val IMGUR_REQUEST = "Lu8/c;"
private const val IMGUR_CHECK = "Lu8/a;"
private const val IMGUR_ERROR = "Lu8/b;"
private const val SYNC_REQUEST = "Lx8/a;"
private const val REQUEST_MANAGER = "Lm8/a;"
private const val COMMENT_REQUEST = "Ly8/e;"
private const val SUBMIT_REQUEST = "Ly8/x0;"
private const val ACCOUNT_SINGLETON = "Lcom/laurencedawson/reddit_sync/singleton/a;"
private const val EDITOR_VIEW = "Lcom/laurencedawson/reddit_sync/ui/views/editor/EditorView;"
private const val INSERT_IMAGE_DIALOG = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/InsertImageDialogFragment;"
private const val VOLLEY_LISTENER = "Lcom/android/volley/Response\$Listener;"
private const val VOLLEY_ERROR_LISTENER = "Lcom/android/volley/Response\$ErrorListener;"
private const val UPLOAD_ARGS = "Landroid/content/Context;Landroid/net/Uri;$VOLLEY_LISTENER$VOLLEY_ERROR_LISTENER"

/** OkHttp and Volley members RedditImageUpload calls; each must exist in the base. */
private val IMAGE_UPLOAD_MEMBERS = mapOf(
    OKHTTP_BUILDER to listOf("<init>()V", "followRedirects(Z)$OKHTTP_BUILDER", "followSslRedirects(Z)$OKHTTP_BUILDER",
        "connectTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER", "readTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER",
        "writeTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER", "callTimeout(JLjava/util/concurrent/TimeUnit;)$OKHTTP_BUILDER",
        "build()$OKHTTP_CLIENT"),
    OKHTTP_CLIENT to listOf("newCall(Lokhttp3/Request;)Lokhttp3/Call;",
        "newWebSocket(Lokhttp3/Request;Lokhttp3/WebSocketListener;)Lokhttp3/WebSocket;"),
    "Lokhttp3/Call;" to listOf("execute()Lokhttp3/Response;", "cancel()V"),
    "Lokhttp3/Request\$Builder;" to listOf("<init>()V", "url(Ljava/lang/String;)Lokhttp3/Request\$Builder;",
        "post(Lokhttp3/RequestBody;)Lokhttp3/Request\$Builder;", "build()Lokhttp3/Request;"),
    "Lokhttp3/Request;" to listOf("url()Lokhttp3/HttpUrl;"),
    "Lokhttp3/HttpUrl;" to listOf("isHttps()Z", "host()Ljava/lang/String;"),
    "Lokhttp3/Response;" to listOf("code()I", "body()Lokhttp3/ResponseBody;", "request()Lokhttp3/Request;", "close()V"),
    "Lokhttp3/ResponseBody;" to listOf("byteStream()Ljava/io/InputStream;"),
    "Lokhttp3/RequestBody;" to listOf("create([BLokhttp3/MediaType;)Lokhttp3/RequestBody;"),
    "Lokhttp3/MediaType;" to listOf("get(Ljava/lang/String;)Lokhttp3/MediaType;"),
    "Lokhttp3/MultipartBody\$Builder;" to listOf("<init>()V", "setType(Lokhttp3/MediaType;)Lokhttp3/MultipartBody\$Builder;",
        "addFormDataPart(Ljava/lang/String;Ljava/lang/String;)Lokhttp3/MultipartBody\$Builder;",
        "addFormDataPart(Ljava/lang/String;Ljava/lang/String;Lokhttp3/RequestBody;)Lokhttp3/MultipartBody\$Builder;",
        "build()Lokhttp3/MultipartBody;"),
    "Lokhttp3/WebSocket;" to listOf("cancel()V"),
    "Lokhttp3/WebSocketListener;" to listOf("<init>()V", "onMessage(Lokhttp3/WebSocket;Ljava/lang/String;)V",
        "onFailure(Lokhttp3/WebSocket;Ljava/lang/Throwable;Lokhttp3/Response;)V", "onClosed(Lokhttp3/WebSocket;ILjava/lang/String;)V"),
    "Lcom/android/volley/DefaultRetryPolicy;" to listOf("<init>(IIF)V"),
    NETWORK to listOf("<init>(I[BZJLjava/util/List;)V"),
    "Lcom/android/volley/ParseError;" to listOf("<init>()V"),
    VOLLEY_REQUEST to listOf("cancel()V", "deliverError($VOLLEY_ERROR)V", "getUrl()Ljava/lang/String;",
        "setShouldCache(Z)$VOLLEY_REQUEST", "setRetryPolicy(Lcom/android/volley/RetryPolicy;)$VOLLEY_REQUEST"),
)

val uploadSyncImagesToReddit = bytecodePatch(
    name = "Sync: upload images to Reddit",
    description = "Upload images picked for an image post or inserted in a comment, reply or text post to Reddit's own " +
        "image hosting (i.redd.it) instead of Imgur. The upload lease goes to oauth.reddit.com as one of Sync's own " +
        "signed-in requests; the image goes only to Reddit's HTTPS upload host, without Reddit authorization or cookies. " +
        "Image posts are submitted as Reddit image posts; inserted images are sent as Reddit media where the subreddit " +
        "allows them. On any failure the draft is kept and a specific error is shown.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableClassDef.method(name: String, parameters: List<String>, returns: String): MutableMethod =
            methods.singleOrNull { it.name == name && it.parameterTypes == parameters && it.returnType == returns }
                ?: throw PatchException("Unsupported Sync method $type->$name.")
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.calls(ref: String) = code().any { it.methodRef()?.toString() == ref }
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target }
        }
        fun MutableMethod.usesHelper() = code().any { it.methodRef()?.definingClass == IMAGE_UPLOAD }
        fun Instruction.fieldRef() = ((this as? ReferenceInstruction)?.reference as? FieldReference)?.toString()
        val public = AccessFlags.PUBLIC
        val static = AccessFlags.STATIC

        // UploadManager (u8.d): a(context, uri, listener, errorListener) wraps UploadImgurRequest (u8.c) in
        // CheckUploadStatusRequest (u8.a, Sync's remote on/off switch for Imgur) and queues it. Its two callers
        // are UploadImageDialogFragment.R3 (the editor's image button) and SubmitFragment.F3 (image posts).
        val manager = mutable(UPLOAD_MANAGER, "UploadManager.java")
        val upload = manager.method("a", listOf("Landroid/content/Context;", "Landroid/net/Uri;", VOLLEY_LISTENER, VOLLEY_ERROR_LISTENER), "V")
        if (upload.usesHelper()) throw PatchException("Images are already uploaded to Reddit.")
        layout(static.isSet(upload.accessFlags) && public.isSet(upload.accessFlags) && upload.code().size <= 12 &&
            upload.calls("$IMGUR_REQUEST-><init>($UPLOAD_ARGS)V") &&
            upload.calls("$IMGUR_CHECK-><init>($VOLLEY_REQUEST)V") &&
            upload.calls("Lcom/android/volley/RequestQueue;->add($VOLLEY_REQUEST)$VOLLEY_REQUEST") &&
            upload.code().last().opcode == Opcode.RETURN_VOID, "Sync UploadManager")

        // ImgurUploadError (u8.b): the callers show its message and "Failed to upload image" otherwise.
        val imgurError = classes.singleOrNull { it.type == IMGUR_ERROR && it.sourceFile == "ImgurUploadError.java" }
        layout(imgurError != null && imgurError.superclass == VOLLEY_ERROR && public.isSet(imgurError.accessFlags) &&
            !AccessFlags.FINAL.isSet(imgurError.accessFlags) &&
            imgurError.methods.any { it.name == "<init>" && it.parameterTypes.isEmpty() && public.isSet(it.accessFlags) },
            "Sync ImgurUploadError")

        // RedditRequest (x8.a): Sync's OAuth requests. m8.a hands the token to a(String); getHeaders adds it.
        val base = classes.singleOrNull { it.type == SYNC_REQUEST && it.sourceFile == "RedditRequest.java" }
        layout(base != null && base.superclass == VOLLEY_REQUEST && AccessFlags.ABSTRACT.isSet(base.accessFlags) &&
            base.fields.any { it.name == "s" && it.type == "Ljava/util/Map;" && AccessFlags.PROTECTED.isSet(it.accessFlags) } &&
            base.methods.any { it.name == "<init>" && public.isSet(it.accessFlags) && it.parameterTypes ==
                listOf("Landroid/content/Context;", "I", "Ljava/lang/String;", VOLLEY_LISTENER, VOLLEY_ERROR_LISTENER) } &&
            base.methods.any { it.name == "a" && it.parameterTypes == listOf("Ljava/lang/String;") && it.returnType == "V" } &&
            base.methods.any { it.name == "getHeaders" && it.parameterTypes.isEmpty() &&
                it.implementation?.instructions?.any { i -> i.methodRef()?.toString() ==
                    "$ACCOUNT_SINGLETON->e(Ljava/lang/String;)Ljava/util/HashMap;" } == true } &&
            base.methods.any { it.name == "deliverResponse" && it.parameterTypes == listOf("Ljava/lang/Object;") },
            "Sync RedditRequest")
        val account = classes.singleOrNull { it.type == ACCOUNT_SINGLETON && it.sourceFile == "AccountSingleton.java" }
        layout(account != null && account.methods.any { it.name == "d" && it.parameterTypes.isEmpty() &&
                it.returnType == ACCOUNT_SINGLETON && static.isSet(it.accessFlags) } &&
            account.methods.any { it.name == "i" && it.parameterTypes.isEmpty() && it.returnType == "Z" && public.isSet(it.accessFlags) },
            "Sync AccountSingleton")

        // OAuthRequestManager (m8.a): b(context, token, request) sets a known token or fetches the account's
        // (b9.d, which refreshes it, or b9.b signed out); g(context, request, refreshToken) exchanges another
        // account's refresh token (b9.c) or calls b. c(context, request) is b without a token.
        val requests = mutable(REQUEST_MANAGER, "OAuthRequestManager.java")
        val direct = requests.method("b", listOf("Landroid/content/Context;", "Ljava/lang/String;", SYNC_REQUEST), "V")
        val exchange = requests.method("g", listOf("Landroid/content/Context;", SYNC_REQUEST, "Ljava/lang/String;"), "V")
        val queue = requests.method("c", listOf("Landroid/content/Context;", SYNC_REQUEST), "V")
        if (direct.usesHelper() || exchange.usesHelper()) throw PatchException("Images are already uploaded to Reddit.")
        layout(listOf(direct, exchange, queue).all { static.isSet(it.accessFlags) && public.isSet(it.accessFlags) } &&
            direct.calls("$SYNC_REQUEST->a(Ljava/lang/String;)V") && direct.calls("Lb9/d;-><init>(Landroid/content/Context;$SYNC_REQUEST)V") &&
            direct.calls("Lcom/android/volley/RequestQueue;->add($VOLLEY_REQUEST)$VOLLEY_REQUEST") &&
            direct.implementation!!.registerCount == 5 && exchange.implementation!!.registerCount == 5 &&
            exchange.calls("$REQUEST_MANAGER->b(Landroid/content/Context;Ljava/lang/String;$SYNC_REQUEST)V") &&
            exchange.calls("Lb9/c;-><init>(Landroid/content/Context;${SYNC_REQUEST}Ljava/lang/String;)V") &&
            queue.calls("$REQUEST_MANAGER->b(Landroid/content/Context;Ljava/lang/String;$SYNC_REQUEST)V"),
            "Sync OAuthRequestManager")

        // OAuthSubmitRequest (y8.x0): kind link with url, or self with text, built in the constructor; the
        // parser reads json.errors, then json.data.id.
        val submit = mutable(SUBMIT_REQUEST, "OAuthSubmitRequest.java")
        val submitInit = submit.methods.singleOrNull { it.name == "<init>" }
            ?: throw PatchException("Unsupported Sync method $SUBMIT_REQUEST-><init>.")
        val submitParse = submit.method("parseNetworkResponse", listOf(NETWORK), VOLLEY_RESPONSE)
        if (submitInit.usesHelper() || submitParse.usesHelper()) throw PatchException("Images are already uploaded to Reddit.")
        val submitEnd = submitInit.code().lastIndex
        layout(submit.superclass == SYNC_REQUEST && submitInit.hasStrings("api/submit?validate_on_submit=True", "kind", "link",
                "url", "self", "text") &&
            submitInit.code()[submitEnd].opcode == Opcode.RETURN_VOID && !submitInit.targeted(submitEnd) &&
            submitInit.code()[submitEnd - 1].methodRef()?.name == "setRetryPolicy" &&
            submitInit.code().any { it.fieldRef() == "$SYNC_REQUEST->s:Ljava/util/Map;" } &&
            submitInit.implementation!!.registerCount - submitInit.parameterTypes.size - 1 in 1..15 &&
            public.isSet(submitParse.accessFlags) && submitParse.hasStrings("errors", "data", "id") &&
            submitParse.calls("Lorg/json/JSONObject;->getJSONObject(Ljava/lang/String;)Lorg/json/JSONObject;"),
            "Sync OAuthSubmitRequest")

        // OAuthCommentRequest (y8.e): api/comment (or api/editusertext) with thing_id and text; its parser checks
        // for the literal "errors": [] and then reads json.data.things[0].data. d(message, retry) reports errors.
        val comment = mutable(COMMENT_REQUEST, "OAuthCommentRequest.java")
        val commentParse = comment.method("parseNetworkResponse", listOf(NETWORK), VOLLEY_RESPONSE)
        val commentError = comment.method("parseNetworkError", listOf(VOLLEY_ERROR), VOLLEY_ERROR)
        if (commentParse.usesHelper() || commentError.usesHelper()) throw PatchException("Images are already uploaded to Reddit.")
        val commentInit = comment.methods.singleOrNull { it.name == "<init>" }
        layout(comment.superclass == SYNC_REQUEST && public.isSet(commentParse.accessFlags) &&
            public.isSet(commentError.accessFlags) && commentError.implementation!!.registerCount - 2 in 0..14 &&
            commentError.hasStrings("Could not connect to Reddit") && commentError.calls("$COMMENT_REQUEST->d(Ljava/lang/String;Z)V") &&
            commentParse.hasStrings("\"errors\": []", "things", "json", "data") &&
            commentInit?.hasStrings("thing_id", "text", "api_type") == true &&
            comment.methods.any { it.name == "d" && it.parameterTypes == listOf("Ljava/lang/String;", "Z") && public.isSet(it.accessFlags) } &&
            comment.methods.any { it.name == "c" && it.hasStrings("api/comment", "api/editusertext") },
            "Sync OAuthCommentRequest")

        // EditorView.h(url): opens InsertImageDialogFragment for the uploaded link; i(text) inserts at the cursor.
        val editor = mutable(EDITOR_VIEW, "EditorView.java")
        val offer = editor.method("h", listOf("Ljava/lang/String;"), "V")
        val insert = editor.method("i", listOf("Ljava/lang/String;"), "V")
        if (offer.usesHelper()) throw PatchException("Images are already uploaded to Reddit.")
        layout(public.isSet(offer.accessFlags) && public.isSet(insert.accessFlags) &&
            offer.code().first().methodRef()?.toString() == "$INSERT_IMAGE_DIALOG->N3(Ljava/lang/String;)$INSERT_IMAGE_DIALOG" &&
            offer.calls("$INSERT_IMAGE_DIALOG->O3($EDITOR_VIEW)V") && offer.implementation!!.registerCount == 4 &&
            insert.calls("Landroid/text/Editable;->insert(ILjava/lang/CharSequence;)Landroid/text/Editable;"),
            "Sync EditorView image insert")

        for ((type, members) in IMAGE_UPLOAD_MEMBERS) {
            val clazz = classes.singleOrNull { it.type == type }
                ?: throw PatchException("Sync lacks $type. This patch targets Sync build 23033 only.")
            val present = clazz.methods.map { "${it.name}(${it.parameterTypes.joinToString("")})${it.returnType}" }.toSet()
            for (member in members) if (member !in present) {
                throw PatchException("Sync lacks $type->$member. This patch targets Sync build 23033 only.")
            }
        }
        val socketListener = classes.single { it.type == "Lokhttp3/WebSocketListener;" }
        layout(!AccessFlags.FINAL.isSet(socketListener.accessFlags) &&
            classes.singleOrNull { it.type == "Lokhttp3/MultipartBody;" }?.fields?.any {
                it.name == "FORM" && it.type == "Lokhttp3/MediaType;" && static.isSet(it.accessFlags) } == true,
            "Sync OkHttp multipart and websocket")

        // All layouts verified; edit.
        upload.resetBody(4, """
            invoke-static {p0, p1, p2, p3}, $IMAGE_UPLOAD->upload($UPLOAD_ARGS)V
            return-void
        """.trimIndent())

        offer.addInstructionsWithLabels(0, """
            invoke-static {p1}, $IMAGE_UPLOAD->editorMarkdown(Ljava/lang/String;)Ljava/lang/String;
            move-result-object v0
            if-eqz v0, :original
            invoke-virtual {p0, v0}, $EDITOR_VIEW->i(Ljava/lang/String;)V
            return-void
        """.trimIndent(), ExternalLabel("original", offer.code()[0]))

        direct.addInstructionsWithLabels(0, """
            if-eqz p2, :original
            invoke-virtual {p2}, $VOLLEY_REQUEST->getUrl()Ljava/lang/String;
            move-result-object v0
            invoke-static {p0, p1, p2, v0}, $IMAGE_UPLOAD->sendDirect(Landroid/content/Context;Ljava/lang/String;Ljava/lang/Object;Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :original
            return-void
        """.trimIndent(), ExternalLabel("original", direct.code()[0]))

        exchange.addInstructionsWithLabels(0, """
            if-eqz p1, :original
            invoke-virtual {p1}, $VOLLEY_REQUEST->getUrl()Ljava/lang/String;
            move-result-object v0
            invoke-static {p0, p1, p2, v0}, $IMAGE_UPLOAD->sendExchange(Landroid/content/Context;Ljava/lang/Object;Ljava/lang/String;Ljava/lang/String;)Z
            move-result v0
            if-eqz v0, :original
            return-void
        """.trimIndent(), ExternalLabel("original", exchange.code()[0]))

        submitInit.addInstructions(submitEnd, """
            iget-object v0, p0, $SYNC_REQUEST->s:Ljava/util/Map;
            invoke-static {p0, v0}, $IMAGE_UPLOAD->submitParams(Ljava/lang/Object;Ljava/util/Map;)V
        """.trimIndent())

        submitParse.addInstructions(0, """
            invoke-static/range {p0 .. p1}, $IMAGE_UPLOAD->submitResponse(Ljava/lang/Object;$NETWORK)$NETWORK
            move-result-object p1
        """.trimIndent())

        // Sync reports a failed comment only as a notification; for a converted comment, the reason
        // is also shown as a toast first.
        commentError.addInstructions(0, """
            invoke-static {p0, p1}, $IMAGE_UPLOAD->commentError(Ljava/lang/Object;$VOLLEY_ERROR)V
        """.trimIndent())

        commentParse.addInstructions(0, """
            invoke-static/range {p0 .. p1}, $IMAGE_UPLOAD->commentResponse(Ljava/lang/Object;$NETWORK)$NETWORK
            move-result-object p1
        """.trimIndent())
    }
}

private const val YOUTUBE = "Lapp/revanced/extension/synccompat/YouTubeLinks;"
private const val YOUTUBE_PLAYER = "Lcom/laurencedawson/reddit_sync/ui/activities/CustomYouTubeVideoActivity;"
private const val OPEN_EXTERNALLY = "Ly7/a;->X(Landroid/content/Context;Ljava/lang/String;)V"

val openSyncYouTubeInApp = bytecodePatch(
    name = "Sync: open YouTube in the YouTube app",
    description = "Open YouTube videos, Shorts and live links with Android's link handling (the YouTube app, or the " +
        "browser without it) instead of Sync's embedded player, whose retired YouTube Android Player API the YouTube " +
        "app no longer supports (\"Get YouTube App\").",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target }
        }
        val strings = List(5) { "Ljava/lang/String;" }

        // LinkHandler.a0 (y7.a.a0): with Sync's "YouTube videos" link setting on (the default) it starts
        // CustomYouTubeVideoActivity, the embedded player; otherwise it calls LinkHandler.X, a plain
        // ACTION_VIEW. p1 (the shared-element pairs) is overwritten by its first instruction.
        val video = mutable(LINK_HANDLER, "LinkHandler.java").methods.singleOrNull {
            it.name == "a0" && it.returnType == "V" && AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.parameterTypes == listOf("Landroid/content/Context;", "[Lr0/d;", "Ljava/lang/String;", "Ljava/lang/String;")
        } ?: throw PatchException("Unsupported Sync YouTube link handler.")
        val videoCode = video.code()
        if (videoCode.any { it.methodRef()?.definingClass == YOUTUBE }) throw PatchException("YouTube app handoff is already installed.")
        layout(video.implementation!!.registerCount == 4 && videoCode[0].opcode == Opcode.NEW_INSTANCE &&
            videoCode[0].registerA() == 1 && !video.targeted(0) && video.hasStrings("Opening video link: ", "shared", "url") &&
            videoCode.any { it.opcode == Opcode.CONST_CLASS && (it as ReferenceInstruction).reference.toString() == YOUTUBE_PLAYER } &&
            videoCode.any {
                it.opcode == Opcode.IGET_BOOLEAN && ((it as ReferenceInstruction).reference as FieldReference)
                    .let { f -> f.definingClass == SETTINGS_VALUES && f.name == "embedYouTube" }
            } &&
            videoCode.any { it.methodRef()?.toString() == OPEN_EXTERNALLY }, "Sync YouTube link handler")

        // LinkHelper.c (y7.b.c) sends a link to a0 only if LinkTypeHelper.K accepts it. K rejects Shorts,
        // youtube-nocookie.com and any link containing "playlist", which then open in Sync's browser.
        val helper = mutable(LINK_HELPER, "LinkHelper.java").methods.singleOrNull {
            it.name == "c" && it.returnType == "Z" && it.parameterTypes == listOf("Landroid/content/Context;", "[Lr0/d;") +
                strings + listOf("Z", "Z", "Z")
        } ?: throw PatchException("Unsupported Sync LinkHelper entry. This patch targets build 23033 only.")
        val route = helper.code()
        if (route.any { it.methodRef()?.definingClass == YOUTUBE }) throw PatchException("YouTube app handoff is already installed.")
        val check = route.singleIndex("YouTube link check") { route[it].methodRef()?.toString() == "$LINK_TYPES->K(Ljava/lang/String;)Z" }
        val call = route[check] as FiveRegisterInstruction
        val link = call.registerC
        val result = route.getOrNull(check + 1)?.registerA()
        val branch = route.getOrNull(check + 2)
        val handoff = route.drop(check).firstOrNull { it.methodRef()?.let { m -> m.definingClass == LINK_HANDLER && m.name == "a0" } == true }
        layout(call.registerCount == 1 && link <= 15 && route[check + 1].opcode == Opcode.MOVE_RESULT && result != null &&
            branch?.opcode == Opcode.IF_EQZ && branch.registerA() == result && route.getOrNull(check + 3)?.stringValue() == "Was YouTube" &&
            !helper.targeted(check + 1) && !helper.targeted(check + 2) &&
            (handoff as? FiveRegisterInstruction)?.let { it.registerCount == 4 && it.registerE == link } == true, "Sync LinkHelper YouTube branch")

        // All layouts verified; edit. A link on a YouTube host goes to Sync's external opener; any other
        // link that reaches a0 (K also accepts look-alike hosts such as notyoutube.com) keeps Sync's handling.
        video.addInstructionsWithLabels(0, """
            invoke-static {p2}, $YOUTUBE->appUrl(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p1
            if-eqz p1, :original
            invoke-static {p0, p1}, $OPEN_EXTERNALLY
            return-void
        """.trimIndent(), ExternalLabel("original", videoCode[0]))
        helper.addInstructionsWithLabels(check + 2, """
            if-nez v$result, :youtube
            invoke-static {v$link}, $YOUTUBE->isVideoLink(Ljava/lang/String;)Z
            move-result v$result
        """.trimIndent(), ExternalLabel("youtube", branch!!))
    }
}

private const val POLL = "Lapp/revanced/extension/synccompat/PollCompat;"
private const val CONTENT_VALUES = "Landroid/content/ContentValues;"
private val POST_PARSE = listOf("Landroid/content/Context;", "I", JSON_OBJECT, "Ljava/util/ArrayList;", "I", "Z", "Z",
    "Ljava/lang/String;")

val showSyncPollOptions = bytecodePatch(
    name = "Sync: show poll options",
    description = "Show a poll post's options, closing time and the vote counts Reddit provides below the post's text, " +
        "with an \"Open poll on Reddit\" link for voting. Native voting is not added.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        // PostParserHelper.a (c9.c.a) parses one listing item (posts and comments) into a ContentValues,
        // then adds it to the result list. Sync never reads poll_data. Before that add, PollCompat.apply
        // gives a post with poll_data a poll block at the end of selftext_processed (the HTML Sync draws);
        // selftext_raw (the Markdown used for editing) and the feed preview are not touched.
        val parser = proxy(classes.singleOrNull { it.type == "Lc9/c;" && it.sourceFile == "PostParserHelper.java" }
            ?: throw PatchException("Expected Sync PostParserHelper was not found. This patch targets build 23033 only.")).mutableClass
        val parse = parser.methods.singleOrNull {
            it.name == "a" && it.returnType == "V" && AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.parameterTypes.map { p -> p.toString() } == POST_PARSE
        } ?: throw PatchException("Unsupported Sync post parser. This patch targets build 23033 only.")
        val implementation = parse.implementation!!
        val code = implementation.instructions
        if (code.any { it.methodRef()?.definingClass == POLL }) throw PatchException("Poll options patch is already installed.")
        // Static method with eight single-register parameters: p2 is the item's JSON, p3 the result list.
        val first = implementation.registerCount - POST_PARSE.size
        val dataParameter = first + 2
        val listParameter = first + 3
        val moves = setOf(Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16)
        val copy = code.singleIndex("post JSON copy") {
            code[it].opcode in moves && (code[it] as TwoRegisterInstruction).registerB == dataParameter
        }
        val made = code.singleIndex("post values") {
            code[it].opcode == Opcode.NEW_INSTANCE && (code[it] as ReferenceInstruction).reference.toString() == CONTENT_VALUES
        }
        val data = code[copy].registerA()!!
        val values = code[made].registerA()!!
        val add = code.singleIndex("post values add") { i ->
            code[i].methodRef()?.toString() == "Ljava/util/ArrayList;->add(Ljava/lang/Object;)Z" &&
                (code[i] as FiveRegisterInstruction).let { it.registerCount == 2 && it.registerD == values }
        }
        val list = (code[add] as FiveRegisterInstruction).registerC
        fun writes(i: Int, register: Int): Boolean {
            val instruction = code[i]
            val target = instruction.registerA() ?: return false
            return (instruction.opcode.setsRegister() && target == register) ||
                (instruction.opcode.setsWideRegister() && (target == register || target + 1 == register))
        }
        val branchesBack = code.indices.any { i ->
            i > add && (code[i] as? BuilderOffsetInstruction)?.let { branch ->
                branch.target.location.index <= add ||
                    (branch.target.location.instruction as? com.android.tools.smali.dexlib2.builder.BuilderSwitchPayload)
                        ?.switchElements?.any { it.target.location.index <= add } == true
            } == true
        } || implementation.tryBlocks.any { block ->
            block.end.location.index > add + 1 && block.exceptionHandlers.any { it.handler.location.index <= add }
        }
        val targeted = code.any { it is BuilderOffsetInstruction && it.target.location.instruction === code[add] } ||
            implementation.tryBlocks.any { block -> block.exceptionHandlers.any { it.handler.location.index == add } }
        // The JSON copy and the values are made once at the start, never reassigned before the add, and
        // no code after the add (where Sync reuses those registers) branches back to it.
        layout(copy < made && made < add && copy < 8 && made < 24 &&data < 16 && values < 16 && data != values &&
            add > 0 && code[add - 1].opcode in moves && (code[add - 1] as TwoRegisterInstruction).let {
                it.registerA == list && it.registerB == listParameter
            } && (0 until add).none { it != copy && writes(it, data) } && (0 until add).none { it != made && writes(it, values) } &&
            !branchesBack && !targeted &&
            listOf("selftext", "selftext_raw", "selftext_processed").all { s -> code.any { it.stringValue() == s } },
            "Sync post parser")

        // LinkHelper.c (y7.b.c) opens any reddit.com/poll/ link with LinkHandler.W, a Custom Tab. Reddit
        // redirects the poll address to the post, and Chrome hands a Custom Tab redirect that Sync can
        // handle back to Sync, so the poll link reopened the post in Sync. The branch is
        // `const-string vX, "Was poll"`, the log call, `invoke-static {context, link}, W`, `return vY`.
        val helper = proxy(classes.singleOrNull { it.type == LINK_HELPER && it.sourceFile == "LinkHelper.java" }
            ?: throw PatchException("Expected Sync LinkHelper was not found. This patch targets build 23033 only.")).mutableClass
            .methods.singleOrNull {
                it.name == "c" && it.returnType == "Z" && it.parameterTypes.map { p -> p.toString() } ==
                    listOf("Landroid/content/Context;", "[Lr0/d;") + List(5) { "Ljava/lang/String;" } + listOf("Z", "Z", "Z")
            } ?: throw PatchException("Unsupported Sync LinkHelper entry. This patch targets build 23033 only.")
        val route = helper.implementation!!.instructions
        val marker = route.singleIndex("poll link branch") { route[it].stringValue() == "Was poll" }
        val scratch = route[marker].registerA()!!
        val open = route.getOrNull(marker + 2) as? FiveRegisterInstruction
        val done = route.getOrNull(marker + 3)
        fun targeted(i: Int) = route.any { it is BuilderOffsetInstruction && it.target.location.instruction === route[i] }
        layout(scratch < 16 && route.getOrNull(marker + 1)?.methodRef()?.let { it.definingClass == "Lwc/i;" && it.name == "f" } == true &&
            (route[marker + 1] as FiveRegisterInstruction).let { it.registerCount == 2 && it.registerD == scratch } &&
            open != null && open.methodRef()?.toString() == "$LINK_HANDLER->W(Landroid/content/Context;Ljava/lang/String;)V" &&
            open.registerCount == 2 && open.registerC < 16 && open.registerD < 16 &&
            open.registerC != scratch && open.registerD != scratch &&
            done != null && done.opcode == Opcode.RETURN && !targeted(marker + 1) && !targeted(marker + 2) &&
            route.none { it.methodRef()?.definingClass == POLL }, "Sync LinkHelper poll branch")

        // All layouts verified; edit.
        parse.addInstructions(add, "invoke-static {v$values, v$data}, $POLL->apply($CONTENT_VALUES$JSON_OBJECT)V")
        helper.addInstructionsWithLabels(marker + 2, """
            invoke-static {v${open!!.registerC}, v${open.registerD}}, $POLL->openInBrowser(Landroid/content/Context;Ljava/lang/String;)Z
            move-result v$scratch
            if-nez v$scratch, :opened
        """.trimIndent(), ExternalLabel("opened", done!!))
    }
}

private const val HANDOFF = "Lapp/revanced/extension/synccompat/MessagingHandoff;"
private const val NOTIFICATION_BUILDER = "Landroidx/core/app/g\$e;"
private const val EDIT_FRAGMENT = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/EditFragment;"
private const val SEND_ERROR_LISTENER = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/EditFragment\$d;"

/** True if the instruction reads the register (wide pairs and range calls included). */
internal fun Instruction.readsRegister(register: Int): Boolean = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG).take(registerCount).contains(register)
    is com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction ->
        register in startRegister until startRegister + registerCount
    is com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction ->
        registerB == register || registerC == register || (!opcode.setsRegister() && registerA == register)
    is TwoRegisterInstruction -> registerB == register ||
        ((!opcode.setsRegister() || opcode.name.endsWith("_2ADDR")) && registerA == register)
    is OneRegisterInstruction -> !opcode.setsRegister() && registerA == register
    else -> false
}

val handOffSyncRetiredMessaging = bytecodePatch(
    name = "Sync: hand off retired messaging to Reddit Chat",
    description = "When Reddit refuses a new private message or a reply to one because direct messages moved to " +
        "Reddit Chat (RESTRICTED_TO_PM), keep the text and offer to open Reddit Chat or the read-only message " +
        "archive. Other messages, replies, inbox listings and mark-read actions are unchanged. Native Chat is not added.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source ($type) was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }
        fun MutableMethod.calls(ref: String) = code().any { it.methodRef()?.toString() == ref }
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target } ||
                implementation!!.tryBlocks.any { block -> block.exceptionHandlers.any { it.handler.location.instruction === target } }
        }
        fun MutableMethod.parameters() = parameterTypes.map { it.toString() }
        fun MutableClassDef.method(name: String, parameters: List<String>, returns: String) = methods.singleOrNull {
            it.name == name && it.parameters() == parameters && it.returnType == returns
        } ?: throw PatchException("Unsupported Sync method $type->$name. This patch targets build 23033 only.")
        fun MutableClassDef.hasField(name: String, type: String) = fields.any { it.name == name && it.type == type }

        // New message: OAuthMessageRequest (y8.z) posts api/compose; its parser turns json.errors into a
        // VolleyError with Reddit's text. v0 is set by its first instruction.
        val compose = mutable("Ly8/z;", "OAuthMessageRequest.java")
        val composeParse = compose.method("parseNetworkResponse", listOf(NETWORK), VOLLEY_RESPONSE)
        val composeCode = composeParse.code()
        if (composeCode.any { it.methodRef()?.definingClass == HANDOFF }) throw PatchException("Messaging handoff is already installed.")
        layout(compose.methods.any { it.name == "<init>" && it.hasStrings("api/compose", "to", "subject", "text") } &&
            composeParse.hasStrings("errors", "json") && composeParse.calls("$VOLLEY_ERROR-><init>(Ljava/lang/String;)V") &&
            composeCode[0].opcode == Opcode.CONST_STRING && composeCode[0].registerA() == 0 && !composeParse.targeted(0) &&
            composeParse.implementation!!.registerCount > 2, "Sync message send request")

        // Its error listener (EditFragment$d): dismisses Sync's progress dialog, then toasts Reddit's text.
        // The editor stays open. v0 is written before it is read again after the dismiss.
        val listener = mutable(SEND_ERROR_LISTENER, "EditFragment.java")
        val onError = listener.method("onErrorResponse", listOf(VOLLEY_ERROR), "V")
        val errorCode = onError.code()
        val dismiss = errorCode.singleIndex("send progress dismiss") { errorCode[it].methodRef()?.toString() == "Landroid/app/ProgressDialog;->dismiss()V" }
        val errorParameter = onError.implementation!!.registerCount - 1
        layout(listener.interfaces.contains("Lcom/android/volley/Response\$ErrorListener;") && listener.hasField("b", EDIT_FRAGMENT) &&
            onError.implementation!!.registerCount == 4 && dismiss + 4 < errorCode.size && !onError.targeted(dismiss + 1) &&
            errorCode[dismiss + 1].methodRef()?.toString() == "Ljava/lang/Exception;->getMessage()Ljava/lang/String;" &&
            (errorCode[dismiss + 1] as FiveRegisterInstruction).registerC == errorParameter &&
            errorCode[dismiss + 4].opcode == Opcode.MOVE_RESULT && errorCode[dismiss + 4].registerA() == 0 &&
            (dismiss + 1 until dismiss + 4).none { errorCode[it].readsRegister(0) } &&
            onError.calls("Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;") &&
            onError.hasStrings("Bad captcha"), "Sync send-message error listener")

        // Reply to a message: OAuthCommentRequest (y8.e), type 2 (thing_id t4_). Its parser reports
        // json.errors with d(text, true); v1 holds the request and v3 the answer's text from the start,
        // and the StringBuilder register is dead after its toString.
        val comment = mutable(COMMENT_REQUEST, "OAuthCommentRequest.java")
        val commentParse = comment.method("parseNetworkResponse", listOf(NETWORK), VOLLEY_RESPONSE)
        val parseCode = commentParse.code()
        val report = parseCode.singleIndex("comment error report") { i ->
            i >= 2 && parseCode[i].methodRef()?.toString() == "$COMMENT_REQUEST->d(Ljava/lang/String;Z)V" &&
                parseCode[i - 1].opcode == Opcode.MOVE_RESULT_OBJECT &&
                parseCode[i - 2].methodRef()?.toString() == "Ljava/lang/StringBuilder;->toString()Ljava/lang/String;"
        }
        val reportCall = parseCode[report] as FiveRegisterInstruction
        val self = reportCall.registerC
        val builderTemp = (parseCode[report - 2] as FiveRegisterInstruction).registerC
        val bodyMade = parseCode.indexOfFirst {
            it.opcode == Opcode.NEW_INSTANCE && (it as ReferenceInstruction).reference.toString() == "Ljava/lang/String;"
        }
        val body = parseCode.getOrNull(bodyMade)?.registerA() ?: -1
        val thisParameter = commentParse.implementation!!.registerCount - 2
        val selfCopy = parseCode.indexOfFirst {
            it.opcode in setOf(Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_OBJECT_16) &&
                (it as TwoRegisterInstruction).registerB == thisParameter && it.registerA == self
        }
        fun writes(code: List<BuilderInstruction>, i: Int, register: Int): Boolean {
            val target = code[i].registerA() ?: return false
            return (code[i].opcode.setsRegister() && target == register) ||
                (code[i].opcode.setsWideRegister() && (target == register || target + 1 == register))
        }
        layout(selfCopy in 0 until bodyMade && bodyMade < report && body in 0..15 && self in 0..15 && builderTemp in 0..15 &&
            builderTemp != self && builderTemp != body && reportCall.registerD != builderTemp &&
            parseCode.subList(bodyMade + 1, minOf(parseCode.size, bodyMade + 4)).any {
                it.methodRef()?.toString() == "Ljava/lang/String;-><init>([B)V" && (it as FiveRegisterInstruction).registerC == body
            } &&
            (0 until report).none { it != selfCopy && writes(parseCode, it, self) } &&
            (0 until report).none { it != bodyMade && writes(parseCode, it, body) } &&
            parseCode.getOrNull(report + 2)?.let { it.opcode == Opcode.NEW_INSTANCE && it.registerA() == builderTemp } == true &&
            !commentParse.targeted(report) && commentParse.hasStrings("No error returned", "\"errors\": []") &&
            comment.hasField("u", "I") && comment.hasField("x", "Ljava/lang/String;"), "Sync comment request parser")

        // Its network error (an error status): after Sync's base handler, before its own report.
        val commentError = comment.method("parseNetworkError", listOf(VOLLEY_ERROR), VOLLEY_ERROR)
        val networkCode = commentError.code()
        val baseError = networkCode.indexOfFirst {
            it.opcode == Opcode.INVOKE_SUPER && it.methodRef()?.toString() == "Lx8/a;->parseNetworkError($VOLLEY_ERROR)$VOLLEY_ERROR"
        }
        layout(baseError >= 0 && commentError.implementation!!.registerCount == 4 && baseError + 1 < networkCode.size &&
            networkCode[baseError + 1].stringValue() == "Could not connect to Reddit" && networkCode[baseError + 1].registerA() == 0 &&
            !commentError.targeted(baseError + 1), "Sync comment request network error")

        // Its failure notification d(text, retry): v0 is written first; v4 is unused after the channel is set,
        // and the Retry action is added only when p2 (retry) is true.
        val notice = comment.method("d", listOf("Ljava/lang/String;", "Z"), "V")
        val noticeCode = notice.code()
        val channel = noticeCode.singleIndex("notification channel") {
            noticeCode[it].methodRef()?.toString() == "$NOTIFICATION_BUILDER->i(Ljava/lang/String;)$NOTIFICATION_BUILDER"
        }
        val builder = (noticeCode[channel] as FiveRegisterInstruction).registerC
        val retryParameter = notice.implementation!!.registerCount - 1
        layout(notice.implementation!!.registerCount == 9 && noticeCode[0].opcode == Opcode.IGET && noticeCode[0].registerA() == 0 &&
            !notice.targeted(0) && notice.hasStrings("Error submitting", " message", "Retry", "inputText") &&
            noticeCode.getOrNull(channel + 1)?.let { it.opcode == Opcode.IF_EQZ && it.registerA() == retryParameter } == true &&
            !notice.targeted(channel + 1) && builder in 0..15 && builder != 4 &&
            (channel + 1 until noticeCode.size).none { noticeCode[it].readsRegister(4) } &&
            notice.calls("$NOTIFICATION_BUILDER->a(ILjava/lang/CharSequence;Landroid/app/PendingIntent;)$NOTIFICATION_BUILDER") &&
            classes.any { it.type == "Lx8/a;" && it.fields.any { f -> f.name == "c" && f.type == "Landroid/content/Context;" } },
            "Sync comment failure notification")
        val drafts = classes.singleOrNull { it.type == "Lf9/a;" && it.sourceFile == "DraftManager.java" }
        layout(drafts?.methods?.any {
            it.name == "e" && it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/content/Context;", "Ljava/lang/String;")
        } == true, "Sync DraftManager")

        // All layouts verified; edit.
        composeParse.addInstructionsWithLabels(0, """
            invoke-static {p1}, $HANDOFF->composeResponse($NETWORK)$VOLLEY_RESPONSE
            move-result-object v0
            if-eqz v0, :original
            return-object v0
        """.trimIndent(), ExternalLabel("original", composeCode[0]))

        onError.addInstructionsWithLabels(dismiss + 1, """
            iget-object v0, p0, $SEND_ERROR_LISTENER->b:$EDIT_FRAGMENT
            invoke-virtual {v0}, Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;
            move-result-object v0
            invoke-static {v0, p1}, $HANDOFF->composeFailed(Landroid/content/Context;$VOLLEY_ERROR)Z
            move-result v0
            if-eqz v0, :sync
            return-void
        """.trimIndent(), ExternalLabel("sync", errorCode[dismiss + 1]))

        commentParse.addInstructions(report, """
            iget v$builderTemp, v$self, $COMMENT_REQUEST->u:I
            invoke-static {v$self, v$builderTemp, v$body}, $HANDOFF->replyResponse(Ljava/lang/Object;ILjava/lang/String;)V
        """.trimIndent())

        commentError.addInstructions(baseError + 1, """
            iget v0, p0, $COMMENT_REQUEST->u:I
            invoke-static {p0, v0, p1}, $HANDOFF->replyError(Ljava/lang/Object;I$VOLLEY_ERROR)V
        """.trimIndent())

        notice.addInstructions(channel + 1, """
            iget-object v4, p0, Lx8/a;->c:Landroid/content/Context;
            invoke-static {p0, v$builder, v4}, $HANDOFF->replyActions(Ljava/lang/Object;Ljava/lang/Object;Landroid/content/Context;)V
        """.trimIndent())
        notice.addInstructionsWithLabels(0, """
            iget-object v0, p0, $COMMENT_REQUEST->x:Ljava/lang/String;
            iget-object v1, p0, Lx8/a;->c:Landroid/content/Context;
            invoke-static {p0, v0, v1}, $HANDOFF->replyNotice(Ljava/lang/Object;Ljava/lang/String;Landroid/content/Context;)Ljava/lang/String;
            move-result-object v0
            if-eqz v0, :original
            move-object p1, v0
            const/4 p2, 0x0
        """.trimIndent(), ExternalLabel("original", noticeCode[0]))
    }
}

private const val CHAT_COMPOSE = "Lapp/revanced/extension/synccompat/ChatCompose;"
private const val EDIT_TEXT_FIELD = "Lcom/laurencedawson/reddit_sync/ui/views/responsive/CustomEditText;"

val startSyncChatsWithoutSubject = bytecodePatch(
    name = "Sync: start chats without a subject",
    description = "Reddit delivers new messages as Reddit Chat messages. Sync's new-message editor no longer shows " +
        "or requires a Subject when messaging a user; the subject Reddit's API still needs is an invisible " +
        "character, so the chat shows only the message. Messages to a subreddit's moderators (r/name) keep the Subject field.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        val editor = proxy(classes.singleOrNull { it.type == EDIT_FRAGMENT && it.sourceFile == "EditFragment.java" }
            ?: throw PatchException("Expected Sync EditFragment.java was not found. This patch targets build 23033 only.")).mutableClass
        fun method(name: String, parameters: List<String>) = editor.methods.singleOrNull {
            it.name == name && it.returnType == "V" && it.parameterTypes.map { p -> p.toString() } == parameters
        } ?: throw PatchException("Unsupported Sync method EditFragment->$name. This patch targets build 23033 only.")
        fun Instruction.fieldName(): String? = (((this as? ReferenceInstruction)?.reference as? FieldReference)
            ?.takeIf { it.definingClass == EDIT_FRAGMENT && it.type == EDIT_TEXT_FIELD })?.name
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = implementation!!.instructions[index]
            return implementation!!.instructions.any { it is BuilderOffsetInstruction && it.target.location.instruction === target } ||
                implementation!!.tryBlocks.any { block -> block.exceptionHandlers.any { it.handler.location.instruction === target } }
        }
        fun writes(i: Instruction, register: Int) = i.opcode.setsRegister() && i.registerA()?.let {
            it == register || (i.opcode.setsWideRegister() && it + 1 == register)
        } == true
        layout(editor.fields.any { it.name == "mUsernameInput" && it.type == EDIT_TEXT_FIELD } &&
            editor.fields.any { it.name == "mSubjectInput" && it.type == EDIT_TEXT_FIELD }, "Sync message editor fields")

        // Send (f4): reads the message (EditorView.e), the recipient and the subject, refuses an empty
        // subject ("Enter a subject"), then builds OAuthMessageRequest (y8.z) with to, subject and text.
        val send = method("f4", listOf("Ljava/lang/String;", "Ljava/lang/String;"))
        val sendCode = send.implementation!!.instructions
        if (sendCode.any { it.methodRef()?.definingClass == CHAT_COMPOSE }) throw PatchException("Chat compose is already installed.")
        fun fieldText(field: String) = sendCode.singleIndex("$field text read") { i ->
            sendCode[i].opcode == Opcode.IGET_OBJECT && sendCode[i].fieldName() == field &&
                sendCode.getOrNull(i + 1)?.methodRef()?.toString() == "Landroid/widget/EditText;->getText()Landroid/text/Editable;" &&
                sendCode.getOrNull(i + 2)?.opcode == Opcode.MOVE_RESULT_OBJECT &&
                sendCode.getOrNull(i + 3)?.methodRef()?.toString() == "Ljava/lang/Object;->toString()Ljava/lang/String;" &&
                sendCode.getOrNull(i + 4)?.opcode == Opcode.MOVE_RESULT_OBJECT
        } + 4
        val message = sendCode.singleIndex("message text read") {
            sendCode[it].methodRef()?.toString() == "Lcom/laurencedawson/reddit_sync/ui/views/editor/EditorView;->e()Ljava/lang/String;"
        } + 1
        val recipient = fieldText("mUsernameInput")
        val subject = fieldText("mSubjectInput")
        val text = sendCode[message].registerA() ?: -1
        val to = sendCode[recipient].registerA()!!
        val subjectRegister = sendCode[subject].registerA()!!
        val request = sendCode.singleIndex("message request") {
            sendCode[it].methodRef()?.let { m -> m.definingClass == "Ly8/z;" && m.name == "<init>" } == true
        }
        val requestCall = sendCode[request] as? com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
        layout(sendCode[message].opcode == Opcode.MOVE_RESULT_OBJECT && message < recipient && recipient < subject &&
            setOf(text, to, subjectRegister).size == 3 && listOf(text, to, subjectRegister).all { it in 0..15 } &&
            (message + 1..subject).none { writes(sendCode[it], text) } && (recipient + 1..subject).none { writes(sendCode[it], to) } &&
            sendCode.getOrNull(subject + 1)?.let {
                it.methodRef()?.toString() == "Landroid/text/TextUtils;->isEmpty(Ljava/lang/CharSequence;)Z" &&
                    (it as FiveRegisterInstruction).registerC == subjectRegister
            } == true && !send.targeted(subject + 1) &&
            requestCall != null && request > subject && requestCall.registerCount == 9 &&
            requestCall.startRegister + 2 == to && requestCall.startRegister + 3 == subjectRegister &&
            sendCode.any { it.stringValue() == "Enter a subject" } && sendCode.any { it.stringValue() == "Sending message" },
            "Sync message editor send")

        // New-message fields (b4, mode 2 without a parent message): shows the recipient and Subject
        // fields with setVisibility(0), then fills a known recipient and focuses the message.
        val fields = method("b4", emptyList())
        val fieldsCode = fields.implementation!!.instructions
        val shown = fieldsCode.singleIndex("Subject field shown") { i ->
            i >= 1 && fieldsCode[i - 1].opcode == Opcode.IGET_OBJECT && fieldsCode[i - 1].fieldName() == "mSubjectInput" &&
                fieldsCode[i].methodRef()?.toString() == "Landroid/widget/EditText;->setVisibility(I)V"
        }
        val show = fieldsCode[shown] as FiveRegisterInstruction
        val zero = (shown - 1 downTo 0).firstOrNull { fieldsCode[it].opcode == Opcode.CONST_4 } ?: -1
        layout(fields.implementation!!.registerCount <= 16 && show.registerCount == 2 && show.registerC == fieldsCode[shown - 1].registerA() &&
            zero >= 0 && fieldsCode[zero].registerA() == show.registerD &&
            (fieldsCode[zero] as NarrowLiteralInstruction).narrowLiteral == 0 &&
            (zero + 1 until shown).none { writes(fieldsCode[it], show.registerD) } &&
            fieldsCode.any { it.opcode == Opcode.IGET_OBJECT && it.fieldName() == "mUsernameInput" } &&
            show.registerC != show.registerD && !fields.targeted(shown + 1), "Sync new-message fields")

        // All layouts verified; edit.
        send.addInstructions(subject + 1, """
            invoke-static {v$to, v$subjectRegister, v$text}, $CHAT_COMPOSE->subject(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v$subjectRegister
        """.trimIndent())
        fields.addInstructions(shown + 1, """
            iget-object v${show.registerD}, p0, $EDIT_FRAGMENT->mUsernameInput:$EDIT_TEXT_FIELD
            invoke-static {v${show.registerD}, v${show.registerC}}, $CHAT_COMPOSE->bind(Ljava/lang/Object;Ljava/lang/Object;)V
            const/4 v${show.registerD}, 0x0
        """.trimIndent())
    }
}

private const val CUSTOM_URL_SPAN = "Lmb/d;"
private const val AMAZON_REPORT = "Le7/e;"
private const val AMAZON_REPORT_URL = "https://us-central1-ad-server-f1010.cloudfunctions.net/add"
private const val AMAZON_REPORT_DISABLED = "sync-compat-disabled:amazon"

val stopSyncAmazonLinkReports = bytecodePatch(
    name = "Sync: don't report Amazon links",
    description = "Stop sending each tapped Amazon product link to Sync's former ad server " +
        "(AmazonAnalyticsRequest). The link opens as before.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target } ||
                implementation!!.tryBlocks.any { block -> block.exceptionHandlers.any { it.handler.location.index == index } }
        }

        // CustomUrlSpan.onClick (mb.d), every link in a post body or comment: when the link contains
        // "amazon.com/" and "/dp/", Sync queues AmazonAnalyticsRequest (e7.e) with the link, then opens
        // it like any other link. The report is the five instructions
        //   new-instance vR, e7.e; invoke-virtual {p0}, a(); move-result-object vL;
        //   invoke-direct {vR, vL}, e7.e.<init>(String); invoke-static {vR}, m8.a.a(Request)
        // between the second contains check and the sync-flair:// check, which both branches reach.
        val span = mutable(CUSTOM_URL_SPAN, "CustomUrlSpan.java")
        val click = span.methods.singleOrNull {
            it.name == "onClick" && it.returnType == "V" && it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/view/View;") &&
                !AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported Sync CustomUrlSpan.onClick.")
        val code = click.code()
        val stringIndex = { value: String -> code.indexOfFirst { it.stringValue() == value } }
        if (stringIndex("amazon.com/") >= 0 && code.none {
                it.opcode == Opcode.NEW_INSTANCE && (it as ReferenceInstruction).reference.toString() == AMAZON_REPORT
            }) throw PatchException("Amazon link report is already removed.")
        val made = code.singleIndex("Amazon link report") {
            code[it].opcode == Opcode.NEW_INSTANCE && (code[it] as ReferenceInstruction).reference.toString() == AMAZON_REPORT
        }
        val report = code[made].registerA()
        val read = code.getOrNull(made + 1) as? FiveRegisterInstruction
        val link = code.getOrNull(made + 2)?.registerA()
        val init = code.getOrNull(made + 3) as? FiveRegisterInstruction
        val queue = code.getOrNull(made + 4) as? FiveRegisterInstruction
        val after = code.getOrNull(made + 5)
        val self = click.implementation!!.registerCount - 2
        // Both checks fall through to the report and branch past it, to the instruction after it.
        val checks = code.indices.filter { i ->
            code[i].opcode == Opcode.IF_EQZ && (code[i] as BuilderOffsetInstruction).target.location.instruction === after
        }
        layout(made > 0 && report != null && read != null && link != null && init != null && queue != null && after != null &&
            stringIndex("amazon.com/") in 0 until made && stringIndex("/dp/") in 0 until made &&
            stringIndex("sync-flair://") > made && checks.size == 2 && checks.all { it < made } && checks.contains(made - 1) &&
            read.methodRef()?.toString() == "$CUSTOM_URL_SPAN->a()Ljava/lang/String;" && read.registerCount == 1 && read.registerC == self &&
            code[made + 2].opcode == Opcode.MOVE_RESULT_OBJECT &&
            init.opcode == Opcode.INVOKE_DIRECT && init.methodRef()?.toString() == "$AMAZON_REPORT-><init>(Ljava/lang/String;)V" &&
            init.registerCount == 2 && init.registerC == report && init.registerD == link &&
            queue.opcode == Opcode.INVOKE_STATIC && queue.methodRef()?.toString() == QUEUE_REQUEST &&
            queue.registerCount == 1 && queue.registerC == report &&
            (made..made + 4).none { click.targeted(it) } &&
            code.count { it.opcode == Opcode.NEW_INSTANCE && (it as ReferenceInstruction).reference.toString() == AMAZON_REPORT } == 1,
            "Sync CustomUrlSpan Amazon report")

        // AmazonAnalyticsRequest itself, as a backstop: its address becomes a non-network URL that
        // Sync's network stack rejects before connecting, as for the bundle's retired-host requests.
        val request = mutable(AMAZON_REPORT, "AmazonAnalyticsRequest.java")
        val constructor = request.methods.singleOrNull {
            it.name == "<init>" && it.parameterTypes.map { p -> p.toString() } == listOf("Ljava/lang/String;")
        } ?: throw PatchException("Unsupported Sync AmazonAnalyticsRequest constructor.")
        val constructorCode = constructor.code()
        val address = constructorCode.singleIndex("Amazon report address") { constructorCode[it].stringValue() == AMAZON_REPORT_URL }
        val superCall = constructorCode.singleIndex("AmazonAnalyticsRequest Request constructor call") { i ->
            constructorCode[i].methodRef()?.toString() == "$VOLLEY_REQUEST-><init>(ILjava/lang/String;$ERROR_LISTENER)V"
        }
        val urlRegister = (constructorCode[superCall] as FiveRegisterInstruction).registerE
        layout(request.superclass == VOLLEY_REQUEST && address < superCall && constructorCode[address].registerA() == urlRegister &&
            (constructorCode[superCall] as FiveRegisterInstruction).registerCount == 4 && !constructor.targeted(superCall) &&
            (address + 1 until superCall).none { constructorCode[it].registerA() == urlRegister },
            "Sync AmazonAnalyticsRequest")

        // All layouts verified; edit.
        click.removeInstructions(made, 5)
        constructor.replaceInstruction(address, "const-string v$urlRegister, \"$AMAZON_REPORT_DISABLED\"")
    }
}

private const val IMAGE_SEARCH = "Lapp/revanced/extension/synccompat/ImageSearch;"
private const val IMAGE_VIEWER = "Lcom/laurencedawson/reddit_sync/ui/fragments/ImageViewerFragment;"
private const val IMAGE_SEARCH_ADDRESS = "https://images.google.com/searchbyimage?image_url="

val fixSyncImageSearch = bytecodePatch(
    name = "Sync: fix image search",
    description = "Make the full-screen image viewer's search button open Google Lens for the image, with its URL " +
        "encoded, instead of Google's retired searchbyimage address (HTTP 404).",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        // ImageViewerFragment.onSearchCliced, bound by ButterKnife to the viewer's image_link_search
        // button: LinkHandler.X(B0(), "https://images.google.com/searchbyimage?image_url=" + u0),
        // where u0 is the image URL, appended unencoded. LinkHandler.X is a plain ACTION_VIEW.
        val viewer = proxy(classes.singleOrNull { it.type == IMAGE_VIEWER && it.sourceFile == "ImageViewerFragment.java" }
            ?: throw PatchException("Expected Sync ImageViewerFragment was not found. This patch targets build 23033 only.")).mutableClass
        val search = viewer.methods.singleOrNull {
            it.name == "onSearchCliced" && it.returnType == "V" && it.parameterTypes.isEmpty() && !AccessFlags.STATIC.isSet(it.accessFlags)
        } ?: throw PatchException("Unsupported Sync image search button.")
        val code = search.implementation!!.instructions
        if (code.any { it.methodRef()?.definingClass == IMAGE_SEARCH }) throw PatchException("Image search fix is already installed.")
        val image = "$IMAGE_VIEWER->u0:Ljava/lang/String;"
        val reads = code.count {
            it.opcode == Opcode.IGET_OBJECT && (it as ReferenceInstruction).reference.toString() == image &&
                (it as TwoRegisterInstruction).registerB == search.implementation!!.registerCount - 1
        }
        val activity = "Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;"
        layout(search.implementation!!.registerCount == 4 && search.implementation!!.tryBlocks.isEmpty() &&
            code.count { it.stringValue() == IMAGE_SEARCH_ADDRESS } == 1 && reads == 1 &&
            code.count { it.methodRef()?.toString() == OPEN_EXTERNALLY } == 1 &&
            code.firstOrNull()?.methodRef()?.toString() == activity &&
            code.none { it is BuilderOffsetInstruction } && code.last().opcode == Opcode.RETURN_VOID,
            "Sync image search button")

        // All layouts verified; edit. An http(s) image URL opens Google Lens through the same
        // LinkHandler.X; anything else keeps Sync's address. p0 is the fragment; v0-v2 are free.
        search.addInstructionsWithLabels(0, """
            iget-object v0, p0, $image
            invoke-static {v0}, $IMAGE_SEARCH->lensUrl(Ljava/lang/String;)Ljava/lang/String;
            move-result-object v1
            if-eqz v1, :original
            invoke-virtual {p0}, $activity
            move-result-object v0
            invoke-static {v0, v1}, $OPEN_EXTERNALLY
            return-void
        """.trimIndent(), ExternalLabel("original", code[0]))
    }
}

private const val NOTIFICATION_PERMISSION = "Lapp/revanced/extension/synccompat/NotificationPermission;"
private const val ACTIVITIES = "Lcom/laurencedawson/reddit_sync/ui/activities/"

val askSyncNotificationPermission = bytecodePatch(
    name = "Sync: ask for notification permission",
    description = "On Android 13 and later, ask once for the notification permission when Sync's main screen opens, " +
        "if inbox checks are on and the permission isn't granted. Sync asked only during onboarding.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation?.instructions ?: emptyList()
        fun MutableMethod.calls(ref: String) = code().any { it.methodRef()?.toString() == ref }
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }
        val resume = "${ACTIVITIES}BaseMaterialActivity;->onResume()V"

        // HomeActivity, Sync's launcher, opens MainActivity (the main screen) or the onboarding.
        // MainActivity inherits onResume from BaseMaterialActivity, which calls BaseActivity's.
        val main = mutable("${ACTIVITIES}MainActivity;", "MainActivity.java")
        val ownResume = main.methods.filter { it.name == "onResume" && it.parameterTypes.isEmpty() }
        if (ownResume.any { it.calls("$NOTIFICATION_PERMISSION->onResume(Landroid/app/Activity;)V") })
            throw PatchException("Notification permission request is already installed.")
        val home = mutable("${ACTIVITIES}HomeActivity;", "HomeActivity.java")
        val base = mutable("${ACTIVITIES}BaseMaterialActivity;", "BaseMaterialActivity.java")
        val baseResume = base.methods.singleOrNull { it.name == "onResume" && it.parameterTypes.isEmpty() && it.returnType == "V" }
        layout(ownResume.isEmpty() && main.superclass == "${ACTIVITIES}BaseMaterialActivity;" &&
            !AccessFlags.FINAL.isSet(main.accessFlags) &&
            home.methods.any { m -> m.code().any {
                it.opcode == Opcode.CONST_CLASS && (it as ReferenceInstruction).reference.toString() == main.type } } &&
            baseResume != null && AccessFlags.PUBLIC.isSet(baseResume.accessFlags) && !AccessFlags.FINAL.isSet(baseResume.accessFlags) &&
            !AccessFlags.STATIC.isSet(baseResume.accessFlags) && baseResume.calls("${ACTIVITIES}BaseActivity;->onResume()V"),
            "Sync main screen")

        // MessageSchedulingHelper.g (z7.b), Sync's "should check the inbox" rule, which the extension
        // repeats: PreferencesHelper.f(context, "MessagingService").getString("message_preference_new",
        // "3") read with Integer.parseInt, on when above 0.
        val schedule = mutable("Lz7/b;", "MessageSchedulingHelper.java").methods.singleOrNull {
            it.name == "g" && it.returnType == "Z" && it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/content/Context;") &&
                AccessFlags.STATIC.isSet(it.accessFlags)
        }
        val preferences = "Lt7/z;->f(Landroid/content/Context;Ljava/lang/String;)Landroid/content/SharedPreferences;"
        layout(schedule != null && schedule.hasStrings("MessagingService", "message_preference_new", "3") &&
            schedule.calls(preferences) &&
            schedule.calls("Landroid/content/SharedPreferences;->getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;") &&
            schedule.calls("Ljava/lang/Integer;->parseInt(Ljava/lang/String;)I") && schedule.code().any { it.opcode == Opcode.IF_LEZ } &&
            classes.any { c -> c.type == "Lt7/z;" && c.sourceFile == "PreferencesHelper.java" && c.methods.any {
                it.name == "f" && it.returnType == "Landroid/content/SharedPreferences;" && AccessFlags.PUBLIC.isSet(it.accessFlags) &&
                    AccessFlags.STATIC.isSet(it.accessFlags) &&
                    it.parameterTypes.map { p -> p.toString() } == listOf("Landroid/content/Context;", "Ljava/lang/String;")
            } }, "Sync inbox check setting")

        // All layouts verified; edit. Sync's own onResume runs first, unchanged.
        main.addOverride("onResume", "V", 1, """
            invoke-super {p0}, $resume
            invoke-static {p0}, $NOTIFICATION_PERMISSION->onResume(Landroid/app/Activity;)V
            return-void
        """.trimIndent())
    }
}

private const val PEEK = "Lapp/revanced/extension/synccompat/ImagePeekCompat;"
private const val PEEK_DIALOG = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/ImagePeekDialogFragment;"
private const val PEEK_LAYOUT = "Lcom/laurencedawson/reddit_sync/ui/fragment_dialogs/ImagePeekDialogFragment\$f;"

val fixSyncImagePeek = bytecodePatch(
    name = "Sync: fix image peek",
    description = "Long-press peek loads Reddit image links whose ampersands are still HTML-escaped (&amp;), which " +
        "Reddit refuses (\"Glide failed to grab this image\"), and shows a text post's picture at full size from " +
        "the post body instead of its small thumbnail.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.targeted(index: Int): Boolean {
            val target = code()[index]
            return code().any { it is BuilderOffsetInstruction && it.target.location.instruction === target } ||
                implementation!!.tryBlocks.any { block -> block.exceptionHandlers.any { it.handler.location.index == index } }
        }
        fun Instruction.field(): FieldReference? = (this as? ReferenceInstruction)?.reference as? FieldReference
        fun Instruction.readsField(type: String, name: String, holder: Int, value: Int): Boolean =
            opcode == Opcode.IGET_OBJECT && field()?.let { it.definingClass == PEEK_DIALOG && it.name == name && it.type == type } == true &&
                (this as TwoRegisterInstruction).registerB == holder && registerA() == value

        val dialog = mutable(PEEK_DIALOG, "ImagePeekDialogFragment.java")
        layout(dialog.fields.any { it.name == "E0" && it.type == POST } &&
            dialog.fields.any { it.name == "F0" && it.type == "Ljava/lang/String;" }, "Sync image peek fields")
        layout(classes.singleOrNull { it.type == POST }?.methods?.any {
            it.name == "P0" && it.parameterTypes.isEmpty() && it.returnType == "Ljava/lang/String;"
        } == true, "Sync post body getter")

        // ImagePeekDialogFragment.V3 (picture) and U3 (GIF) hand their URL straight to Glide. Both
        // start with "if (!T3()) return;" on p0, which no branch targets.
        val loaders = listOf("V3", "U3").map { name ->
            val loader = dialog.methods.singleOrNull {
                it.name == name && it.returnType == "V" && it.parameterTypes.map { p -> p.toString() } == listOf("Ljava/lang/String;") &&
                    !AccessFlags.STATIC.isSet(it.accessFlags)
            } ?: throw PatchException("Unsupported Sync image peek loader $name.")
            val code = loader.code()
            if (code.any { it.methodRef()?.definingClass == PEEK }) throw PatchException("Image peek fix is already installed.")
            val first = code.firstOrNull() as? FiveRegisterInstruction
            layout(first != null && code[0].opcode == Opcode.INVOKE_VIRTUAL && first.registerCount == 1 &&
                first.registerC == loader.implementation!!.registerCount - 2 &&
                code[0].methodRef()?.toString() == "$PEEK_DIALOG->T3()Z" && !loader.targeted(0) &&
                code.any { it.methodRef()?.let { m -> m.definingClass == "Lcom/bumptech/glide/g;" } == true }, "Sync image peek loader $name")
            loader
        }

        // ImagePeekDialogFragment$f.onGlobalLayout: for a text post (sync_type 2) it sets F0 to the
        // post's preview_url, or its thumbnail when that is empty, then ends with
        //   iget-object vF, p0, $f.a; iget-object vU, vF, F0; invoke-virtual {vF, vU}, V3(String); return-void
        val listener = mutable(PEEK_LAYOUT, "ImagePeekDialogFragment.java")
        val layoutMethod = listener.methods.singleOrNull { it.name == "onGlobalLayout" && it.parameterTypes.isEmpty() && it.returnType == "V" }
            ?: throw PatchException("Unsupported Sync image peek layout listener.")
        val code = layoutMethod.code()
        if (code.any { it.methodRef()?.definingClass == PEEK }) throw PatchException("Image peek fix is already installed.")
        val type = code.indexOfFirst { it.methodRef()?.toString() == "$POST->Y0()I" }
        val show = code.indexOfFirst { it.methodRef()?.toString() == "$PEEK_DIALOG->V3(Ljava/lang/String;)V" }
        val registers = layoutMethod.implementation!!.registerCount
        val thisRegister = registers - 1
        val call = code.getOrNull(show) as? FiveRegisterInstruction
        val fragment = call?.registerC
        val url = call?.registerD
        val textCheck = code.getOrNull(type + 3)
        layout(type > 0 && show > type + 4 && call != null && call.registerCount == 2 && fragment != url &&
            code[type + 1].opcode == Opcode.MOVE_RESULT && code[type + 2].opcode == Opcode.CONST_4 &&
            (code[type + 2] as NarrowLiteralInstruction).narrowLiteral == 2 && textCheck?.opcode == Opcode.IF_NE &&
            textCheck.branchTarget() === code.getOrNull(show + 2) &&
            (type until show).any { code[it].methodRef()?.toString() == "$POST->H0()Ljava/lang/String;" } &&
            (type until show).any { code[it].methodRef()?.toString() == "$POST->Z0()Ljava/lang/String;" } &&
            code[show - 2].opcode == Opcode.IGET_OBJECT && code[show - 2].registerA() == fragment &&
            (code[show - 2] as TwoRegisterInstruction).registerB == thisRegister &&
            code[show - 2].field()?.let { it.definingClass == PEEK_LAYOUT && it.type == PEEK_DIALOG } == true &&
            code[show - 1].readsField("Ljava/lang/String;", "F0", fragment!!, url!!) &&
            code.getOrNull(show + 1)?.opcode == Opcode.RETURN_VOID && !layoutMethod.targeted(show) &&
            !layoutMethod.targeted(show - 1) && registers <= 16, "Sync text post image peek")
        // Scratch register: dead here, since the branch returns right after V3.
        val scratch = (0 until thisRegister).first { it != fragment && it != url }

        // All layouts verified; edit.
        for (loader in loaders) loader.addInstructions(0, """
            invoke-static {p1}, $PEEK->imageUrl(Ljava/lang/String;)Ljava/lang/String;
            move-result-object p1
        """.trimIndent())
        // F0 also feeds the peek's save/share options, so they get the same picture.
        layoutMethod.addInstructions(show, """
            iget-object v$scratch, v$fragment, $PEEK_DIALOG->E0:$POST
            invoke-virtual {v$scratch}, $POST->P0()Ljava/lang/String;
            move-result-object v$scratch
            invoke-static {v$scratch, v$url}, $PEEK->textPostImage(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v$url
            iput-object v$url, v$fragment, $PEEK_DIALOG->F0:Ljava/lang/String;
        """.trimIndent())
    }
}

private const val SUGGESTED_SORT = "Lapp/revanced/extension/synccompat/SuggestedCommentSort;"
private const val COMMENTS_REQUEST = "Ly8/g;"
private val COMMENTS_URL = listOf("Landroid/content/Context;", "Ljava/lang/String;", "Ljava/lang/String;",
    "Ljava/lang/String;", "Ljava/lang/String;", "Z")

val useSyncSubredditSuggestedCommentSort = bytecodePatch(
    name = "Sync: use subreddit suggested comment sort",
    description = "With the comment sort set to Suggested, load a post's comments in its subreddit's suggested sort " +
        "(such as New) when the post has no suggested sort of its own, and show that sort in Sync's sort label and " +
        "menu instead of Top. Comment threads (a link to one comment) now load in the chosen sort too, instead of " +
        "always in Reddit's default order. The subreddit's sort is looked up once from Reddit and kept for a few hours.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        fun mutable(type: String, source: String): MutableClassDef =
            proxy(classes.singleOrNull { it.type == type && it.sourceFile == source } ?: throw PatchException(
                "Expected Sync $source was not found. This patch targets build 23033 only.")).mutableClass
        fun MutableMethod.code() = implementation!!.instructions
        fun MutableMethod.hasStrings(vararg values: String) = values.all { v -> code().any { it.stringValue() == v } }

        // OAuthCommentsRequest (y8.g) builds its URL once, in its constructor, with the static f(context,
        // post, subreddit, comment, sort, flag): "<base>r/<subreddit>/comments/<post>[/_/<comment>].json?..."
        // and "&sort=<sort>" unless the sort is "suggested" or the URL is a comment thread, which never
        // gets a sort. It inherits getUrl from Volley's Request.
        val request = mutable(COMMENTS_REQUEST, "OAuthCommentsRequest.java")
        if (request.methods.any { it.name == "getUrl" && it.parameterTypes.isEmpty() })
            throw PatchException("$COMMENTS_REQUEST already overrides getUrl; select the supplied stock base APK.")
        val build = request.methods.singleOrNull {
            it.name == "f" && AccessFlags.STATIC.isSet(it.accessFlags) && it.returnType == "Ljava/lang/String;" &&
                it.parameterTypes.map { p -> p.toString() } == COMMENTS_URL
        } ?: throw PatchException("Unsupported Sync comments request URL builder. This patch targets build 23033 only.")
        val constructor = request.methods.singleOrNull { it.name == "<init>" }
        // f's single return hands back the finished URL. Its comment (p3) and sort (p4) parameters
        // are only read, and nothing branches straight to the return, so a call just before it sees
        // every URL f builds.
        val urlCode = build.code()
        val returns = urlCode.indices.filter { urlCode[it].opcode == Opcode.RETURN_OBJECT }
        val urlParameters = build.implementation!!.registerCount - COMMENTS_URL.size
        val comment = urlParameters + 3
        val sort = urlParameters + 4
        val built = returns.singleOrNull()?.let { urlCode[it].registerA() }
        layout(returns.size == 1 && built != null && built < 16 && sort < 16 &&
            urlCode.none { it is BuilderOffsetInstruction && it.target.location.index == returns.single() } &&
            urlCode.none { i -> i.opcode.setsRegister() && i.registerA().let { it == comment || it == sort } } &&
            urlCode.none { i -> i.opcode.setsWideRegister() && i.registerA().let { it == comment - 1 || it == sort - 1 } },
            "Sync comments URL builder")
        layout(request.superclass == "Lx8/a;" && constructor != null &&
            build.hasStrings("r/", "comments/", "/_/", ".json", "suggested", "&sort=") &&
            constructor.code().any { it.methodRef()?.let { m -> m.definingClass == COMMENTS_REQUEST && m.name == "f" } == true },
            "Sync OAuthCommentsRequest")

        // PostParserHelper.a (c9.c.a) reads a post's suggested sort as
        //   const-string vS, "suggested_sort"; optString {vJ, vS}; move-result vR; c8.d.e {vR}; move-result vR
        //   const-string vK, "suggested_sort"; ContentValues.put {vValues, vK, vR}
        val parser = mutable("Lc9/c;", "PostParserHelper.java")
        val parse = parser.methods.singleOrNull {
            it.name == "a" && it.returnType == "V" && AccessFlags.STATIC.isSet(it.accessFlags) &&
                it.parameterTypes.map { p -> p.toString() } == POST_PARSE
        } ?: throw PatchException("Unsupported Sync post parser. This patch targets build 23033 only.")
        val code = parse.code()
        if (code.any { it.methodRef()?.definingClass == SUGGESTED_SORT })
            throw PatchException("The subreddit suggested comment sort is already used.")
        val read = code.singleIndex("post suggested sort read") {
            code[it].stringValue() == "suggested_sort" &&
                code.getOrNull(it + 1)?.methodRef()?.toString() == "$JSON_OBJECT->optString(Ljava/lang/String;)Ljava/lang/String;"
        }
        val get = code[read + 1] as FiveRegisterInstruction
        val json = get.registerC
        val value = code.getOrNull(read + 2)?.registerA()
        val clean = code.getOrNull(read + 3) as? FiveRegisterInstruction
        val store = read + 5
        val put = code.getOrNull(store + 1) as? FiveRegisterInstruction
        layout(get.registerCount == 2 && get.registerD == code[read].registerA() && value != null &&
            code[read + 2].opcode == Opcode.MOVE_RESULT_OBJECT && clean != null &&
            clean.methodRef()?.toString() == "Lc8/d;->e(Ljava/lang/String;)Ljava/lang/String;" &&
            clean.registerCount == 1 && clean.registerC == value &&
            code[read + 4].opcode == Opcode.MOVE_RESULT_OBJECT && code[read + 4].registerA() == value &&
            code[store].stringValue() == "suggested_sort" && put != null &&
            put.methodRef()?.toString() == "$CONTENT_VALUES->put(Ljava/lang/String;Ljava/lang/String;)V" &&
            put.registerCount == 3 && put.registerD == code[store].registerA() && put.registerE == value &&
            json < 16 && value < 16 && json != value &&
            code.none { it is BuilderOffsetInstruction && it.target.location.index in (read + 1)..store },
            "Sync post parser suggested sort")

        // All layouts verified; edit.
        build.addInstructions(returns.single(), """
            invoke-static {v$built, v$comment, v$sort}, $SUGGESTED_SORT->threadUrl(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v$built
        """.trimIndent())
        request.addOverride("getUrl", "Ljava/lang/String;", 3, """
            invoke-super {p0}, Lcom/android/volley/Request;->getUrl()Ljava/lang/String;
            move-result-object v0
            invoke-static {p0, v0}, $SUGGESTED_SORT->commentsUrl(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/String;
            move-result-object v0
            return-object v0
        """.trimIndent())
        parse.addInstructions(store, """
            invoke-static {v$json, v$value}, $SUGGESTED_SORT->postSort(${JSON_OBJECT}Ljava/lang/String;)Ljava/lang/String;
            move-result-object v$value
        """.trimIndent())
    }
}

// Sync's CustomBottomSheetDialogFragment.o2 clears the behavior for top menus.
// Material still asks for it during inset dispatch. Use its existing tint path
// when the sheet is detached, without changing BottomSheetBehavior for other users.
val guardSyncToolbarMenus = bytecodePatch(
    name = "Sync: fix toolbar menu crashes",
    description = "Keep Sort and More menus usable when Sync detaches the bottom sheet behavior.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    apply {
        val sheet = "Lcom/google/android/material/bottomsheet/"
        val callback = sheet + "BottomSheetDialog\$EdgeToEdgeCallback;"
        val behavior = sheet + "BottomSheetBehavior;"
        val view = "Landroid/view/View;"
        val coordinator = "Landroidx/coordinatorlayout/widget/CoordinatorLayout"
        val layoutParams = "Landroid/view/ViewGroup\$LayoutParams;"
        val baseBehavior = "$coordinator\$c;"
        val params = "$coordinator\$f;"
        val clazz = classes.singleOrNull { it.type == callback && it.sourceFile == "BottomSheetDialog.java" }
            ?: throw PatchException("Missing Sync 23033 edge-to-edge callback.")
        val init = proxy(clazz).mutableClass.methods.singleOrNull {
            it.name == "<init>" && it.parameterTypes == listOf(view, "Landroidx/core/view/n;")
        } ?: throw PatchException("Unsupported edge-to-edge callback constructor.")
        val body = init.implementation ?: throw PatchException("Missing edge-to-edge callback body.")
        val code = body.instructions
        val lookup = code.singleIndex("sheet behavior lookup") {
            code[it].methodRef()?.toString() == "$behavior->n0($view)$behavior"
        }
        val tint = code.singleIndex("sheet tint fallback") {
            code[it].methodRef()?.toString() == "Landroidx/core/view/h;->t($view)Landroid/content/res/ColorStateList;"
        }
        // p2 is free only after saving the insets. Reject a second installation or a changed layout.
        layout(body.registerCount == 3 && lookup == 2 && tint > lookup &&
            code[1].opcode == Opcode.IPUT_OBJECT && code[1].registerA() == 2 &&
            (code[1] as ReferenceInstruction).reference.toString() == "$callback->b:Landroidx/core/view/n;" &&
            (code[lookup] as? FiveRegisterInstruction)?.registerC == 1 &&
            (code[tint] as? FiveRegisterInstruction)?.registerC == 1, "toolbar sheet")
        init.addInstructionsWithLabels(lookup, """
            invoke-virtual {p1}, $view->getLayoutParams()$layoutParams
            move-result-object p2
            instance-of p2, p2, $params
            if-eqz p2, :tint
            invoke-virtual {p1}, $view->getLayoutParams()$layoutParams
            move-result-object p2
            check-cast p2, $params
            invoke-virtual {p2}, $params->f()$baseBehavior
            move-result-object p2
            instance-of p2, p2, $behavior
            if-eqz p2, :tint
        """.trimIndent(), ExternalLabel("tint", code[tint]))
    }
}

val disableSyncAnalytics = bytecodePatch(
    name = "Sync: turn off Google Analytics",
    description = "Disable Firebase Analytics before Firebase starts. Keep Sync's Crashlytics choice.",
) {
    compatibleWith("com.laurencedawson.reddit_sync"("v23.06.30-13:39"))
    dependsOn(extensionPatch)
    apply {
        val sdk = "Lcom/google/android/gms/measurement/internal/"
        fun unsupported(member: String): Nothing =
            throw PatchException("Unsupported Firebase Analytics layout: $member")
        fun method(owner: String, signature: String): MutableMethod {
            val clazz = classes.singleOrNull { it.type == owner } ?: unsupported(owner)
            return proxy(clazz).mutableClass.methods.singleOrNull {
                it.toString() == "$owner->$signature" && it.implementation != null &&
                    !AccessFlags.STATIC.isSet(it.accessFlags)
            } ?: unsupported(signature)
        }
        fun MutableMethod.requireReferences(vararg expected: String) {
            for (value in expected) {
                if (implementation!!.instructions.none { it.stringValue() == value || it.methodRef()?.toString() == value })
                    unsupported(name)
            }
        }
        val prefs = sdk + "zzew;"
        val put = "Landroid/content/SharedPreferences\$Editor;->putBoolean(Ljava/lang/String;Z)Landroid/content/SharedPreferences\$Editor;"
        method(prefs, "h()V").requireReferences("com.google.android.gms.measurement.prefs",
            "Landroid/content/Context;->getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;")
        method(prefs, "r()Ljava/lang/Boolean;").requireReferences("measurement_enabled",
            "Landroid/content/SharedPreferences;->getBoolean(Ljava/lang/String;Z)Z")
        method(sdk + "zzfr;", "x()I").requireReferences("$prefs->r()Ljava/lang/Boolean;")
        method(prefs, "s(Ljava/lang/Boolean;)V").requireReferences("measurement_enabled", put)
        method(sdk + "zzhx;", "O(Ljava/lang/Boolean;Z)V").requireReferences(
            "$prefs->s(Ljava/lang/Boolean;)V", "measurement_enabled_from_api", put)

        // FirebaseInitProvider runs before RedditApplication.onCreate. Reuse the provider's Context.
        val create = method("Lcom/google/firebase/provider/FirebaseInitProvider;", "onCreate()Z")
        val code = create.implementation!!.instructions
        val init = "Lcom/google/firebase/FirebaseApp;->p(Landroid/content/Context;)Lcom/google/firebase/FirebaseApp;"
        val index = code.indices.singleOrNull { code[it].methodRef()?.toString() == init }
            ?: unsupported("FirebaseApp initialization")
        if (index < 2 || code[index].opcode != Opcode.INVOKE_STATIC ||
            code[index - 2].opcode != Opcode.INVOKE_VIRTUAL ||
            code[index - 2].methodRef()?.toString() != "Landroid/content/ContentProvider;->getContext()Landroid/content/Context;" ||
            code[index - 1].opcode != Opcode.MOVE_RESULT_OBJECT) unsupported("provider startup")
        val register = (code[index - 1] as OneRegisterInstruction).registerA
        if ((code[index] as FiveRegisterInstruction).registerC != register) unsupported("provider context")
        create.addInstructions(index,
            "invoke-static {v$register}, Lapp/revanced/extension/synccompat/AnalyticsCompat;->disable(Landroid/content/Context;)V")
    }
}
