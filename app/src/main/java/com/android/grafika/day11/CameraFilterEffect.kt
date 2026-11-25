package com.android.grafika.day11

import android.util.Log
import androidx.camera.core.CameraEffect
import androidx.core.util.Consumer
import java.util.concurrent.Executor

class CameraFilterEffect(
    executor: Executor,
    processor: GlSurfaceProcessor
) : CameraEffect(
    PREVIEW or IMAGE_CAPTURE or VIDEO_CAPTURE,
    executor,
    processor,
    Consumer { error ->
        Log.e("CameraEffect", "滤镜处理失败", error)
    }
)