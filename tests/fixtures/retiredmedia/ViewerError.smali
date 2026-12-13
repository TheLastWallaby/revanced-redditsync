.class Lcom/laurencedawson/reddit_sync/ui/fragments/ImageViewerFragment$a;
.super Ljava/lang/Object;
.source "ImageViewerFragment.java"

.field a:Ljava/lang/String;
.field b:Lcom/laurencedawson/reddit_sync/ui/fragments/ImageViewerFragment;

.method public onErrorResponse(Lcom/android/volley/VolleyError;)V
    .registers 6
    iget-object v0, p0, Lcom/laurencedawson/reddit_sync/ui/fragments/ImageViewerFragment$a;->b:Lcom/laurencedawson/reddit_sync/ui/fragments/ImageViewerFragment;
    invoke-virtual {v0}, Landroidx/fragment/app/Fragment;->B0()Landroidx/fragment/app/FragmentActivity;
    move-result-object v1
    if-eqz v1, :done
    const-string v1, "Gfycat API failed, trying alt method..."
    new-instance v0, Lcom/laurencedawson/reddit_sync/reddit/requests/external/requests/gfycat/ScrapeGfycatRequest;
    iget-object v1, p0, Lcom/laurencedawson/reddit_sync/ui/fragments/ImageViewerFragment$a;->a:Ljava/lang/String;
    const/4 v2, 0x0
    invoke-direct {v0, v1, v2, v2}, Lcom/laurencedawson/reddit_sync/reddit/requests/external/requests/gfycat/ScrapeGfycatRequest;-><init>(Ljava/lang/String;Lcom/android/volley/Response$Listener;Lcom/android/volley/Response$ErrorListener;)V
    invoke-static {v0}, Lm8/a;->a(Lcom/android/volley/Request;)V
    :done
    return-void
.end method
