// SPDX-License-Identifier: GPL-3.0-or-later
package com.rekorder.app.dsp;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Pure-Java zero-dependency studio Creative FX processor:
 *   1. 12-Band Channel Vocoder (internal poly-sawtooth carrier + sibilance bleed)
 *   2. Analog Tape / Tube Saturation (asymmetric soft tanh + DC blocker)
 *   3. Multi-Mode Distortion (Overdrive / Fuzz / Bitcrush + Tone LPF)
 *   4. Stereo Modulation (Chorus / Flanger / 4-Stage Phaser / Tremolo)
 *   5. Stereo & Ping-Pong Delay (analog damped feedback loop)
 *   6. Freeverb Stereo Algorithmic Reverb (8 parallel combs + 4 series all-pass diffusers)
 *
 * All heavy delay/filter buffers are lazily allocated only when their module is enabled.
 */
final class CreativeFxProcessor {

    private final int sampleRate;
    private final int channels;
    private DspConfig.CreativeFx fx = DspConfig.CreativeFx.bypass();

    // 1. Saturation DC blocker state
    private final double[] satDcPrevIn = new double[2];
    private final double[] satDcPrevOut = new double[2];

    // 2. Distortion state (Tone 1-pole LPF + Bitcrush sample-and-hold)
    private final double[] distLpf = new double[2];
    private final double[] crushHold = new double[2];
    private int crushCounter = 0;

    // 3. Modulation state (Chorus/Flanger delay line + 4-stage Phaser allpass + LFO)
    private float[] modBufL, modBufR;
    private int modBufLen = 0;
    private int modWritePos = 0;
    private double modLfoPhase = 0.0;
    private final double[] modFb = new double[2];
    private final double[][] phaserZ = new double[2][4];
    private final double[] phaserFb = new double[2];

    // 4. 12-Band Channel Vocoder state
    private static final int VOC_BANDS = 12;
    private static final double[] VOC_FREQS = {
            150.0, 210.0, 295.0, 415.0, 580.0, 815.0,
            1145.0, 1605.0, 2255.0, 3165.0, 4445.0, 6240.0
    };
    private DspChain.Biquad[] vocModFilters;
    private DspChain.Biquad[] vocCarFilters;
    private DspChain.Biquad vocSibHpf;
    private double[] vocEnv;
    private double vocAttCoeff;
    private double vocRelCoeff;
    private double vocPhase1 = 0.0, vocPhase2 = 0.0, vocPhase3 = 0.0;

    // 5. Stereo / Ping-Pong Delay state
    private float[] delayBufL, delayBufR;
    private int delayBufLen = 0;
    private int delayWritePos = 0;
    private double delayDampL = 0.0, delayDampR = 0.0;
    private double delaySmoothSamples = 0.0;

    // 6. Freeverb Stereo Algorithmic Reverb (8 combs + 4 allpasses per channel)
    private static final int[] COMB_TUNING_44K = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
    private static final int[] AP_TUNING_44K = {556, 441, 341, 225};
    private static final int STEREO_SPREAD = 23;
    private float[][] revCombBufL, revCombBufR;
    private int[] revCombIdxL, revCombIdxR;
    private double[] revCombStoreL, revCombStoreR;
    private float[][] revApBufL, revApBufR;
    private int[] revApIdxL, revApIdxR;
    private boolean revInit = false;

    CreativeFxProcessor(int sampleRate, int channels, DspConfig.CreativeFx fx) {
        this.sampleRate = Math.max(8000, sampleRate);
        this.channels = (channels == 2) ? 2 : 1;
        this.vocAttCoeff = Math.exp(-1.0 / (0.004 * this.sampleRate));
        this.vocRelCoeff = Math.exp(-1.0 / (0.028 * this.sampleRate));
        reconfigure(fx);
    }

