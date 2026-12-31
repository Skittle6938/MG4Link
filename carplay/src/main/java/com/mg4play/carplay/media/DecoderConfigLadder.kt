package com.mg4play.carplay.media

/**
 * The order in which to try optional `MediaFormat` keys when configuring a decoder, and what to fall
 * back to when one is rejected.
 *
 * Every optional key this project ever added was removed again, and the comment in [VideoDecoder.start]
 * records why: `KEY_PRIORITY` and `KEY_OPERATING_RATE` were measured being answered with
 * `codec does not support config priority (err -1010)` on the head units they were meant to help. The
 * problem was never the keys, it was that a rejected key took the whole session with it, so the only
 * safe number of optional keys was zero.
 *
 * A ladder changes that. Configure is attempted with the richest key set first and, if it throws, the
 * next attempt drops one tier. The last tier is always empty, so the worst case is exactly the
 * behaviour with no optional keys at all - which is what shipped before this existed. That makes any
 * future key cheap to try and impossible to regress on.
 *
 * The keys themselves come from Moonlight's `MediaCodecHelper`, which carries the only device-attributed
 * table of them anyone maintains. The official `KEY_LOW_LATENCY` only exists from API 30, and the five
 * vendor spellings below are what the same feature was called before that - including
 * `vdec-lowlatency`, which MediaTek's fork of ACodec translates to
 * `OMX.MTK.index.param.video.LowLatencyDecode`, and which is the decoder in the 1 GB unit from #839.
 *
 * Most vendor low-latency keys remain gated on [VideoDecoder]'s opt-in setting (off by default),
 * because no vendor key ships enabled without a hardware log from a device that accepted it.
 * [MTK_NO_REORDER] (`enableDecNoReorder`) is the first key proven on hardware (MG4 `mt2712_saic_eh32`,
 * `OMX.MTK.VIDEO.DECODER.AVC`, API 28), so it runs automatically for zero-reorder H.264 streams on
 * pre-API-30 MediaTek OMX decoders with [NO_OPTIONAL_KEYS] always preserved as the fallback rung.
 */
object DecoderConfigLadder {

    /** One rung: a label for the log and the integer keys to set. */
    data class Tier(val label: String, val integerKeys: Map<String, Int>)

    /** Android 11's official low-latency key. Named here so the string is not repeated. */
    const val KEY_LOW_LATENCY = "low-latency"

    /** API level at which [KEY_LOW_LATENCY] exists. */
    const val LOW_LATENCY_API = 30

    /**
     * MediaTek, via their modified ACodec. Also plumbed on Amazon's Amlogic devices, where per
     * Moonlight it does more than reduce latency - it is what makes their HEVC decoder emit frames at
     * all.
     */
    const val MTK_LOW_LATENCY = "vdec-lowlatency"

    /**
     * SAIC / MediaTek MT2712 Android 9 ACodec key (`libstagefright.so` `ACodec::configureCodec`
     * checks `strncmp(name, "OMX.MTK.VIDEO.DECODER", 21) == 0` and integer `enableDecNoReorder == 1`,
     * mapping it to `OMX.MTK.index.param.video.DecNoReorderMode`). Measured on MG4 (`mt2712_saic_eh32`,
     * `OMX.MTK.VIDEO.DECODER.AVC`, H.264 Baseline `num_reorder_frames=0`) cutting decode latency from
     * ~45 ms (1-frame reorder hold) down to ~5 ms.
     */
    const val MTK_NO_REORDER = "enableDecNoReorder"

    private const val MTK_OMX_DECODER_PREFIX = "OMX.MTK.VIDEO.DECODER"

    const val AMLOGIC_LOW_LATENCY = "vendor.low-latency.enable"
    const val QUALCOMM_LOW_LATENCY = "vendor.qti-ext-dec-low-latency.enable"
    const val EXYNOS_LOW_LATENCY = "vendor.rtc-ext-dec-low-latency.enable"
    const val HISILICON_LOW_LATENCY_REQ =
        "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-req"
    const val HISILICON_LOW_LATENCY_RDY =
        "vendor.hisi-ext-low-latency-video-dec.video-scene-for-low-latency-rdy"

    /** The empty rung. Always last, and always reached, so the fallback is the pre-existing behaviour. */
    val NO_OPTIONAL_KEYS = Tier("none", emptyMap())

