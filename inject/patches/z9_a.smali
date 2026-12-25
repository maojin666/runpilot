.class public Lz9/a;
.super Ljava/lang/Object;
.source "SourceFile"

# interfaces
.implements Landroid/hardware/SensorEventListener;


# annotations
.annotation system Ldalvik/annotation/MemberClasses;
    value = {
        Lz9/a$a;
    }
.end annotation


# static fields
.field public static final C:I = 0x46

.field public static final D:I = 0xbb8


# instance fields
.field public A:F

.field public B:F

.field public a:Lr9/r;

.field public b:[F

.field public final c:I

.field public d:[F

.field public e:I

.field public f:Z

.field public g:I

.field public h:I

.field public i:Z

.field public j:F

.field public k:F

.field public l:J

.field public m:J

.field public n:J

.field public o:F

.field public p:F

.field public final q:F

.field public r:F

.field public s:I

.field public t:Lz9/a$a;

.field public u:I

.field public v:J

.field public final w:I

.field public x:Ljava/util/LinkedList;
    .annotation system Ldalvik/annotation/Signature;
        value = {
            "Ljava/util/LinkedList<",
            "Ljava/lang/Float;",
            ">;"
        }
    .end annotation
.end field

.field public y:J

.field public z:F


# direct methods
.method public constructor <init>()V
    .registers 5

    invoke-direct {p0}, Ljava/lang/Object;-><init>()V

    const/4 v0, 0x3

    new-array v0, v0, [F

    iput-object v0, p0, Lz9/a;->b:[F

    const/4 v0, 0x4

    iput v0, p0, Lz9/a;->c:I

    new-array v0, v0, [F

    iput-object v0, p0, Lz9/a;->d:[F

    const/4 v0, 0x0

    iput v0, p0, Lz9/a;->e:I

    iput-boolean v0, p0, Lz9/a;->f:Z

    iput v0, p0, Lz9/a;->g:I

    iput v0, p0, Lz9/a;->h:I

    iput-boolean v0, p0, Lz9/a;->i:Z

    const/4 v1, 0x0

    iput v1, p0, Lz9/a;->j:F

    iput v1, p0, Lz9/a;->k:F

    const-wide/16 v2, 0x0

    iput-wide v2, p0, Lz9/a;->l:J

    iput-wide v2, p0, Lz9/a;->m:J

    iput-wide v2, p0, Lz9/a;->n:J

    iput v1, p0, Lz9/a;->o:F

    iput v1, p0, Lz9/a;->p:F

    const v1, 0x3fa66666    # 1.3f

    iput v1, p0, Lz9/a;->q:F

    const/high16 v1, 0x40000000    # 2.0f

    iput v1, p0, Lz9/a;->r:F

    const/16 v1, 0xfa

    iput v1, p0, Lz9/a;->s:I

    iput v0, p0, Lz9/a;->u:I

    iput-wide v2, p0, Lz9/a;->v:J

    const/16 v0, 0x64

    iput v0, p0, Lz9/a;->w:I

    new-instance v0, Ljava/util/LinkedList;

    invoke-direct {v0}, Ljava/util/LinkedList;-><init>()V

    iput-object v0, p0, Lz9/a;->x:Ljava/util/LinkedList;

    return-void
.end method


# virtual methods
.method public a([FI)F
    .registers 6

    const/4 v0, 0x0

    const/4 v1, 0x0

    :goto_2
    if-ge v1, p2, :cond_a

    aget v2, p1, v1

    add-float/2addr v0, v2

    add-int/lit8 v1, v1, 0x1

    goto :goto_2

    :cond_a
    const/high16 p1, 0x40800000    # 4.0f

    div-float/2addr v0, p1

    const/high16 p2, 0x41000000    # 8.0f

    cmpl-float v1, v0, p2

    if-ltz v1, :cond_17

    const p1, 0x4089999a    # 4.3f

    goto :goto_41

    :cond_17
    const/high16 v1, 0x40e00000    # 7.0f

    cmpl-float v2, v0, v1

    if-ltz v2, :cond_25

    cmpg-float p2, v0, p2

    if-gez p2, :cond_25

    const p1, 0x40533333    # 3.3f

    goto :goto_41

    :cond_25
    cmpl-float p2, v0, p1

    if-ltz p2, :cond_31

    cmpg-float p2, v0, v1

    if-gez p2, :cond_31

    const p1, 0x40133333    # 2.3f

    goto :goto_41

    :cond_31
    const/high16 p2, 0x40400000    # 3.0f

    cmpl-float p2, v0, p2

    if-ltz p2, :cond_3e

    cmpg-float p1, v0, p1

    if-gez p1, :cond_3e

    const/high16 p1, 0x40000000    # 2.0f

    goto :goto_41

    :cond_3e
    const p1, 0x3fa66666    # 1.3f

    :goto_41
    return p1
.end method

.method public b(F)V
    .registers 8

    iget v0, p0, Lz9/a;->p:F

    const/4 v1, 0x0

    cmpl-float v1, v0, v1

    if-nez v1, :cond_a

    iput p1, p0, Lz9/a;->p:F

    goto :goto_5c

    :cond_a
    invoke-virtual {p0, p1, v0}, Lz9/a;->c(FF)Z

    move-result v0

    if-eqz v0, :cond_5c

    iget-wide v0, p0, Lz9/a;->l:J

    iput-wide v0, p0, Lz9/a;->m:J

    invoke-static {}, Ljava/lang/System;->currentTimeMillis()J

    move-result-wide v0

    iput-wide v0, p0, Lz9/a;->n:J

    iget-wide v2, p0, Lz9/a;->m:J

    sub-long v2, v0, v2

    iget v4, p0, Lz9/a;->s:I

    int-to-long v4, v4

    cmp-long v2, v2, v4

    if-ltz v2, :cond_39

    iget v2, p0, Lz9/a;->j:F

    iget v3, p0, Lz9/a;->k:F

    sub-float/2addr v2, v3

    iget v3, p0, Lz9/a;->r:F

    cmpl-float v2, v2, v3

    if-ltz v2, :cond_39

    iput-wide v0, p0, Lz9/a;->l:J

    iget-object v0, p0, Lz9/a;->t:Lz9/a$a;

    if-eqz v0, :cond_39

    invoke-interface {v0}, Lz9/a$a;->b()V

    :cond_39
    iget-wide v0, p0, Lz9/a;->n:J

    iget-wide v2, p0, Lz9/a;->m:J

    sub-long v2, v0, v2

    iget v4, p0, Lz9/a;->s:I

    int-to-long v4, v4

    cmp-long v2, v2, v4

    if-ltz v2, :cond_5c

    iget v2, p0, Lz9/a;->j:F

    iget v3, p0, Lz9/a;->k:F

    sub-float v4, v2, v3

    const v5, 0x3fa66666    # 1.3f

    cmpl-float v4, v4, v5

    if-ltz v4, :cond_5c

    iput-wide v0, p0, Lz9/a;->l:J

    sub-float/2addr v2, v3

    invoke-virtual {p0, v2}, Lz9/a;->f(F)F

    move-result v0

    iput v0, p0, Lz9/a;->r:F

    :cond_5c
    :goto_5c
    iput p1, p0, Lz9/a;->p:F

    return-void
.end method

.method public c(FF)Z
    .registers 8

    iget-boolean v0, p0, Lz9/a;->f:Z

    iput-boolean v0, p0, Lz9/a;->i:Z

    cmpl-float p1, p1, p2

    const/4 v1, 0x1

    const/4 v2, 0x0

    if-ltz p1, :cond_12

    iput-boolean v1, p0, Lz9/a;->f:Z

    iget p1, p0, Lz9/a;->g:I

    add-int/2addr p1, v1

    iput p1, p0, Lz9/a;->g:I

    goto :goto_1a

    :cond_12
    iget p1, p0, Lz9/a;->g:I

    iput p1, p0, Lz9/a;->h:I

    iput v2, p0, Lz9/a;->g:I

    iput-boolean v2, p0, Lz9/a;->f:Z

    :goto_1a
    iget-boolean p1, p0, Lz9/a;->f:Z

    if-nez p1, :cond_2e

    if-eqz v0, :cond_2e

    iget v3, p0, Lz9/a;->h:I

    const/4 v4, 0x2

    if-ge v3, v4, :cond_2b

    const/high16 v3, 0x41900000    # 18.0f

    cmpl-float v3, p2, v3

    if-ltz v3, :cond_2e

    :cond_2b
    iput p2, p0, Lz9/a;->j:F

    return v1

    :cond_2e
    if-nez v0, :cond_34

    if-eqz p1, :cond_34

    iput p2, p0, Lz9/a;->k:F

    :cond_34
    return v2
.end method

.method public d()F
    .registers 9

    const/4 v0, 0x0

    const/4 v1, 0x0

    move v2, v0

    move v3, v1

    :goto_4
    const/16 v4, 0xb4

    if-ge v2, v4, :cond_18

    iget-object v4, p0, Lz9/a;->x:Ljava/util/LinkedList;

    invoke-virtual {v4, v2}, Ljava/util/LinkedList;->get(I)Ljava/lang/Object;

    move-result-object v4

    check-cast v4, Ljava/lang/Float;

    invoke-virtual {v4}, Ljava/lang/Float;->floatValue()F

    move-result v4

    add-float/2addr v3, v4

    add-int/lit8 v2, v2, 0x1

    goto :goto_4

    :cond_18
    const/high16 v2, 0x43340000    # 180.0f

    div-float/2addr v3, v2

    move v5, v1

    :goto_1c
    if-ge v0, v4, :cond_35

    iget-object v6, p0, Lz9/a;->x:Ljava/util/LinkedList;

    invoke-virtual {v6, v0}, Ljava/util/LinkedList;->get(I)Ljava/lang/Object;

    move-result-object v6

    check-cast v6, Ljava/lang/Float;

    invoke-virtual {v6}, Ljava/lang/Float;->floatValue()F

    move-result v6

    sub-float/2addr v6, v3

    cmpg-float v7, v6, v1

    if-gez v7, :cond_31

    sub-float v6, v1, v6

    :cond_31
    add-float/2addr v5, v6

    add-int/lit8 v0, v0, 0x1

    goto :goto_1c

    :cond_35
    div-float/2addr v5, v2

    return v5
.end method

.method public e(Lz9/a$a;)V
    .registers 2

    iput-object p1, p0, Lz9/a;->t:Lz9/a$a;

    return-void
.end method

.method public f(F)F
    .registers 8

    iget v0, p0, Lz9/a;->r:F

    iget v1, p0, Lz9/a;->e:I

    const/4 v2, 0x4

    const/4 v3, 0x1

    if-ge v1, v2, :cond_10

    iget-object v2, p0, Lz9/a;->d:[F

    aput p1, v2, v1

    add-int/2addr v1, v3

    iput v1, p0, Lz9/a;->e:I

    goto :goto_28

    :cond_10
    iget-object v0, p0, Lz9/a;->d:[F

    invoke-virtual {p0, v0, v2}, Lz9/a;->a([FI)F

    move-result v0

    :goto_16
    if-ge v3, v2, :cond_23

    iget-object v1, p0, Lz9/a;->d:[F

    add-int/lit8 v4, v3, -0x1

    aget v5, v1, v3

    aput v5, v1, v4

    add-int/lit8 v3, v3, 0x1

    goto :goto_16

    :cond_23
    iget-object v1, p0, Lz9/a;->d:[F

    const/4 v2, 0x3

    aput p1, v1, v2

    :goto_28
    return v0
.end method

.method public g(Lr9/r;)V
    .registers 2

    iput-object p1, p0, Lz9/a;->a:Lr9/r;

    return-void
.end method

.method public h(Landroid/hardware/SensorEvent;)V
    .registers 9

    invoke-static {}, Ljava/lang/System;->currentTimeMillis()J

    move-result-wide v0

    iget-wide v2, p0, Lz9/a;->y:J

    sub-long v2, v0, v2

    const-wide/16 v4, 0x46

    cmp-long v4, v2, v4

    if-gez v4, :cond_f

    return-void

    :cond_f
    iput-wide v0, p0, Lz9/a;->y:J

    iget-object p1, p1, Landroid/hardware/SensorEvent;->values:[F

    const/4 v0, 0x0

    aget v0, p1, v0

    const/4 v1, 0x1

    aget v1, p1, v1

    const/4 v4, 0x2

    aget p1, p1, v4

    iget v4, p0, Lz9/a;->z:F

    sub-float v4, v0, v4

    iget v5, p0, Lz9/a;->A:F

    sub-float v5, v1, v5

    iget v6, p0, Lz9/a;->B:F

    sub-float v6, p1, v6

    iput v0, p0, Lz9/a;->z:F

    iput v1, p0, Lz9/a;->A:F

    iput p1, p0, Lz9/a;->B:F

    mul-float/2addr v4, v4

    mul-float/2addr v5, v5

    add-float/2addr v4, v5

    mul-float/2addr v6, v6

    add-float/2addr v4, v6

    float-to-double v0, v4

    invoke-static {v0, v1}, Ljava/lang/Math;->sqrt(D)D

    move-result-wide v0

    long-to-double v2, v2

    div-double/2addr v0, v2

    const-wide v2, 0x40c3880000000000L    # 10000.0

    mul-double/2addr v0, v2

    const-wide v2, 0x40a7700000000000L    # 3000.0

    cmpl-double p1, v0, v2

    if-ltz p1, :cond_50

    iget-object p1, p0, Lz9/a;->t:Lz9/a$a;

    if-eqz p1, :cond_50

    invoke-interface {p1}, Lz9/a$a;->a()V

    :cond_50
    return-void
.end method

.method public onAccuracyChanged(Landroid/hardware/Sensor;I)V
    .registers 3

    return-void
.end method

.method public onSensorChanged(Landroid/hardware/SensorEvent;)V
    .registers 21

    move-object/from16 v0, p0

    move-object/from16 v1, p1

    iget-object v2, v1, Landroid/hardware/SensorEvent;->sensor:Landroid/hardware/Sensor;

    invoke-virtual {v2}, Landroid/hardware/Sensor;->getType()I

    move-result v2

    const/4 v3, 0x0

    const/16 v4, 0x12

    if-ne v2, v4, :cond_23

    iget-object v1, v1, Landroid/hardware/SensorEvent;->values:[F

    aget v1, v1, v3

    float-to-double v1, v1

    const-wide/high16 v3, 0x3ff0000000000000L    # 1.0

    cmpl-double v1, v1, v3

    if-nez v1, :cond_114

    iget-object v1, v0, Lz9/a;->t:Lz9/a$a;

    if-eqz v1, :cond_114

    invoke-interface {v1}, Lz9/a$a;->b()V

    goto/16 :goto_114

    :cond_23
    const/4 v4, 0x4

    const-wide/32 v5, 0xf4240

    const/4 v7, 0x2

    const/4 v8, 0x1

    if-ne v2, v4, :cond_51

    # v3.39: 进程内陀螺仪波形注入（免 root / 免 Xposed）
    invoke-static {v1}, Lcom/runpilot/inject/StepInject;->fillGyro(Landroid/hardware/SensorEvent;)V

    iget-object v2, v0, Lz9/a;->a:Lr9/r;

    if-eqz v2, :cond_114

    new-instance v2, Ljava/util/Date;

    invoke-direct {v2}, Ljava/util/Date;-><init>()V

    invoke-virtual {v2}, Ljava/util/Date;->getTime()J

    move-result-wide v9

    iget-wide v11, v1, Landroid/hardware/SensorEvent;->timestamp:J

    invoke-static {}, Ljava/lang/System;->nanoTime()J

    move-result-wide v13

    sub-long/2addr v11, v13

    div-long/2addr v11, v5

    add-long v17, v9, v11

    iget-object v13, v0, Lz9/a;->a:Lr9/r;

    iget-object v1, v1, Landroid/hardware/SensorEvent;->values:[F

    aget v14, v1, v3

    aget v15, v1, v8

    aget v16, v1, v7

    invoke-interface/range {v13 .. v18}, Lr9/r;->c(FFFJ)V

    goto/16 :goto_114

    :cond_51
    if-ne v2, v8, :cond_114

    # v3.39: 进程内加速度波形注入（免 root / 免 Xposed，直接改写 SensorEvent.values）
    invoke-static {v1}, Lcom/runpilot/inject/StepInject;->fillAccel(Landroid/hardware/SensorEvent;)V

    invoke-virtual/range {p0 .. p1}, Lz9/a;->h(Landroid/hardware/SensorEvent;)V

    iget-object v2, v0, Lz9/a;->a:Lr9/r;

    if-eqz v2, :cond_7a

    new-instance v2, Ljava/util/Date;

    invoke-direct {v2}, Ljava/util/Date;-><init>()V

    invoke-virtual {v2}, Ljava/util/Date;->getTime()J

    move-result-wide v9

    iget-wide v11, v1, Landroid/hardware/SensorEvent;->timestamp:J

    invoke-static {}, Ljava/lang/System;->nanoTime()J

    move-result-wide v13

    sub-long/2addr v11, v13

    div-long/2addr v11, v5

    add-long v17, v9, v11

    iget-object v13, v0, Lz9/a;->a:Lr9/r;

    iget-object v2, v1, Landroid/hardware/SensorEvent;->values:[F

    aget v14, v2, v3

    aget v15, v2, v8

    aget v16, v2, v7

    invoke-interface/range {v13 .. v18}, Lr9/r;->e(FFFJ)V

    :cond_7a
    move v2, v3

    :goto_7b
    const/4 v4, 0x3

    if-ge v2, v4, :cond_89

    iget-object v4, v0, Lz9/a;->b:[F

    iget-object v5, v1, Landroid/hardware/SensorEvent;->values:[F

    aget v5, v5, v2

    aput v5, v4, v2

    add-int/lit8 v2, v2, 0x1

    goto :goto_7b

    :cond_89
    iget-object v1, v0, Lz9/a;->b:[F

    aget v2, v1, v3

    aget v5, v1, v3

    mul-float/2addr v2, v5

    aget v5, v1, v8

    aget v6, v1, v8

    mul-float/2addr v5, v6

    add-float/2addr v2, v5

    aget v5, v1, v7

    aget v1, v1, v7

    mul-float/2addr v5, v1

    add-float/2addr v2, v5

    float-to-double v1, v2

    invoke-static {v1, v2}, Ljava/lang/Math;->sqrt(D)D

    move-result-wide v1

    double-to-float v1, v1

    iput v1, v0, Lz9/a;->o:F

    invoke-virtual {v0, v1}, Lz9/a;->b(F)V

    invoke-static {}, Ljava/lang/System;->currentTimeMillis()J

    move-result-wide v1

    iget-wide v5, v0, Lz9/a;->v:J

    sub-long/2addr v1, v5

    const-wide/16 v5, 0x64

    cmp-long v1, v1, v5

    if-gez v1, :cond_b5

    return-void

    :cond_b5
    iget-object v1, v0, Lz9/a;->x:Ljava/util/LinkedList;

    invoke-virtual {v1}, Ljava/util/LinkedList;->size()I

    move-result v1

    const/16 v2, 0xb4

    if-ge v1, v2, :cond_cb

    iget-object v1, v0, Lz9/a;->x:Ljava/util/LinkedList;

    iget v2, v0, Lz9/a;->o:F

    invoke-static {v2}, Ljava/lang/Float;->valueOf(F)Ljava/lang/Float;

    move-result-object v2

    invoke-virtual {v1, v2}, Ljava/util/LinkedList;->add(Ljava/lang/Object;)Z

    goto :goto_105

    :cond_cb
    iget-object v1, v0, Lz9/a;->x:Ljava/util/LinkedList;

    invoke-virtual {v1}, Ljava/util/LinkedList;->removeFirst()Ljava/lang/Object;

    iget-object v1, v0, Lz9/a;->x:Ljava/util/LinkedList;

    iget v2, v0, Lz9/a;->o:F

    invoke-static {v2}, Ljava/lang/Float;->valueOf(F)Ljava/lang/Float;

    move-result-object v2

    invoke-virtual {v1, v2}, Ljava/util/LinkedList;->addLast(Ljava/lang/Object;)V

    invoke-virtual/range {p0 .. p0}, Lz9/a;->d()F

    move-result v1

    const/high16 v2, 0x40000000    # 2.0f

    cmpl-float v5, v1, v2

    const/high16 v6, 0x40a00000    # 5.0f

    if-lez v5, :cond_ee

    cmpg-float v5, v1, v6

    if-gtz v5, :cond_ee

    iput v8, v0, Lz9/a;->u:I

    goto :goto_105

    :cond_ee
    cmpl-float v5, v1, v6

    if-lez v5, :cond_f5

    iput v7, v0, Lz9/a;->u:I

    goto :goto_105

    :cond_f5
    cmpg-float v2, v1, v2

    if-gtz v2, :cond_103

    float-to-double v1, v1

    const-wide/high16 v5, 0x3ff8000000000000L    # 1.5

    cmpl-double v1, v1, v5

    if-ltz v1, :cond_103

    iput v4, v0, Lz9/a;->u:I

    goto :goto_105

    :cond_103
    iput v3, v0, Lz9/a;->u:I

    :goto_105
    iget-object v1, v0, Lz9/a;->t:Lz9/a$a;

    if-eqz v1, :cond_10e

    iget v2, v0, Lz9/a;->u:I

    invoke-interface {v1, v2}, Lz9/a$a;->c(I)V

    :cond_10e
    invoke-static {}, Ljava/lang/System;->currentTimeMillis()J

    move-result-wide v1

    iput-wide v1, v0, Lz9/a;->v:J

    :cond_114
    :goto_114
    return-void
.end method
