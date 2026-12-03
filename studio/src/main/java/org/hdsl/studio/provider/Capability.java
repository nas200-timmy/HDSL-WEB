package org.hdsl.studio.provider;

/** What a provider can do (docs/studio.md §4.1). */
public enum Capability {
    // image
    T2I, I2I, INPAINT, OUTPAINT, MATTING, ERASE, RELIGHT, UPSCALE,
    // video
    T2V, I2V, FLF2V, V2V,
    // audio
    TTS, MUSIC, SFX, A2V
}
