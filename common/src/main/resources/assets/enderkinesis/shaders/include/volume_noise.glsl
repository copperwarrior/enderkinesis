// Value noise from the ValueNoise3D lattice, which VolumeProxy binds at ValueNoise3D.UNIT: the NoiseTex JSON uniform.
uniform sampler3D NoiseTex;

const float VM_NOISE_PERIOD = 32.0;

// One lattice unit a texel, repeat wrap. The smoothstepped fraction steers one linear fetch, so the blend is the exact
// smoothstep curve.
float vmNoise(vec3 p) {
    vec3 i = mod(floor(p), VM_NOISE_PERIOD), f = fract(p);
    return texture(NoiseTex, (i + f * f * (3.0 - 2.0 * f) + 0.5) * (1.0 / VM_NOISE_PERIOD)).r;
}

// Baked octave sums (BakedFbm3D in VolumeFbm), one fetch each.
uniform sampler3D FbmWisps;
uniform sampler3D FbmGusts;
uniform sampler3D FbmSun;

// 0.5 n(p) + 0.3 n(2.1 p + 3.7) + 0.2 n(4.3 p + 7.1), tile 10.
float vmFbmWisps(vec3 p) {
    return texture(FbmWisps, p * 0.1).r;
}

// 0.65 n(p) + 0.35 n(2.3 p + 7.1), tile 10.
float vmFbmGusts(vec3 p) {
    return texture(FbmGusts, p * 0.1).r;
}

// Black sun octaves 1-2: 0.5 n(p) + 0.25 n(2 p + VM_SUN_STEP), tile 16. Octave k + 1 of the chain is at 2^k p + (2^k - 1) step.
const vec3 VM_SUN_STEP = vec3(1.7, 9.2, 3.1);

float vmFbmSunLow(vec3 p) {
    return 0.75 * texture(FbmSun, p * (1.0 / 16.0)).r;
}
