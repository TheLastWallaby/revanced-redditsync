.class public Lnc/d;
.super Ljava/lang/Object;
.source "SyncHtmlToSpannedConverter.java"

.method private static t(Loc/c;Lorg/xml/sax/Attributes;)V
    .registers 4
    const-string v0, ""
    const-string v1, "href"
    invoke-interface {p1, v0, v1}, Lorg/xml/sax/Attributes;->getValue(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;
    move-result-object p1
    new-instance v0, Lnc/d$h;
    invoke-direct {v0, p1}, Lnc/d$h;-><init>(Ljava/lang/String;)V
    invoke-static {p0, v0}, Lnc/d;->s(Loc/c;Ljava/lang/Object;)V
    return-void
.end method
