package com.hinnka.mycamera.gyro.vendor

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.os.Build
import com.hinnka.mycamera.utils.DeviceUtil

/**
 * OEM vendor EIS ("Super Stabilization") keys, discovered generically.
 *
 * Approach taken from SmoothCam: instead of guessing hardcoded key names, we
 * enumerate every CaptureRequest.Key and CameraCharacteristics.Key advertised
 * by the HAL, keep the vendor names (not starting with "android.") that look
 * stabilization-related ("eis", "stabili", "antivideo", "ois"), and map each
 * discovery to a concrete value by vendor family:
 *
 *  - MediaTek: com.mediatek.eisfeature.eismode (INT, advertised default,
 *    0 when off), com.mediatek.eisfeature.previeweis,
 *    com.mediatek.streamingfeature.recordState (1 while recording, 0 when not,
 *    only when availableRecordStates contains 1).
 *  - Qualcomm: org.codeaurora.qcamera3.sessionParameters.EISMode (INT, 0/1/2,
 *    a SESSION parameter — applied through the session's initial request).
 *  - Transsion (Infinix/Tecno): com.transsion.antivideoMode,
 *    com.transsion.zoomEisMode, com.transsion.tranOisMode (3).
 *  - Xiaomi: xiaomi.video.recordControl and friends.
 *  - Anything else discovered generically is set to 1 (best effort INT/BYTE).
 *
 * Discovery results are cached per camera id. Every applied key is verified
 * against subsequent CaptureResults via [isAccepted]; if the HAL never echoes
 * a key back the UI chip disappears and the feature reports unsupported.
 */
object VendorEisKeys {

    private const val TAG = "VendorEisKeys"

    enum class ValueType { INT, BYTE }

    data class Candidate(
        val keyName: String,
        val valueType: ValueType,
        val value: Int,
        /** True when the key is a HAL session parameter (set on the session's initial request). */
        val isSessionParameter: Boolean,
    )

    data class Discovery(
        val cameraId: String,
        val vendorFamily: String,
        /** Vendor stabilization-looking keys the HAL actually advertises (requests + characteristics). */
        val detectedNames: List<String>,
        /** Keys we intend to set, in priority order. */
        val candidates: List<Candidate>,
    )

    /** One vendor key that was set on a request builder without throwing. */
    data class AppliedKey(val keyName: String, val valueType: ValueType)

    private val lock = Any()
    private val cacheByCameraId = LinkedHashMap<String, Discovery>()

    @Volatile
    private var lastSummary: String? = null

    private fun looksVendorEis(nameLower: String): Boolean {
        return nameLower.contains("eis") ||
            nameLower.contains("stabili") ||
            nameLower.contains("antivideo") ||
            nameLower.contains("ois")
    }

    private fun vendorFamilyFor(manufacturer: String, brand: String, detected: List<String>): String {
        val man = manufacturer.lowercase().trim()
        val brd = brand.lowercase().trim()
        val joined = detected.joinToString(" ").lowercase()
        return if (joined.contains("mediatek")) {
            "MediaTek"
        } else if (joined.contains("codeaurora") || joined.contains("quic.") || joined.contains("qualcomm")) {
            "Qualcomm"
        } else if (joined.contains("transsion")) {
            "Transsion"
        } else if (joined.contains("xiaomi")) {
            "Xiaomi"
        } else if (DeviceUtil.isQualcomm) {
            "Qualcomm"
        } else if (man.contains("samsung") || brd.contains("samsung")) {
            "Samsung"
        } else if (man.contains("oppo") || man.contains("oplus") || man.contains("oneplus") ||
            man.contains("realme") || brd.contains("oppo") || brd.contains("oplus")
        ) {
            "OPPO/Oplus"
        } else if (man.contains("motorola") || brd.contains("motorola")) {
            "Motorola"
        } else if (man.contains("transsion") || brd.contains("transsion") ||
            brd.contains("infinix") || brd.contains("tecno") || brd.contains("itel")
        ) {
            "Transsion"
        } else if (man.contains("xiaomi") || brd.contains("xiaomi") || brd.contains("redmi")) {
            "Xiaomi"
        } else {
            man.ifBlank { "Unknown" }
        }
    }

