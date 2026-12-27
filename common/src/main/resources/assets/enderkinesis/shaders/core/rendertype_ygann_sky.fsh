#version 150

// Ygann Abyss sky, from the approved sky options page (set 1, 2, 3, 5, 9, 10, 12).
// Mode 0: dome into the half-res target; alpha = 1 - mist cover. Mode 1: overlay over the sea, premultiplied.
// Mode 3: bilinear upscale of the dome plus the stars at full res.

uniform sampler2D Sampler0;
uniform sampler2D Sampler1;
uniform float Mode;
uniform float Time;
uniform float Breath;
uniform vec2 CamXZ;
uniform float EventKind;
uniform float EventPhase;
uniform float EventTime;
uniform vec2 EventOrigin;
uniform vec2 EventAxis;
// Inverse of ProjMat * ModelViewMat * the sky pose: screen to world direction.
uniform mat4 InvViewProj;

in vec2 ndc;

out vec4 fragColor;

const vec3 ZEN = vec3(3.0, 2.0, 7.0) / 255.0;
const vec3 HOR = vec3(20.0, 15.0, 28.0) / 255.0;
const vec3 HORB = vec3(9.0, 7.0, 14.0) / 255.0;
const vec3 END_MEAN = vec3(18.0, 14.0, 24.0) / 255.0;
// Height cues are not picked: the sky reads a fixed 60 blocks over the sea.
const float DEPTH_K = 60.0;

float sq(float x) { return x * x; }
float h12(vec2 p) { vec3 p3 = fract(vec3(p.xyx) * 0.1031); p3 += dot(p3, p3.yzx + 33.33); return fract((p3.x + p3.y) * p3.z); }
float h13(vec3 p3) { p3 = fract(p3 * 0.1031); p3 += dot(p3, p3.zyx + 31.32); return fract((p3.x + p3.y) * p3.z); }
float vn3(vec3 p) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    vec3 u = f * f * (3.0 - 2.0 * f);
    float a = mix(mix(h13(i), h13(i + vec3(1, 0, 0)), u.x), mix(h13(i + vec3(0, 1, 0)), h13(i + vec3(1, 1, 0)), u.x), u.y);
    float b = mix(mix(h13(i + vec3(0, 0, 1)), h13(i + vec3(1, 0, 1)), u.x), mix(h13(i + vec3(0, 1, 1)), h13(i + vec3(1, 1, 1)), u.x), u.y);
    return mix(a, b, u.z);
}
float wrapA(float a) { return atan(sin(a), cos(a)); }
float env4(float a, float b, float c, float d) { return smoothstep(a, b, EventPhase) * (1.0 - smoothstep(c, d, EventPhase)); }

// Third twin of seaEvent (sea shader, YgannSeaEvents.kt): change all three together.
struct Ev { float passK; float passBear; float passW; float lanK; float lanBear; float drumPulse; float drumForm; float drumBear; };
Ev events() {
    Ev e = Ev(0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0);
    if (EventKind == 1.0) {
        vec2 p = EventOrigin + EventAxis * (mix(-1500.0, 1500.0, EventPhase) - 500.0) - CamXZ;
        e.passBear = atan(p.x, p.y);
        e.passW = clamp(atan(650.0, length(p)), 0.25, 1.2);
        e.passK = env4(0.0, 0.15, 0.85, 1.0);
    } else if (EventKind == 5.0) {
        vec2 c = EventOrigin + EventAxis * EventPhase * 60.0 - CamXZ;
        e.lanBear = atan(c.x, c.y);
        e.lanK = env4(0.0, 0.08, 0.85, 1.0);
    } else if (EventKind == 7.0) {
        vec2 src = EventOrigin - EventAxis * 3500.0 - CamXZ;
        float ds = length(src);
        float p = 0.0;
        for (int i = 0; i < 3; i++) {
            float fi = float(i);
            if (EventTime < 9.0 * fi) continue;
            float x = (ds - (2400.0 + (EventTime - 9.0 * fi) * 34.0)) / 260.0;
            p += exp(-x * x) * (1.0 - 0.25 * fi);
        }
        e.drumForm = env4(0.0, 0.12, 0.8, 1.0);
        e.drumPulse = p * e.drumForm;
        e.drumBear = atan(src.x, src.y);
    }
    return e;
}
vec3 lanternCol(float r) { return vec3(0.55 + 0.3 * r, 0.30 + 0.6 * r, 0.90 + 0.1 * r); }