    void reconfigure(DspConfig.CreativeFx cfg) {
        DspConfig.CreativeFx next = (cfg != null) ? cfg : DspConfig.CreativeFx.bypass();
        DspConfig.CreativeFx prev = this.fx;

        if (next.vocEnabled) {
            ensureVocoder();
            if (!prev.vocEnabled) {
                for (int i = 0; i < VOC_BANDS; i++) {
                    vocModFilters[i].reset();
                    vocCarFilters[i].reset();
                }
                vocSibHpf.reset();
                Arrays.fill(vocEnv, 0.0);
            }
        }
        if (next.modEnabled && (next.modMode == DspConfig.MOD_CHORUS || next.modMode == DspConfig.MOD_FLANGER)) {
            ensureModBuffer();
            if (!prev.modEnabled || prev.modMode != next.modMode) {
                if (modBufL != null) Arrays.fill(modBufL, 0f);
                if (modBufR != null) Arrays.fill(modBufR, 0f);
                Arrays.fill(modFb, 0.0);
            }
        }
        if (next.delayEnabled) {
            ensureDelayBuffer();
            if (!prev.delayEnabled) {
                if (delayBufL != null) Arrays.fill(delayBufL, 0f);
                if (delayBufR != null) Arrays.fill(delayBufR, 0f);
                delayDampL = delayDampR = 0.0;
                delaySmoothSamples = 0.0;
            }
        }
        if (next.reverbEnabled) {
            ensureReverb();
            if (!prev.reverbEnabled) {
                clearReverbBuffers();
            }
        }
        this.fx = next;
    }

    private void clearReverbBuffers() {
        if (!revInit) return;
        for (int i = 0; i < 8; i++) {
            Arrays.fill(revCombBufL[i], 0f);
            revCombIdxL[i] = 0;
            revCombStoreL[i] = 0.0;
            if (revCombBufR != null) {
                Arrays.fill(revCombBufR[i], 0f);
                revCombIdxR[i] = 0;
                revCombStoreR[i] = 0.0;
            }
        }
        for (int i = 0; i < 4; i++) {
            Arrays.fill(revApBufL[i], 0f);
            revApIdxL[i] = 0;
            if (revApBufR != null) {
                Arrays.fill(revApBufR[i], 0f);
                revApIdxR[i] = 0;
            }
        }
    }

    void resetState() {
        Arrays.fill(satDcPrevIn, 0.0);
        Arrays.fill(satDcPrevOut, 0.0);
        Arrays.fill(distLpf, 0.0);
        Arrays.fill(crushHold, 0.0);
        crushCounter = 0;

        modLfoPhase = 0.0;
        Arrays.fill(modFb, 0.0);
        Arrays.fill(phaserFb, 0.0);
        for (int c = 0; c < 2; c++) Arrays.fill(phaserZ[c], 0.0);
        if (modBufL != null) Arrays.fill(modBufL, 0f);
        if (modBufR != null) Arrays.fill(modBufR, 0f);
        modWritePos = 0;

        if (vocModFilters != null) {
            for (int i = 0; i < VOC_BANDS; i++) {
                vocModFilters[i].reset();
                vocCarFilters[i].reset();
            }
            vocSibHpf.reset();
            Arrays.fill(vocEnv, 0.0);
        }
        vocPhase1 = vocPhase2 = vocPhase3 = 0.0;

        if (delayBufL != null) Arrays.fill(delayBufL, 0f);
        if (delayBufR != null) Arrays.fill(delayBufR, 0f);
        delayWritePos = 0;
        delayDampL = delayDampR = 0.0;
        delaySmoothSamples = 0.0;

        if (revInit) {
            for (int i = 0; i < 8; i++) {
                Arrays.fill(revCombBufL[i], 0f);
                revCombIdxL[i] = 0;
                revCombStoreL[i] = 0.0;
                if (revCombBufR != null) {
                    Arrays.fill(revCombBufR[i], 0f);
                    revCombIdxR[i] = 0;
                    revCombStoreR[i] = 0.0;
                }
            }
            for (int i = 0; i < 4; i++) {
                Arrays.fill(revApBufL[i], 0f);
                revApIdxL[i] = 0;
                if (revApBufR != null) {
                    Arrays.fill(revApBufR[i], 0f);
                    revApIdxR[i] = 0;
                }
            }
        }
    }