    /**
     * Vendor low-latency keys for a decoder, matched on its name, or empty if the family is unknown.
     *
     * Matched by name rather than by `Build` properties because the decoder name is what the key
     * belongs to: a device can carry components from more than one vendor, and it is the component
     * that either understands the key or throws.
     */
    fun vendorLowLatencyKeys(codecName: String): Map<String, Int> {
        val name = codecName.lowercase()
        return when {
            name.contains(".mtk.") || name.contains("mediatek") -> mapOf(MTK_LOW_LATENCY to 1)
            name.contains("amlogic") -> mapOf(AMLOGIC_LOW_LATENCY to 1)
            name.contains(".qcom.") || name.contains(".qti.") -> mapOf(QUALCOMM_LOW_LATENCY to 1)
            name.contains("exynos") -> mapOf(EXYNOS_LOW_LATENCY to 1)
            name.contains(".hisi.") || name.contains("hisilicon") ->
                mapOf(HISILICON_LOW_LATENCY_REQ to 1, HISILICON_LOW_LATENCY_RDY to -1)
            else -> emptyMap()
        }
    }

    /**
     * Whether [codecName] is a MediaTek OMX video decoder matching ACodec's
     * `OMX.MTK.VIDEO.DECODER` prefix check for [MTK_NO_REORDER].
     */
    fun isMtkOmxVideoDecoder(codecName: String): Boolean =
        codecName.startsWith(MTK_OMX_DECODER_PREFIX, ignoreCase = true)

    /**
     * Whether a parsed H.264 SPS guarantees output order equals decode order (no B-frame
     * reordering), so disabling the decoder's reorder buffer via [MTK_NO_REORDER] cannot display
     * frames out of order. Returns false when the SPS was not parsed.
     */
    fun isZeroReorderH264(sps: ParameterSetInspector.H264Sps?): Boolean {
        if (sps == null) return false
        val declaredReorder = sps.maxNumReorderFrames
        if (declaredReorder != null) return declaredReorder == 0
        return sps.profileIdc == H264_BASELINE_PROFILE || sps.picOrderCntType == 2
    }

    private const val H264_BASELINE_PROFILE = 66

    /**
     * The rungs to try, richest first, always ending in [NO_OPTIONAL_KEYS].
     *
     * [lowLatencyRequested] false returns the single empty rung unless [mtkNoReorder] is true on a
     * pre-API-30 MediaTek OMX video decoder, in which case [MTK_NO_REORDER] is tried first with
     * [NO_OPTIONAL_KEYS] as fallback. When [lowLatencyRequested] is true, the official key is
     * preferred wherever the component advertises `FEATURE_LowLatency` and the platform is new
     * enough for the key to mean anything; otherwise the vendor spelling for that component is
     * tried. The official key is never combined with vendor keys.
     */
    fun tiers(
        codecName: String,
        sdkInt: Int,
        advertisesLowLatencyFeature: Boolean,
        lowLatencyRequested: Boolean,
        mtkNoReorder: Boolean = false,
    ): List<Tier> {
        val noReorderTier = if (mtkNoReorder && sdkInt < LOW_LATENCY_API && isMtkOmxVideoDecoder(codecName)) {
            Tier("mtk-no-reorder", mapOf(MTK_NO_REORDER to 1))
        } else {
            null
        }

        if (!lowLatencyRequested) {
            return if (noReorderTier != null) listOf(noReorderTier, NO_OPTIONAL_KEYS)
            else listOf(NO_OPTIONAL_KEYS)
        }

        if (sdkInt >= LOW_LATENCY_API && advertisesLowLatencyFeature) {
            return listOf(Tier("low-latency", mapOf(KEY_LOW_LATENCY to 1)), NO_OPTIONAL_KEYS)
        }

        val vendorKeys = vendorLowLatencyKeys(codecName)
        if (vendorKeys.isEmpty()) {
            return if (noReorderTier != null) listOf(noReorderTier, NO_OPTIONAL_KEYS)
            else listOf(NO_OPTIONAL_KEYS)
        }
        if (noReorderTier != null) {
            return listOf(
                Tier("vendor+mtk-no-reorder", vendorKeys + noReorderTier.integerKeys),
                Tier("vendor", vendorKeys),
                noReorderTier,
                NO_OPTIONAL_KEYS,
            )
        }
        return listOf(Tier("vendor", vendorKeys), NO_OPTIONAL_KEYS)
    }
}