    /** Best-effort read of a characteristics value regardless of its Java type. */
    private fun characteristicsValue(characteristics: CameraCharacteristics, keyName: String): Any? {
        val knownTypes = listOf(
            Int::class.java,
            IntArray::class.java,
            Long::class.java,
            LongArray::class.java,
            Float::class.java,
            FloatArray::class.java,
            Byte::class.java,
            ByteArray::class.java,
        )
        for (type in knownTypes) {
            try {
                val value = characteristics.get(CameraCharacteristics.Key(keyName, type))
                if (value != null) return value
            } catch (e: Exception) {
                // wrong Java type for this tag — try the next one
            }
        }
        return null
    }

    private fun intArrayContains(value: Any?, wanted: Int): Boolean {
        val array = value as? IntArray ?: return false
        return array.contains(wanted)
    }

    /** Pick the "advertised default" EIS mode value: highest advertised mode, or 1. */
    private fun pickAdvertisedMode(value: Any?): Int {
        val array = value as? IntArray
        if (array == null || array.isEmpty()) return 1
        return array.max()
    }

    private fun safeMaxAdvertisedMode(characteristics: CameraCharacteristics, prefix: String, keyNames: List<String>): Int {
        val names = keyNames.filter { it.lowercase().startsWith(prefix) }
        for (name in names) {
            val value = characteristicsValue(characteristics, name)
            val array = value as? IntArray
            if (array != null && array.isNotEmpty()) {
                return array.max()
            }
        }
        return 1
    }

    private fun candidateFor(
        keyName: String,
        family: String,
        characteristics: CameraCharacteristics,
        recording: Boolean,
    ): Candidate? {
        val name = keyName
        val lower = name.lowercase()
        val isSession = lower.contains("sessionparameter") || lower.contains("session_parameters")
        return if (lower.contains("com.mediatek.eisfeature.eismode")) {
            val mode = if (recording) {
                pickAdvertisedMode(
                    characteristicsValue(
                        characteristics,
                        "com.mediatek.eisfeature.availablerelativeobjectiveeismode"
                    )
                )
            } else {
                0
            }
            Candidate(name, ValueType.INT, mode, isSession)
        } else if (lower.startsWith("com.mediatek.eisfeature.available")) {
            // Characteristics-only descriptor of advertised modes — not a request key.
            null
        } else if (lower.contains("com.mediatek.streamingfeature.recordstate")) {
            val available = characteristicsValue(
                characteristics,
                "com.mediatek.streamingfeature.availablerecordstates"
            )
            if (!intArrayContains(available, 1)) null else Candidate(name, ValueType.INT, if (recording) 1 else 0, isSession)
        } else if (lower.contains("org.codeaurora.qcamera3.sessionparameters.eismode")) {
            val mode2Available = intArrayContains(
                characteristicsValue(characteristics, "org.codeaurora.qcamera3.eis.eismode_range"),
                2
            )
            val value = when {
                recording && mode2Available -> 2
                recording -> 1
                else -> 0
            }
            Candidate(name, ValueType.INT, value, true)
        } else if (lower.contains("org.codeaurora.qcamera3.eis.")) {
            null
        } else if (lower.contains("com.transsion.antivideomode") ||
            lower.contains("com.transsion.zoomeismode") ||
            lower.contains("com.transsion.tranoismode")
        ) {
            val value = if (recording) 1 else 0
            Candidate(name, ValueType.INT, value, isSession)
        } else if (lower.startsWith("xiaomi.") && recording) {
            Candidate(name, ValueType.INT, 1, isSession)
        } else {
            Candidate(name, ValueType.INT, 1, isSession)
        }
    }

    /**
     * Enumerate every vendor stabilization key the HAL advertises and map them
     * to concrete values for [recording] state. Cached per camera id.
     */
    fun discover(cameraId: String, characteristics: CameraCharacteristics, recording: Boolean): Discovery {
        synchronized(lock) {
            val cached = cacheByCameraId[cameraId]
            if (cached != null && cached.candidates.all { candidate ->
                    // recording-state candidates change value over time, rebuild them
                    val rebuilt = candidateFor(candidate.keyName, cached.vendorFamily, characteristics, recording)
                    rebuilt == null || rebuilt.value == candidate.value
                }
            ) {
                return cached
            }
            val requestKeyNames = try {
                characteristics.getAvailableCaptureRequestKeys().map { it.name }
            } catch (e: Exception) {
                emptyList<String>()
            }
            val characteristicKeyNames = try {
                characteristics.keys.map { it.name }
            } catch (e: Exception) {
                emptyList<String>()
            }
            val allNames = LinkedHashSet(requestKeyNames)
            allNames.addAll(characteristicKeyNames)
            val detected = allNames.filter { name ->
                val lower = name.lowercase()
                !lower.startsWith("android.") && looksVendorEis(lower)
            }
            val family = vendorFamilyFor(Build.MANUFACTURER ?: "", Build.BRAND ?: "", detected)
            val candidates = detected.filter { requestKeyNames.contains(it) }.mapNotNull { keyName ->
                try {
                    candidateFor(keyName, family, characteristics, recording)
                } catch (e: Exception) {
                    null
                }
            }
            val discovery = Discovery(cameraId, family, detected, candidates)
            cacheByCameraId[cameraId] = discovery
            lastSummary = "${detected.size} vendor EIS key(s) detected (${discovery.vendorFamily})"
            return discovery
        }
    }