    private void ensureVocoder() {
        if (vocModFilters != null) return;
        vocModFilters = new DspChain.Biquad[VOC_BANDS];
        vocCarFilters = new DspChain.Biquad[VOC_BANDS];
        vocEnv = new double[VOC_BANDS];
        for (int i = 0; i < VOC_BANDS; i++) {
            vocModFilters[i] = new DspChain.Biquad();
            vocCarFilters[i] = new DspChain.Biquad();
            vocModFilters[i].setBandPass(sampleRate, VOC_FREQS[i], 4.5);
            vocCarFilters[i].setBandPass(sampleRate, VOC_FREQS[i], 4.5);
        }
        vocSibHpf = new DspChain.Biquad();
        vocSibHpf.setHighPass(sampleRate, 5000.0);
    }

    private void ensureModBuffer() {
        if (modBufL != null) return;
        // 50 ms buffer supports chorus + flanger across all sample rates
        modBufLen = Math.max(256, (int) Math.ceil(sampleRate * 0.055));
        modBufL = new float[modBufLen];
        if (channels == 2) modBufR = new float[modBufLen];
    }

    private void ensureDelayBuffer() {
        if (delayBufL != null) return;
        // Up to 1.05s circular delay line
        delayBufLen = Math.max(1024, (int) Math.ceil(sampleRate * 1.05));
        delayBufL = new float[delayBufLen];
        if (channels == 2) delayBufR = new float[delayBufLen];
    }

    private void ensureReverb() {
        if (revInit) return;
        double scale = sampleRate / 44100.0;
        revCombBufL = new float[8][];
        revCombIdxL = new int[8];
        revCombStoreL = new double[8];
        if (channels == 2) {
            revCombBufR = new float[8][];
            revCombIdxR = new int[8];
            revCombStoreR = new double[8];
        }
        for (int i = 0; i < 8; i++) {
            int lenL = Math.max(16, (int) Math.round(COMB_TUNING_44K[i] * scale));
            revCombBufL[i] = new float[lenL];
            if (channels == 2) {
                int lenR = Math.max(16, (int) Math.round((COMB_TUNING_44K[i] + STEREO_SPREAD) * scale));
                revCombBufR[i] = new float[lenR];
            }
        }
        revApBufL = new float[4][];
        revApIdxL = new int[4];
        if (channels == 2) {
            revApBufR = new float[4][];
            revApIdxR = new int[4];
        }
        for (int i = 0; i < 4; i++) {
            int lenL = Math.max(8, (int) Math.round(AP_TUNING_44K[i] * scale));
            revApBufL[i] = new float[lenL];
            if (channels == 2) {
                int lenR = Math.max(8, (int) Math.round((AP_TUNING_44K[i] + STEREO_SPREAD) * scale));
                revApBufR[i] = new float[lenR];
            }
        }
        revInit = true;
    }

