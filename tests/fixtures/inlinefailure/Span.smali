.class public Lnb/c;
.super Ljava/lang/Object;
.source "EmoteImageSpan.java"
.field private b:Landroid/graphics/drawable/Drawable;
.field private c:Ljava/lang/ref/WeakReference;
.field private s:I
.field private t:I

.method public f(Landroid/graphics/drawable/Drawable;)V
    .registers 3
    const/4 p1, 0x0
    invoke-virtual {p0, p1}, Lnb/c;->o(Landroid/graphics/drawable/Drawable;)V
    invoke-direct {p0}, Lnb/c;->l()V
    invoke-direct {p0}, Lnb/c;->d()V
    const-string v0, "Load failed: "
    return-void
.end method

.method public n(Landroid/graphics/drawable/Drawable;Lv3/d;)V
    .registers 4
    invoke-virtual {p0, p1}, Lnb/c;->o(Landroid/graphics/drawable/Drawable;)V
    invoke-direct {p0}, Lnb/c;->l()V
    return-void
.end method