    /** Cached discovery for a camera id, or null when never scanned. */
    fun discoveryFor(cameraId: String): Discovery? = synchronized(lock) { cacheByCameraId[cameraId] }

    /** Human-readable summary of the most recent discovery scan, for the Settings description. */
    fun lastDiscoverySummary(): String? = lastSummary

    private fun setKey(builder: CaptureRequest.Builder, candidate: Candidate): Boolean {
        return try {
            builder.set(CaptureRequest.Key(candidate.keyName, Int::class.java), candidate.value)
            true
        } catch (e: Exception) {
            try {
                builder.set(CaptureRequest.Key(candidate.keyName, Byte::class.java), candidate.value.toByte())
                true
            } catch (e2: Exception) {
                false
            }
        }
    }

    /** Keys meant for the session's initial request (HAL session parameters). */
    fun sessionCandidates(discovery: Discovery?): List<Candidate> =
        discovery?.candidates?.filter { it.isSessionParameter } ?: emptyList()

    /** Keys meant for every repeating request. */
    fun requestCandidates(discovery: Discovery?): List<Candidate> =
        discovery?.candidates?.filter { !it.isSessionParameter } ?: emptyList()

    /**
     * Apply all repeating-request vendor keys to [builder].
     * Returns the keys set without throwing ("applied", not yet "accepted").
     */
    fun apply(builder: CaptureRequest.Builder, discovery: Discovery?, recording: Boolean): List<AppliedKey> {
        val applied = mutableListOf<AppliedKey>()
        for (candidate in requestCandidates(discovery)) {
            if (setKey(builder, candidate)) {
                applied += AppliedKey(candidate.keyName, candidate.valueType)
            }
        }
        return applied
    }

    /**
     * Apply session-parameter vendor keys to the builder that feeds
     * [android.hardware.camera2.params.SessionConfiguration.setSessionParameters].
     */
    fun applySessionParameters(builder: CaptureRequest.Builder, discovery: Discovery?, recording: Boolean): List<AppliedKey> {
        val applied = mutableListOf<AppliedKey>()
        for (candidate in sessionCandidates(discovery)) {
            if (setKey(builder, candidate)) {
                applied += AppliedKey(candidate.keyName, candidate.valueType)
            }
        }
        return applied
    }

    /**
     * Explicitly turn the known vendor EIS keys OFF (mode 0) so the OEM
     * pipeline does not keep stabilizing after the user toggled the feature
     * off mid-session. Unknown/discovered-only keys are left untouched.
     */
    fun applyDisabled(builder: CaptureRequest.Builder, discovery: Discovery?): List<String> {
        val offKeys = discovery?.detectedNames ?: return emptyList()
        val disabled = mutableListOf<String>()
        for (name in offKeys) {
            val lower = name.lowercase()
            val isModeKey = lower.contains("eismode") ||
                lower.contains("eisfeature.eis") ||
                lower.contains("antivideomode") ||
                lower.contains("recordcontrol")
            if (!isModeKey) continue
            try {
                builder.set(CaptureRequest.Key(name, Int::class.java), 0)
                disabled += name
            } catch (e: Exception) {
                // key not settable as INT — ignore
            }
        }
        return disabled
    }

    /**
     * True when at least one applied key came back in a CaptureResult with a
     * non-null value — i.e. the device actually honored it.
     */
    fun isAccepted(result: CaptureResult, applied: List<AppliedKey>): Boolean {
        return applied.any { entry ->
            try {
                if (entry.valueType == ValueType.INT) {
                    result.get(CaptureResult.Key<Int>(entry.keyName, Int::class.java))
                } else {
                    result.get(CaptureResult.Key<Byte>(entry.keyName, Byte::class.java))
                } != null
            } catch (e: Exception) {
                false
            }
        }
    }
}
