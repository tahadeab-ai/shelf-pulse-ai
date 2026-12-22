package com.shelfpulse.ai.nativebridge

enum class ModelStartupResult {
    READY,
    ASSETS_UNAVAILABLE,
    NATIVE_INIT_FAILED
}

/**
 * A file being available is not proof that NCNN loaded it. Keep the successful
 * initialization process-scoped and serialize retries across Activity recreation.
 */
class ModelStartupGate {
    private var ready = false

    @Synchronized
    fun start(
        prepare: () -> ModelStatus,
        initialize: (String, String) -> Boolean
    ): ModelStartupResult {
        if (ready) return ModelStartupResult.READY
        val assets = try {
            prepare()
        } catch (e: Exception) {
            return ModelStartupResult.ASSETS_UNAVAILABLE
        }
        val param = assets.paramPath
        val bin = assets.binPath
        if (!assets.isReady || param.isNullOrBlank() || bin.isNullOrBlank()) {
            return ModelStartupResult.ASSETS_UNAVAILABLE
        }
        ready = initialize(param, bin)
        return if (ready) ModelStartupResult.READY else ModelStartupResult.NATIVE_INIT_FAILED
    }
}
