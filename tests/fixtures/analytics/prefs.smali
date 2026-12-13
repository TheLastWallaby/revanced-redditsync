.class public Lcom/google/android/gms/measurement/internal/zzew;
.super Ljava/lang/Object;

.method protected final h()V
    .registers 4
    const-string v1, "com.google.android.gms.measurement.prefs"
    const/4 v2, 0x0
    invoke-virtual {v0, v1, v2}, Landroid/content/Context;->getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;
    return-void
.end method

.method final s(Ljava/lang/Boolean;)V
    .registers 5
    const-string v1, "measurement_enabled"
    invoke-interface {v0, v1, v2}, Landroid/content/SharedPreferences$Editor;->putBoolean(Ljava/lang/String;Z)Landroid/content/SharedPreferences$Editor;
    return-void
.end method

.method final r()Ljava/lang/Boolean;
    .registers 4
    const-string v1, "measurement_enabled"
    const/4 v2, 0x1
    invoke-interface {v0, v1, v2}, Landroid/content/SharedPreferences;->getBoolean(Ljava/lang/String;Z)Z
    move-result v0
    invoke-static {v0}, Ljava/lang/Boolean;->valueOf(Z)Ljava/lang/Boolean;
    move-result-object v0
    return-object v0
.end method