    void processInPlace(ByteBuffer floatBuf, int numFrames) {
        DspConfig.CreativeFx c = this.fx;
        if (!c.hasAnyEnabled() || numFrames <= 0) return;

        floatBuf.order(ByteOrder.LITTLE_ENDIAN);
        boolean st = (channels == 2);

        // Precompute per-block constants (zero allocations)
        double satDriveGain = 1.0 + 7.5 * c.satDrive;
        double satBias = 0.14 * c.satDrive;
        double satBiasOffset = Math.tanh(satBias);
        double satNorm = 1.0 / Math.max(0.35, Math.tanh(satDriveGain));
        double satDcCoeff = Math.exp(-2.0 * Math.PI * 15.0 / sampleRate);

        double distGain = 1.0 + 24.0 * c.distDrive * c.distDrive;
        double distToneHz = 1200.0 + c.distTone * 14800.0;
        double distToneAlpha = 1.0 - Math.exp(-2.0 * Math.PI * Math.min(distToneHz, sampleRate * 0.44) / sampleRate);
        int crushStep = Math.max(1, 1 + Math.round(c.distDrive * 20f));
        double crushLevels = Math.pow(2.0, 14.0 - c.distDrive * 10.5); // 14-bit down to 3.5-bit

        double modPhaseInc = 2.0 * Math.PI * c.modRateHz / sampleRate;

        double vocInc1 = c.vocPitchHz / sampleRate;
        double vocInc2 = (c.vocPitchHz * 1.498307) / sampleRate; // musical fifth
        double vocInc3 = (c.vocPitchHz * 2.0) / sampleRate;      // octave

        double targetDelaySamp = Math.min(delayBufLen - 4.0, Math.max(1.0, (c.delayTimeMs * 0.001) * sampleRate));
        if (delaySmoothSamples <= 0.0) delaySmoothSamples = targetDelaySamp;
        double delayLpfAlpha = 1.0 - Math.exp(-2.0 * Math.PI * Math.min(4800.0, sampleRate * 0.42) / sampleRate);

        double revFb = 0.70 + 0.27 * c.reverbRoom;
        double revDamp1 = 0.15 + 0.70 * c.reverbDamp;
        double revDamp2 = 1.0 - revDamp1;

        for (int f = 0; f < numFrames; f++) {
            int baseOff = f * channels * 4;
            double s0 = floatBuf.getFloat(baseOff);
            if (!Double.isFinite(s0)) s0 = 0.0;
            double s1 = st ? floatBuf.getFloat(baseOff + 4) : s0;
            if (!Double.isFinite(s1)) s1 = 0.0;

            // 1. 12-Band Channel Vocoder
            if (c.vocEnabled && vocModFilters != null) {
                double modIn = st ? 0.5 * (s0 + s1) : s0;
                vocPhase1 += vocInc1; if (vocPhase1 >= 1.0) vocPhase1 -= 1.0;
                vocPhase2 += vocInc2; if (vocPhase2 >= 1.0) vocPhase2 -= 1.0;
                vocPhase3 += vocInc3; if (vocPhase3 >= 1.0) vocPhase3 -= 1.0;
                // Rich poly-sawtooth carrier chord
                double car = 0.50 * (2.0 * vocPhase1 - 1.0)
                        + 0.30 * (2.0 * vocPhase2 - 1.0)
                        + 0.20 * (2.0 * vocPhase3 - 1.0);

                double wet = 0.0;
                for (int b = 0; b < VOC_BANDS; b++) {
                    double m = vocModFilters[b].process(modIn, 0);
                    double envIn = Math.abs(m);
                    double coeff = (envIn > vocEnv[b]) ? vocAttCoeff : vocRelCoeff;
                    vocEnv[b] = coeff * vocEnv[b] + (1.0 - coeff) * envIn;
                    double cb = vocCarFilters[b].process(car, 0);
                    wet += cb * vocEnv[b];
                }
                // Crisp sibilance passthrough (>5 kHz) for intelligible consonants
                double sib = vocSibHpf.process(modIn, 0);
                double vocOut = softLimit(wet * 4.2 + sib * 0.22);
                s0 = s0 * (1.0 - c.vocMix) + vocOut * c.vocMix;
                if (st) s1 = s1 * (1.0 - c.vocMix) + vocOut * c.vocMix;
            }

            // 2. Analog Tape / Tube Saturation
            if (c.satEnabled) {
                double w0 = (Math.tanh(s0 * satDriveGain + satBias) - satBiasOffset) * satNorm;
                double dc0 = w0 - satDcPrevIn[0] + satDcCoeff * satDcPrevOut[0];
                satDcPrevIn[0] = w0;
                satDcPrevOut[0] = Math.abs(dc0) < 1e-22 ? 0.0 : dc0;
                s0 = s0 * (1.0 - c.satMix) + satDcPrevOut[0] * c.satMix;

                if (st) {
                    double w1 = (Math.tanh(s1 * satDriveGain + satBias) - satBiasOffset) * satNorm;
                    double dc1 = w1 - satDcPrevIn[1] + satDcCoeff * satDcPrevOut[1];
                    satDcPrevIn[1] = w1;
                    satDcPrevOut[1] = Math.abs(dc1) < 1e-22 ? 0.0 : dc1;
                    s1 = s1 * (1.0 - c.satMix) + satDcPrevOut[1] * c.satMix;
                }
            }

            // 3. Multi-Mode Distortion (Overdrive / Fuzz / Bitcrush + Tone LPF)
            if (c.distEnabled) {
                double d0, d1 = 0.0;
                if (c.distMode == DspConfig.DIST_BITCRUSH) {
                    if (crushCounter <= 0) {
                        crushHold[0] = Math.round(s0 * crushLevels) / crushLevels;
                        if (st) crushHold[1] = Math.round(s1 * crushLevels) / crushLevels;
                        crushCounter = crushStep;
                    }
                    crushCounter--;
                    d0 = crushHold[0];
                    d1 = crushHold[1];
                } else if (c.distMode == DspConfig.DIST_FUZZ) {
                    double x0 = s0 * (distGain * 1.4);
                    d0 = Math.max(-0.85, Math.min(0.85, Math.tanh(x0) + 0.35 * Math.abs(Math.tanh(x0 * 0.8)) - 0.12));
                    if (st) {
                        double x1 = s1 * (distGain * 1.4);
                        d1 = Math.max(-0.85, Math.min(0.85, Math.tanh(x1) + 0.35 * Math.abs(Math.tanh(x1 * 0.8)) - 0.12));
                    }
                } else {
                    // Overdrive
                    d0 = (2.0 / Math.PI) * Math.atan(s0 * distGain);
                    if (st) d1 = (2.0 / Math.PI) * Math.atan(s1 * distGain);
                }
                distLpf[0] += distToneAlpha * (d0 - distLpf[0]);
                if (Math.abs(distLpf[0]) < 1e-22) distLpf[0] = 0.0;
                s0 = s0 * (1.0 - c.distMix) + distLpf[0] * c.distMix;
                if (st) {
                    distLpf[1] += distToneAlpha * (d1 - distLpf[1]);
                    if (Math.abs(distLpf[1]) < 1e-22) distLpf[1] = 0.0;
                    s1 = s1 * (1.0 - c.distMix) + distLpf[1] * c.distMix;
                }
            }

            // 4. Stereo Modulation (Chorus / Flanger / Phaser / Tremolo)
            if (c.modEnabled) {
                modLfoPhase += modPhaseInc;
                if (modLfoPhase >= 2.0 * Math.PI) modLfoPhase -= 2.0 * Math.PI;
                double lfoL = Math.sin(modLfoPhase);
                double lfoR = Math.cos(modLfoPhase); // 90 deg stereo quadrature

                if (c.modMode == DspConfig.MOD_TREMOLO) {
                    double g0 = 1.0 - c.modDepth * 0.5 * (1.0 - lfoL);
                    double g1 = 1.0 - c.modDepth * 0.5 * (1.0 - lfoR);
                    s0 = s0 * (1.0 - c.modMix) + (s0 * g0) * c.modMix;
                    if (st) s1 = s1 * (1.0 - c.modMix) + (s1 * g1) * c.modMix;
                } else if (c.modMode == DspConfig.MOD_PHASER) {
                    double fc0 = 260.0 + (0.5 + 0.5 * lfoL) * c.modDepth * 2900.0;
                    double ap0 = processPhaser4(s0 + phaserFb[0] * 0.48, 0, fc0);
                    phaserFb[0] = Math.abs(ap0) < 1e-22 ? 0.0 : ap0;
                    s0 = s0 * (1.0 - c.modMix) + (0.5 * (s0 + ap0)) * c.modMix;
                    if (st) {
                        double fc1 = 260.0 + (0.5 + 0.5 * lfoR) * c.modDepth * 2900.0;
                        double ap1 = processPhaser4(s1 + phaserFb[1] * 0.48, 1, fc1);
                        phaserFb[1] = Math.abs(ap1) < 1e-22 ? 0.0 : ap1;
                        s1 = s1 * (1.0 - c.modMix) + (0.5 * (s1 + ap1)) * c.modMix;
                    }
                } else if (modBufL != null) {
                    boolean flanger = (c.modMode == DspConfig.MOD_FLANGER);
                    double centerMs = flanger ? 3.5 : 18.0;
                    double swingMs = (flanger ? 2.6 : 7.0) * c.modDepth;
                    double fbAmt = flanger ? 0.52 : 0.12;

                    double dSamp0 = Math.max(1.0, Math.min(modBufLen - 3.0, (centerMs + lfoL * swingMs) * 0.001 * sampleRate));
                    double wet0 = readLinear(modBufL, modBufLen, modWritePos, dSamp0);
                    double wr0 = s0 + wet0 * fbAmt;
                    modBufL[modWritePos] = (float) (Double.isFinite(wr0) ? softLimit(wr0) : 0.0);
                    s0 = s0 * (1.0 - c.modMix) + wet0 * c.modMix;

                    if (st && modBufR != null) {
                        double dSamp1 = Math.max(1.0, Math.min(modBufLen - 3.0, (centerMs + lfoR * swingMs) * 0.001 * sampleRate));
                        double wet1 = readLinear(modBufR, modBufLen, modWritePos, dSamp1);
                        double wr1 = s1 + wet1 * fbAmt;
                        modBufR[modWritePos] = (float) (Double.isFinite(wr1) ? softLimit(wr1) : 0.0);
                        s1 = s1 * (1.0 - c.modMix) + wet1 * c.modMix;
                    }
                    modWritePos++;
                    if (modWritePos >= modBufLen) modWritePos = 0;
                }
            }

            // 5. Stereo / Ping-Pong Delay with analog feedback damping
            if (c.delayEnabled && delayBufL != null) {
                delaySmoothSamples += 0.002 * (targetDelaySamp - delaySmoothSamples);
                double tapL = readLinear(delayBufL, delayBufLen, delayWritePos, delaySmoothSamples);
                delayDampL += delayLpfAlpha * (tapL - delayDampL);
                if (Math.abs(delayDampL) < 1e-22) delayDampL = 0.0;

                if (st && delayBufR != null) {
                    double tapR = readLinear(delayBufR, delayBufLen, delayWritePos, delaySmoothSamples);
                    delayDampR += delayLpfAlpha * (tapR - delayDampR);
                    if (Math.abs(delayDampR) < 1e-22) delayDampR = 0.0;

                    if (c.delayPingPong) {
                        double inMono = 0.5 * (s0 + s1);
                        delayBufL[delayWritePos] = (float) softLimit(inMono + delayDampR * c.delayFeedback);
                        delayBufR[delayWritePos] = (float) softLimit(delayDampL * c.delayFeedback);
                    } else {
                        delayBufL[delayWritePos] = (float) softLimit(s0 + delayDampL * c.delayFeedback);
                        delayBufR[delayWritePos] = (float) softLimit(s1 + delayDampR * c.delayFeedback);
                    }
                    s0 = s0 * (1.0 - c.delayMix) + tapL * c.delayMix;
                    s1 = s1 * (1.0 - c.delayMix) + tapR * c.delayMix;
                } else {
                    delayBufL[delayWritePos] = (float) softLimit(s0 + delayDampL * c.delayFeedback);
                    s0 = s0 * (1.0 - c.delayMix) + tapL * c.delayMix;
                }
                delayWritePos++;
                if (delayWritePos >= delayBufLen) delayWritePos = 0;
            }

            // 6. Freeverb Stereo Algorithmic Reverb
            if (c.reverbEnabled && revInit) {
                double revIn = (st ? 0.5 * (s0 + s1) : s0) * 0.015;
                double outL = 0.0;
                for (int i = 0; i < 8; i++) {
                    float[] buf = revCombBufL[i];
                    int idx = revCombIdxL[i];
                    double y = buf[idx];
                    double store = y * revDamp2 + revCombStoreL[i] * revDamp1;
                    if (!Double.isFinite(store) || Math.abs(store) < 1e-22) store = 0.0;
                    revCombStoreL[i] = store;
                    buf[idx] = (float) (revIn + store * revFb);
                    idx++; if (idx >= buf.length) idx = 0;
                    revCombIdxL[i] = idx;
                    outL += y;
                }
                for (int i = 0; i < 4; i++) {
                    float[] buf = revApBufL[i];
                    int idx = revApIdxL[i];
                    double bufOut = buf[idx];
                    double y = -outL + bufOut;
                    double wr = outL + bufOut * 0.5;
                    buf[idx] = (float) (Double.isFinite(wr) ? wr : 0.0);
                    idx++; if (idx >= buf.length) idx = 0;
                    revApIdxL[i] = idx;
                    outL = y;
                }
                s0 = s0 * (1.0 - c.reverbMix) + (outL * 2.2) * c.reverbMix;

                if (st && revCombBufR != null) {
                    double outR = 0.0;
                    for (int i = 0; i < 8; i++) {
                        float[] buf = revCombBufR[i];
                        int idx = revCombIdxR[i];
                        double y = buf[idx];
                        double store = y * revDamp2 + revCombStoreR[i] * revDamp1;
                        if (!Double.isFinite(store) || Math.abs(store) < 1e-22) store = 0.0;
                        revCombStoreR[i] = store;
                        buf[idx] = (float) (revIn + store * revFb);
                        idx++; if (idx >= buf.length) idx = 0;
                        revCombIdxR[i] = idx;
                        outR += y;
                    }
                    for (int i = 0; i < 4; i++) {
                        float[] buf = revApBufR[i];
                        int idx = revApIdxR[i];
                        double bufOut = buf[idx];
                        double y = -outR + bufOut;
                        double wr = outR + bufOut * 0.5;
                        buf[idx] = (float) (Double.isFinite(wr) ? wr : 0.0);
                        idx++; if (idx >= buf.length) idx = 0;
                        revApIdxR[i] = idx;
                        outR = y;
                    }
                    s1 = s1 * (1.0 - c.reverbMix) + (outR * 2.2) * c.reverbMix;
                }
            }

            floatBuf.putFloat(baseOff, (float) softLimit(s0));
            if (st) {
                floatBuf.putFloat(baseOff + 4, (float) softLimit(s1));
            }
        }
    }