// One bank: distance D, height over the sea hM, thickness th (blocks), drift sp (rad/s).
float mistBank(int i, float az, float el, Ev e, out float under) {
    float D = i == 0 ? 3200.0 : i == 1 ? 2000.0 : 1200.0;
    float hM = i == 0 ? 40.0 : i == 1 ? 80.0 : 150.0;
    float th = i == 0 ? 28.0 : i == 1 ? 30.0 : 35.0;
    float sp = i == 0 ? 0.0004 : i == 1 ? -0.0007 : 0.0011;
    float sag = 0.012 * e.passK * exp(-sq(wrapA(az - e.passBear) / e.passW));
    float y = (el - (atan(hM - DEPTH_K, D) - sag)) / (th / D);
    under = 1.0 - smoothstep(-1.5, 0.5, y);
    if (abs(y) > 3.2) return 0.0;
    // On the azimuth circle, so the noise has no seam.
    float a = az + Time * sp;
    vec3 q = vec3(cos(a) * D / 90.0, sin(a) * D / 90.0, y * 0.45 + float(i) * 13.7);
    float n = 0.55 * vn3(q) + 0.3 * vn3(q * 2.03 + vec3(5.1)) + 0.15 * vn3(q * 4.1 + vec3(1.7));
    float prof = exp(-y * y * 0.55);
    float top = 1.0 - smoothstep(0.0, 2.2, y - (n - 0.5) * 2.6);
    return smoothstep(0.35, 0.85, n * prof + 0.35 * prof) * top;
}

vec4 mist(float az, float el, float bM, float bH, Ev e) {
    vec4 o = vec4(0.0);
    for (int i = 0; i < 3; i++) {
        float under;
        float dn = mistBank(i, az, el, e, under);
        if (dn <= 0.0) continue;
        vec3 mc = (HOR * 1.2 + HORB * 0.4 * bH) * mix(1.0, 0.6, under);
        mc += lanternCol(0.5) * 0.06 * e.lanK * exp(-sq(wrapA(az - e.lanBear) / 0.5)) * under;
        float a = clamp(dn * 0.55 * bM, 0.0, 1.0);
        o = o * (1.0 - a) + vec4(mc * a, a);
    }
    return o;
}

// Each star is about 1 px at any resolution: px is the screen derivative of the projection.
vec3 stars(vec2 p, float px, float el, float shiver) {
    if (el < 0.08) return vec3(0.0);
    vec2 c = floor(p);
    vec3 acc = vec3(0.0);
    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            vec2 cc = c + vec2(float(i), float(j));
            float h = h12(cc);
            if (h > 0.22) continue;
            float h2 = h12(cc + 17.3);
            float h3 = h12(cc + 41.1);
            float wob = 0.16 + 0.35 * shiver;
            vec2 sp = cc + 0.5 + (vec2(h2, h3) - 0.5) * 0.5
                + wob * vec2(sin(Time * (0.021 + 0.02 * h3) + h * 60.0), cos(Time * (0.017 + 0.02 * h2) + h2 * 60.0));
            float b = (0.3 + 0.7 * h12(cc + 5.1)) * (0.8 + 0.2 * sin(Time * (0.7 + 2.0 * h3) + h * 30.0));
            vec3 sc = mix(vec3(0.82, 0.76, 0.95), vec3(0.66, 0.84, 0.80), h2);
            float r;
            if (h < 0.018) {
                // An eye pair that blinks shut together, in the watching-eye magenta.
                vec2 off = vec2(0.09, 0.0);
                r = min(length(p - sp - off), length(p - sp + off)) / px;
                sc = vec3(0.85, 0.32, 0.98);
                b *= step(0.07, fract(Time / (4.0 + 7.0 * h3) + h2)) * 0.9;
            } else {
                r = length(p - sp) / px;
            }
            acc += sc * b * exp(-r * r * 0.8);
        }
    }
    return acc * (58.0 / 255.0) * smoothstep(0.08, 0.4, el);
}

