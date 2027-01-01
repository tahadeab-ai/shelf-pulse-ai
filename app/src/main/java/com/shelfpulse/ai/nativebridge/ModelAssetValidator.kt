package com.shelfpulse.ai.nativebridge

import android.content.Context
import android.os.Build
import android.util.Log

enum class ModelAssetFailure { REPAIR_SLOTS_EXHAUSTED }

data class ModelStatus(
    val isReady: Boolean,
    val paramPath: String? = null,
    val binPath: String? = null,
    val errorMessage: String? = null,
    val failure: ModelAssetFailure? = null
)

object ModelAssetValidator {

    private const val TAG = "ModelValidator"
    private const val ASSET_PARAM = "models/model.ncnn.param"
    private const val ASSET_BIN = "models/model.ncnn.bin"

    // Retry and ordinary startup both verify the current bundled bytes. An
    // exact verified cache is safe to reuse; an invalid cache is not overwritten.
    @Suppress("UNUSED_PARAMETER")
    fun prepareModels(context: Context, refreshPackaged: Boolean = false): ModelStatus {
        return ModelBuildProfile.current.prepareBundledIfAllowed { prepareBundled(context) }
    }

    private fun prepareBundled(context: Context): ModelStatus {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val version = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode
                else {
                    @Suppress("DEPRECATION")
                    info.versionCode.toLong()
                }
            val pair = PackagedModelCache.prepare(
                context.filesDir.canonicalFile.toPath(),
                version,
                { context.assets.open(ASSET_PARAM) },
                { context.assets.open(ASSET_BIN) }
            )
            ModelStatus(
                isReady = true,
                paramPath = pair.param.toString(),
                binPath = pair.bin.toString()
            )
        } catch (_: PackagedModelCache.RepairSlotsExhausted) {
            Log.w(TAG, "Bundled model repair slots exhausted")
            ModelStatus(isReady = false, errorMessage = "Bundled model repair slots exhausted",
                failure = ModelAssetFailure.REPAIR_SLOTS_EXHAUSTED)
        } catch (_: Exception) {
            // Never fall back to a legacy local model or expose a path/error detail.
            Log.w(TAG, "Bundled model pair unavailable")
            ModelStatus(isReady = false, errorMessage = "Bundled model pair unavailable")
        }
    }
}
