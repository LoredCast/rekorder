// SPDX-License-Identifier: GPL-3.0-or-later
package com.rekorder.app.dsp;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Locale;

/**
 * Immutable configuration for Rekorder's studio DSP chain:
 * Preamp Gain + De-Hum Notch (50/60 Hz) + Soft Noise Gate + High-Pass Filter +
 * 5-Band Equalizer + Soft-Knee Compressor + Creative FX (Vocoder, Saturation,
 * Distortion, Modulation, Delay, Reverb) + True Peak / LUFS Normalizer,
 * with named presets and Auto-Apply persistence.
 */
public final class DspConfig {

    public static final float[] EQ_FREQS_HZ = {80f, 250f, 1000f, 4000f, 10000f};
    public static final String[] EQ_LABELS = {"80Hz", "250Hz", "1kHz", "4kHz", "10kHz"};

    public static final int DIST_OVERDRIVE = 0;
    public static final int DIST_FUZZ = 1;
    public static final int DIST_BITCRUSH = 2;
    public static final String[] DIST_MODE_LABELS = {"OVERDRIVE", "FUZZ", "BITCRUSH"};

    public static final int MOD_CHORUS = 0;
    public static final int MOD_FLANGER = 1;
    public static final int MOD_PHASER = 2;
    public static final int MOD_TREMOLO = 3;
    public static final String[] MOD_MODE_LABELS = {"CHORUS", "FLANGER", "PHASER", "TREMOLO"};

    /** Immutable creative FX rack settings (Saturation, Distortion, Modulation, Vocoder, Delay, Reverb). */
    public static final class CreativeFx {
        public final boolean satEnabled;
        public final float satDrive;        // [0..1]
        public final float satMix;          // [0..1]

        public final boolean distEnabled;
        public final int distMode;          // DIST_OVERDRIVE / DIST_FUZZ / DIST_BITCRUSH
        public final float distDrive;       // [0..1]
        public final float distTone;        // [0..1]
        public final float distMix;         // [0..1]

        public final boolean modEnabled;
        public final int modMode;           // MOD_CHORUS / MOD_FLANGER / MOD_PHASER / MOD_TREMOLO
        public final float modRateHz;       // [0.1..8.0]
        public final float modDepth;        // [0..1]
        public final float modMix;          // [0..1]

        public final boolean vocEnabled;
        public final float vocPitchHz;      // [65..440]
        public final float vocMix;          // [0..1]

        public final boolean delayEnabled;
        public final float delayTimeMs;     // [40..1000]
        public final float delayFeedback;   // [0..0.85]
        public final float delayMix;        // [0..1]
        public final boolean delayPingPong;

        public final boolean reverbEnabled;
        public final float reverbRoom;      // [0..1]
        public final float reverbDamp;      // [0..1]
        public final float reverbMix;       // [0..1]

        public CreativeFx(boolean satEnabled, float satDrive, float satMix,
                          boolean distEnabled, int distMode, float distDrive, float distTone, float distMix,
                          boolean modEnabled, int modMode, float modRateHz, float modDepth, float modMix,
                          boolean vocEnabled, float vocPitchHz, float vocMix,
                          boolean delayEnabled, float delayTimeMs, float delayFeedback, float delayMix, boolean delayPingPong,
                          boolean reverbEnabled, float reverbRoom, float reverbDamp, float reverbMix) {
            this.satEnabled = satEnabled;
            this.satDrive = clamp(satDrive, 0f, 1f);
            this.satMix = clamp(satMix, 0f, 1f);
            this.distEnabled = distEnabled;
            this.distMode = (distMode >= 0 && distMode <= 2) ? distMode : DIST_OVERDRIVE;
            this.distDrive = clamp(distDrive, 0f, 1f);
            this.distTone = clamp(distTone, 0f, 1f);
            this.distMix = clamp(distMix, 0f, 1f);
            this.modEnabled = modEnabled;
            this.modMode = (modMode >= 0 && modMode <= 3) ? modMode : MOD_CHORUS;
            this.modRateHz = clamp(modRateHz, 0.1f, 8.0f);
            this.modDepth = clamp(modDepth, 0f, 1f);
            this.modMix = clamp(modMix, 0f, 1f);
            this.vocEnabled = vocEnabled;
            this.vocPitchHz = clamp(vocPitchHz, 65f, 440f);
            this.vocMix = clamp(vocMix, 0f, 1f);
            this.delayEnabled = delayEnabled;
            this.delayTimeMs = clamp(delayTimeMs, 40f, 1000f);
            this.delayFeedback = clamp(delayFeedback, 0f, 0.85f);
            this.delayMix = clamp(delayMix, 0f, 1f);
            this.delayPingPong = delayPingPong;
            this.reverbEnabled = reverbEnabled;
            this.reverbRoom = clamp(reverbRoom, 0f, 1f);
            this.reverbDamp = clamp(reverbDamp, 0f, 1f);
            this.reverbMix = clamp(reverbMix, 0f, 1f);
        }

