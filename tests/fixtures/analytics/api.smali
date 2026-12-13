.class public Lcom/google/android/gms/measurement/internal/zzhx;
.super Ljava/lang/Object;

.method private final O(Ljava/lang/Boolean;Z)V
    .registers 6
    invoke-virtual {v0, p1}, Lcom/google/android/gms/measurement/internal/zzew;->s(Ljava/lang/Boolean;)V
    const-string v0, "measurement_enabled_from_api"
    invoke-interface {v1, v0, v2}, Landroid/content/SharedPreferences$Editor;->putBoolean(Ljava/lang/String;Z)Landroid/content/SharedPreferences$Editor;
    return-void
.end method
