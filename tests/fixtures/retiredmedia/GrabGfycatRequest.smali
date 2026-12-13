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

.method public constructor <init>(Ljava/lang/String;ZLcom/android/volley/Response$Listener;Lcom/android/volley/Response$ErrorListener;)V
    .registers 6
    invoke-static {p1}, Lcom/laurencedawson/reddit_sync/reddit/requests/external/requests/gfycat/GrabGfycatRequest;->a(Ljava/lang/String;)Ljava/lang/String;
    move-result-object v0
    const/4 p2, 0x0
    invoke-direct {p0, p2, v0, p4}, Lcom/android/volley/Request;-><init>(ILjava/lang/String;Lcom/android/volley/Response$ErrorListener;)V
    return-void
.end method