void main() {
    vec4 near = InvViewProj * vec4(ndc, -1.0, 1.0);
    vec4 far = InvViewProj * vec4(ndc, 1.0, 1.0);
    vec3 d = normalize(far.xyz / far.w - near.xyz / near.w);
    float el = asin(clamp(d.y, -1.0, 1.0));
    float az = atan(d.x, d.z);
    vec2 sp = d.xz / (1.0 + d.y) * 20.0;
    float spx = max(max(length(dFdx(sp)), length(dFdy(sp))), 1e-5);
    float hi = smoothstep(40.0, 350.0, DEPTH_K);
    float bH = mix(0.6, 1.4, Breath);
    float bM = mix(0.45, 1.3, Breath);
    float bS = mix(1.5, 0.5, Breath);
    Ev e = events();
    float hw = mix(0.075, 0.03, hi);
    float passAt = e.passK * exp(-sq(wrapA(az - e.passBear) / e.passW));

    if (Mode == 1.0) {
        // The Lantern Rise lights draw in YgannAbyssWrithingSea, as one set from the water into the sky.
        if (el >= 0.0) discard;
        float a = clamp(exp(el / (hw * 0.6)) * 0.75 * (bH * (1.0 - 0.6 * passAt) + 0.8 * e.drumPulse), 0.0, 1.0);
        vec3 hc = HOR + HORB * bH * (1.0 + 1.5 * e.drumPulse)
            + lanternCol(0.5) * 0.03 * e.lanK * exp(-sq(wrapA(az - e.lanBear) / 0.5));
        vec4 o = vec4(hc * a, a);
        vec4 m = mist(az, el, bM, bH, e) * smoothstep(0.0, 0.038, -el);
        fragColor = m + o * (1.0 - m.a);
        return;
    }

    if (Mode == 3.0) {
        vec4 dome = texture(Sampler1, ndc * 0.5 + 0.5);
        // The dome alpha is 1 - mist cover, so stars behind the mist go out.
        vec3 st = stars(sp, spx, el, e.drumPulse) * bS * mix(1.0, 1.4, hi) * (1.0 - 0.85 * passAt) * dome.a;
        fragColor = vec4(dome.rgb + st, 1.0);
        return;
    }

    vec4 m = mist(az, el, bM, bH, e);
    vec3 col = mix(HOR, ZEN * mix(1.0, 0.55, hi), 1.0 - exp(-max(el, 0.0) / mix(0.16, 0.11, hi)));
    // End grain on a zenith projection: no cube edges.
    col += (texture(Sampler0, d.xz / (abs(d.y) + 1.3) * 16.0).rgb * (40.0 / 255.0) - END_MEAN) * 0.14;
    col *= 1.0 - 0.65 * passAt * exp(-max(el, 0.0) / 0.2);
    col += HORB * exp(-abs(el) / hw) * (bH * (1.0 - 0.8 * passAt) + 1.5 * e.drumPulse);
    col += HORB * 0.8 * e.drumForm * exp(-sq(wrapA(az - e.drumBear) / 0.35)) * exp(-max(el, 0.0) / 0.04);
    col += lanternCol(0.5) * 0.012 * e.lanK * exp(-sq(wrapA(az - e.lanBear) / 0.5)) * exp(-max(el, 0.0) / 0.03);
    col = m.rgb + col * (1.0 - m.a);
    fragColor = vec4(col, 1.0 - m.a);
}
