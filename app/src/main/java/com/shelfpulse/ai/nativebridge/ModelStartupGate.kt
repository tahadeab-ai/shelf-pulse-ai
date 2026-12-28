package com.shelfpulse.ai.nativebridge

enum class ModelStartupResult {
    READY,
    ASSETS_UNAVAILABLE,
    NATIVE_INIT_FAILED,
    REPAIR_SLOTS_EXHAUSTED;

    val canRetry: Boolean get() = this == ASSETS_UNAVAILABLE || this == NATIVE_INIT_FAILED
}

/**
 * A file being available is not proof that NCNN loaded it. Keep the successful
 * initialization process-scoped and serialize retries across Activity recreation.
 */
class ModelStartupGate {
    @Synchronized
    fun start(
        prepare: () -> ModelStatus,
        isEngineReady: () -> Boolean,
        initialize: (String, String) -> Boolean
    ): ModelStartupResult {
        if (isEngineReady()) return ModelStartupResult.READY
        val assets = try {
            prepare()
        } catch (_: PackagedModelCache.RepairSlotsExhausted) {
            return ModelStartupResult.REPAIR_SLOTS_EXHAUSTED
        } catch (e: Exception) {
            return ModelStartupResult.ASSETS_UNAVAILABLE
        }
        if (assets.failure == ModelAssetFailure.REPAIR_SLOTS_EXHAUSTED) {
            return ModelStartupResult.REPAIR_SLOTS_EXHAUSTED
        }
        val param = assets.paramPath
        val bin = assets.binPath
        if (!assets.isReady || param.isNullOrBlank() || bin.isNullOrBlank()) {
            return ModelStartupResult.ASSETS_UNAVAILABLE
        }
        return if (initialize(param, bin)) ModelStartupResult.READY else ModelStartupResult.NATIVE_INIT_FAILED
    }
}
