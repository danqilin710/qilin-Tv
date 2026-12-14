package com.qilin.fongmimedia3compat

import android.content.Context
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory

/**
 * Verifies that the current Kotlin 1.9.25 compiler can consume the pinned
 * NextLib artifact metadata. This class is never packaged into QilinTV.
 */
class KotlinMetadataProbe {
    fun createFactory(context: Context): NextRenderersFactory =
        NextRenderersFactory(context)
}
