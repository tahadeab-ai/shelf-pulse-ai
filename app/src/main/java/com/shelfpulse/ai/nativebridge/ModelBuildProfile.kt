package com.shelfpulse.ai.nativebridge

import com.shelfpulse.ai.BuildConfig

/**
 * Build-level model admission. A downloadable-engine development APK is
 * a separate, currently dormant native-capable build, not the published
 * Manual RC and not permission to load any downloaded/cached bytes.
 * A future sealed installed-pair + smoke consumer must explicitly admit
 * a new AI session; do not toggle a live manual review into inference.
 */
internal enum class ModelBuildProfile {
    PACKAGED,
    MANUAL_ONLY,
    DOWNLOADABLE_ENGINE_DORMANT;

    val manualWorkspace: Boolean get() = this != PACKAGED
    val permitsBundledModel: Boolean get() = this == PACKAGED
    val permitsLegacyNativeDispatch: Boolean get() = this == PACKAGED

    // The callback is the existing packaged asset/cache path. Dormant or
    // manual-only modes must return before it accesses any files/context.
    fun prepareBundledIfAllowed(prepare: () -> ModelStatus): ModelStatus =
        if (permitsBundledModel) prepare() else ModelStatus(isReady = false)

    companion object {
        fun fromFlags(manual: Boolean, downloadable: Boolean): ModelBuildProfile {
            require(!(manual && downloadable)) { "Conflicting model build profiles" }
            return when {
                manual -> MANUAL_ONLY
                downloadable -> DOWNLOADABLE_ENGINE_DORMANT
                else -> PACKAGED
            }
        }

        val current: ModelBuildProfile
            get() = fromFlags(BuildConfig.MODEL_FREE, BuildConfig.DOWNLOADABLE_ENGINE)
    }
}
