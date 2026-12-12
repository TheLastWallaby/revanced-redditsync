.class public Lcom/laurencedawson/reddit_sync/reddit/requests/external/requests/gfycat/GrabGfycatRequest;
.super Lcom/android/volley/Request;
.source "GrabGfycatRequest.java"

.method static final a(Ljava/lang/String;)Ljava/lang/String;
    .registers 2
    const-string v0, "https://api.gfycat.com/v1/gfycats/"
    invoke-static {p0}, Ly7/a;->d(Ljava/lang/String;)Ljava/lang/String;
    move-result-object p0
    invoke-virtual {v0, p0}, Ljava/lang/String;->concat(Ljava/lang/String;)Ljava/lang/String;
    move-result-object v0
    return-object v0
.end method