    private double processPhaser4(double x, int ch, double fc) {
        double clampedFc = Math.min(fc, sampleRate * 0.42);
        double t = Math.tan(Math.PI * clampedFc / sampleRate);
        double a = (t - 1.0) / (t + 1.0);
        double y = x;
        double[] z = phaserZ[ch];
        for (int i = 0; i < 4; i++) {
            double out = a * y + z[i];
            double nz = y - a * out;
            z[i] = (!Double.isFinite(nz) || Math.abs(nz) < 1e-22) ? 0.0 : nz;
            y = Double.isFinite(out) ? out : 0.0;
        }
        return y;
    }

    private static double readLinear(float[] buf, int len, int writePos, double delaySamples) {
        double rPos = writePos - delaySamples;
        while (rPos < 0.0) rPos += len;
        int i0 = (int) rPos;
        if (i0 >= len) i0 %= len;
        int i1 = i0 + 1;
        if (i1 >= len) i1 = 0;
        double frac = rPos - Math.floor(rPos);
        return buf[i0] + frac * (buf[i1] - buf[i0]);
    }

    private static double softLimit(double x) {
        if (!Double.isFinite(x)) return 0.0;
        double ax = Math.abs(x);
        if (ax <= 0.944) return x;
        double excess = (ax - 0.944) / 0.051;
        double limited = 0.944 + 0.051 * Math.tanh(excess);
        return x >= 0.0 ? limited : -limited;
    }
}