        public static CreativeFx bypass() {
            return new CreativeFx(
                    false, 0.35f, 0.50f,
                    false, DIST_OVERDRIVE, 0.50f, 0.65f, 0.60f,
                    false, MOD_CHORUS, 1.2f, 0.50f, 0.45f,
                    false, 130.8f, 0.85f,
                    false, 280f, 0.38f, 0.28f, true,
                    false, 0.55f, 0.45f, 0.25f
            );
        }

        public boolean hasAnyEnabled() {
            return satEnabled || distEnabled || modEnabled || vocEnabled || delayEnabled || reverbEnabled;
        }

        public void appendSummary(StringBuilder sb) {
            if (vocEnabled) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append("VOC");
            }
            if (satEnabled) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append("SAT");
            }
            if (distEnabled) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(DIST_MODE_LABELS[distMode]);
            }
            if (modEnabled) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(MOD_MODE_LABELS[modMode]);
            }
            if (delayEnabled) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append("DLY");
            }
            if (reverbEnabled) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append("REV");
            }
        }

        public JSONObject toJson() throws JSONException {
            JSONObject o = new JSONObject();
            o.put("satEnabled", satEnabled);
            o.put("satDrive", satDrive);
            o.put("satMix", satMix);
            o.put("distEnabled", distEnabled);
            o.put("distMode", distMode);
            o.put("distDrive", distDrive);
            o.put("distTone", distTone);
            o.put("distMix", distMix);
            o.put("modEnabled", modEnabled);
            o.put("modMode", modMode);
            o.put("modRateHz", modRateHz);
            o.put("modDepth", modDepth);
            o.put("modMix", modMix);
            o.put("vocEnabled", vocEnabled);
            o.put("vocPitchHz", vocPitchHz);
            o.put("vocMix", vocMix);
            o.put("delayEnabled", delayEnabled);
            o.put("delayTimeMs", delayTimeMs);
            o.put("delayFeedback", delayFeedback);
            o.put("delayMix", delayMix);
            o.put("delayPingPong", delayPingPong);
            o.put("reverbEnabled", reverbEnabled);
            o.put("reverbRoom", reverbRoom);
            o.put("reverbDamp", reverbDamp);
            o.put("reverbMix", reverbMix);
            return o;
        }

        public static CreativeFx fromJson(JSONObject o) {
            if (o == null) return bypass();
            return new CreativeFx(
                    o.optBoolean("satEnabled", false),
                    (float) o.optDouble("satDrive", 0.35),
                    (float) o.optDouble("satMix", 0.50),
                    o.optBoolean("distEnabled", false),
                    o.optInt("distMode", DIST_OVERDRIVE),
                    (float) o.optDouble("distDrive", 0.50),
                    (float) o.optDouble("distTone", 0.65),
                    (float) o.optDouble("distMix", 0.60),
                    o.optBoolean("modEnabled", false),
                    o.optInt("modMode", MOD_CHORUS),
                    (float) o.optDouble("modRateHz", 1.2),
                    (float) o.optDouble("modDepth", 0.50),
                    (float) o.optDouble("modMix", 0.45),
                    o.optBoolean("vocEnabled", false),
                    (float) o.optDouble("vocPitchHz", 130.8),
                    (float) o.optDouble("vocMix", 0.85),
                    o.optBoolean("delayEnabled", false),
                    (float) o.optDouble("delayTimeMs", 280.0),
                    (float) o.optDouble("delayFeedback", 0.38),
                    (float) o.optDouble("delayMix", 0.28),
                    o.optBoolean("delayPingPong", true),
                    o.optBoolean("reverbEnabled", false),
                    (float) o.optDouble("reverbRoom", 0.55),
                    (float) o.optDouble("reverbDamp", 0.45),
                    (float) o.optDouble("reverbMix", 0.25)
            );
        }
    }

    public final String presetName;
    public final boolean autoApply;

    // Input Preamp Trim (digital gain before DSP: [-12, +24] dB, 0 = bypass)
    public final float inputGainDb;

    // De-Hum Mains Notch (0 = off, 50 = 50/100 Hz, 60 = 60/120 Hz)
    public final int deHumHz;

    // Soft Noise Gate
    public final boolean gateEnabled;
    public final float gateThresholdDb; // [-60, -20]

    // Equalizer + HPF
    public final boolean eqEnabled;
    public final int hpfHz;           // 0 = off, 80, or 120
    public final float[] eqBandsDb;   // length 5, each [-12, +12]

    // Compressor
    public final boolean compEnabled;
    public final float compThresholdDb; // [-40, 0]
    public final float compRatio;       // [1.0, 20]
    public final float compAttackMs;    // [0.5, 100]
    public final float compReleaseMs;   // [20, 1000]
    public final float compMakeupDb;    // [0, 24]

    // Normalizer (exact constant-gain pass on Stop / Export: True Peak dBFS or BS.1770 LUFS)
    public final boolean normEnabled;
    public final float normTargetDb;    // Peak: [-12.0, -0.1] dBFS; LUFS: [-24.0, -10.0] LUFS
    public final boolean normUseLufs;

    // Creative FX Rack (Vocoder, Saturation, Distortion, Modulation, Delay, Reverb)
    public final CreativeFx fx;

    public DspConfig(String presetName, boolean autoApply,
                     boolean eqEnabled, int hpfHz, float[] eqBandsDb,
                     boolean compEnabled, float compThresholdDb, float compRatio,
                     float compAttackMs, float compReleaseMs, float compMakeupDb,
                     boolean normEnabled, float normTargetDb) {
        this(presetName, autoApply, 0f, 0, false, -45f,
                eqEnabled, hpfHz, eqBandsDb,
                compEnabled, compThresholdDb, compRatio, compAttackMs, compReleaseMs, compMakeupDb,
                normEnabled, normTargetDb, false, CreativeFx.bypass());
    }

    public DspConfig(String presetName, boolean autoApply, float inputGainDb,
                     boolean eqEnabled, int hpfHz, float[] eqBandsDb,
                     boolean compEnabled, float compThresholdDb, float compRatio,
                     float compAttackMs, float compReleaseMs, float compMakeupDb,
                     boolean normEnabled, float normTargetDb) {
        this(presetName, autoApply, inputGainDb, 0, false, -45f,
                eqEnabled, hpfHz, eqBandsDb,
                compEnabled, compThresholdDb, compRatio, compAttackMs, compReleaseMs, compMakeupDb,
                normEnabled, normTargetDb, false, CreativeFx.bypass());
    }

    public DspConfig(String presetName, boolean autoApply, float inputGainDb,
                     int deHumHz, boolean gateEnabled, float gateThresholdDb,
                     boolean eqEnabled, int hpfHz, float[] eqBandsDb,
                     boolean compEnabled, float compThresholdDb, float compRatio,
                     float compAttackMs, float compReleaseMs, float compMakeupDb,
                     boolean normEnabled, float normTargetDb, boolean normUseLufs) {
        this(presetName, autoApply, inputGainDb, deHumHz, gateEnabled, gateThresholdDb,
                eqEnabled, hpfHz, eqBandsDb,
                compEnabled, compThresholdDb, compRatio, compAttackMs, compReleaseMs, compMakeupDb,
                normEnabled, normTargetDb, normUseLufs, CreativeFx.bypass());
    }

    public DspConfig(String presetName, boolean autoApply, float inputGainDb,
                     int deHumHz, boolean gateEnabled, float gateThresholdDb,
                     boolean eqEnabled, int hpfHz, float[] eqBandsDb,
                     boolean compEnabled, float compThresholdDb, float compRatio,
                     float compAttackMs, float compReleaseMs, float compMakeupDb,
                     boolean normEnabled, float normTargetDb, boolean normUseLufs,
                     CreativeFx fx) {
        this.presetName = (presetName != null && !presetName.trim().isEmpty()) ? presetName.trim() : "Custom";
        this.autoApply = autoApply;
        this.inputGainDb = clamp(inputGainDb, -12f, 24f);
        this.deHumHz = (deHumHz == 50 || deHumHz == 60) ? deHumHz : 0;
        this.gateEnabled = gateEnabled;
        this.gateThresholdDb = clamp(gateThresholdDb, -60f, -20f);
        this.eqEnabled = eqEnabled;
        this.hpfHz = (hpfHz == 80 || hpfHz == 120) ? hpfHz : 0;
        this.eqBandsDb = new float[5];
        if (eqBandsDb != null) {
            for (int i = 0; i < 5 && i < eqBandsDb.length; i++) {
                this.eqBandsDb[i] = clamp(eqBandsDb[i], -12f, 12f);
            }
        }
        this.compEnabled = compEnabled;
        this.compThresholdDb = clamp(compThresholdDb, -40f, 0f);
        this.compRatio = clamp(compRatio, 1.0f, 20.0f);
        this.compAttackMs = clamp(compAttackMs, 0.5f, 100f);
        this.compReleaseMs = clamp(compReleaseMs, 20f, 1000f);
        this.compMakeupDb = clamp(compMakeupDb, 0f, 24f);
        this.normEnabled = normEnabled;
        this.normUseLufs = normUseLufs;
        this.normTargetDb = normUseLufs
                ? clamp(normTargetDb, -24f, -10f)
                : clamp(normTargetDb, -12f, -0.1f);
        this.fx = (fx != null) ? fx : CreativeFx.bypass();
    }

    public static DspConfig rawBypass() {
        return new DspConfig(
                "Raw (Bypass)", false, 0f, 0, false, -45f,
                false, 0, new float[]{0f, 0f, 0f, 0f, 0f},
                false, -18f, 4.0f, 10f, 120f, 4f,
                false, -1.0f, false, CreativeFx.bypass()
        );
    }

    public boolean hasInputGain() {
        return Math.abs(inputGainDb) >= 0.05f;
    }

    public boolean hasDeHum() {
        return deHumHz == 50 || deHumHz == 60;
    }

    public boolean hasCreativeFx() {
        return fx != null && fx.hasAnyEnabled();
    }

    public boolean hasRealTimeFx() {
        return autoApply && (hasInputGain() || hasDeHum() || gateEnabled || eqEnabled || compEnabled || hasCreativeFx());
    }

    /** True if any real-time module is configured regardless of autoApply (used for live playback auditioning). */
    public boolean hasAnyRealTimeModuleEnabled() {
        return hasInputGain() || hasDeHum() || gateEnabled || eqEnabled || compEnabled || hasCreativeFx();
    }

    public boolean hasNormalizer() {
        return autoApply && normEnabled;
    }

    public boolean hasAnyActiveFx() {
        return autoApply && (hasInputGain() || hasDeHum() || gateEnabled || eqEnabled || compEnabled
                || hasCreativeFx() || normEnabled);
    }

    /** True if any DSP module (real-time or normalizer) is enabled, regardless of autoApply. */
    public boolean hasAnyConfiguredModule() {
        return hasAnyRealTimeModuleEnabled() || normEnabled;
    }

    public DspConfig withAutoApply(boolean enable) {
        return new DspConfig(presetName, enable, inputGainDb, deHumHz, gateEnabled, gateThresholdDb,
                eqEnabled, hpfHz, eqBandsDb,
                compEnabled, compThresholdDb, compRatio, compAttackMs, compReleaseMs, compMakeupDb,
                normEnabled, normTargetDb, normUseLufs, fx);
    }

    public DspConfig withName(String name) {
        return new DspConfig(name, autoApply, inputGainDb, deHumHz, gateEnabled, gateThresholdDb,
                eqEnabled, hpfHz, eqBandsDb,
                compEnabled, compThresholdDb, compRatio, compAttackMs, compReleaseMs, compMakeupDb,
                normEnabled, normTargetDb, normUseLufs, fx);
    }

    public DspConfig withCreativeFx(CreativeFx newFx) {
        return new DspConfig(presetName, autoApply, inputGainDb, deHumHz, gateEnabled, gateThresholdDb,
                eqEnabled, hpfHz, eqBandsDb,
                compEnabled, compThresholdDb, compRatio, compAttackMs, compReleaseMs, compMakeupDb,
                normEnabled, normTargetDb, normUseLufs, newFx);
    }

    public String activeModulesSummary() {
        if (!hasAnyActiveFx()) return "BYPASS (BIT-EXACT RAW)";
        return configuredModulesSummary();
    }

    /** Summary of configured modules regardless of autoApply (used for live playback FX & export). */
    public String configuredModulesSummary() {
        if (!hasAnyConfiguredModule()) return "BYPASS (BIT-EXACT RAW)";
        StringBuilder sb = new StringBuilder();
        if (hasInputGain()) {
            sb.append(String.format(Locale.US, "GAIN %+.0fdB", inputGainDb));
        }
        if (hasDeHum()) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append("DEHUM ").append(deHumHz).append("Hz");
        }
        if (gateEnabled) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(String.format(Locale.US, "GATE %.0fdB", gateThresholdDb));
        }
        if (eqEnabled) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append("EQ");
            if (hpfHz > 0) sb.append("+HPF");
        }
        if (compEnabled) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(String.format(Locale.US, "COMP %.0f:1", compRatio));
        }
        if (hasCreativeFx()) {
            fx.appendSummary(sb);
        }
        if (normEnabled) {
            if (sb.length() > 0) sb.append(" | ");
            sb.append(normUseLufs
                    ? String.format(Locale.US, "%.0f LUFS", normTargetDb)
                    : String.format(Locale.US, "NORM %.1fdB", normTargetDb));
        }
        return sb.toString();
    }

    public JSONObject toJson() throws JSONException {
        JSONObject o = new JSONObject();
        o.put("name", presetName);
        o.put("autoApply", autoApply);
        o.put("inputGainDb", inputGainDb);
        o.put("deHumHz", deHumHz);
        o.put("gateEnabled", gateEnabled);
        o.put("gateThresholdDb", gateThresholdDb);
        o.put("eqEnabled", eqEnabled);
        o.put("hpfHz", hpfHz);
        JSONArray bands = new JSONArray();
        for (float b : eqBandsDb) bands.put(b);
        o.put("eqBandsDb", bands);
        o.put("compEnabled", compEnabled);
        o.put("compThresholdDb", compThresholdDb);
        o.put("compRatio", compRatio);
        o.put("compAttackMs", compAttackMs);
        o.put("compReleaseMs", compReleaseMs);
        o.put("compMakeupDb", compMakeupDb);
        o.put("normEnabled", normEnabled);
        o.put("normTargetDb", normTargetDb);
        o.put("normUseLufs", normUseLufs);
        o.put("creativeFx", fx.toJson());
        return o;
    }

    public static DspConfig fromJson(JSONObject o) {
        if (o == null) return rawBypass();
        float[] bands = new float[5];
        JSONArray arr = o.optJSONArray("eqBandsDb");
        if (arr != null) {
            for (int i = 0; i < 5 && i < arr.length(); i++) {
                bands[i] = (float) arr.optDouble(i, 0.0);
            }
        }
        boolean useLufs = o.optBoolean("normUseLufs", false);
        double defaultNorm = useLufs ? -16.0 : -1.0;
        CreativeFx cfx = CreativeFx.fromJson(o.optJSONObject("creativeFx"));
        return new DspConfig(
                o.optString("name", "Custom"),
                o.optBoolean("autoApply", true),
                (float) o.optDouble("inputGainDb", 0.0),
                o.optInt("deHumHz", 0),
                o.optBoolean("gateEnabled", false),
                (float) o.optDouble("gateThresholdDb", -45.0),
                o.optBoolean("eqEnabled", false),
                o.optInt("hpfHz", 0),
                bands,
                o.optBoolean("compEnabled", false),
                (float) o.optDouble("compThresholdDb", -18.0),
                (float) o.optDouble("compRatio", 4.0),
                (float) o.optDouble("compAttackMs", 10.0),
                (float) o.optDouble("compReleaseMs", 120.0),
                (float) o.optDouble("compMakeupDb", 4.0),
                o.optBoolean("normEnabled", false),
                (float) o.optDouble("normTargetDb", defaultNorm),
                useLufs,
                cfx
        );
    }

    public float[] copyBands() {
        return Arrays.copyOf(eqBandsDb, 5);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
