#version 150

// Ygann Abyss writhing sea. The hash, value noise, far swell, swell region and flow angle are twins of
// YgannSeaField.kt; change both together.

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;
// 1 = camera-relative backdrop (shade from the far swell here), 0 = world grid (shade from the vertex).
uniform float Layer;
uniform vec2 CamXZ;
uniform float Depth;
uniform float FlowWander;
uniform vec2 SwellDrift;
// Rare event (YgannSeaEvents.kt): 0 none, 1 Passing, 7 Deep Drum. Lantern Rise lights draw in YgannAbyssWrithingSea.
uniform float EventKind;
uniform float EventPhase;
uniform float EventTime;
uniform vec2 EventOrigin;
uniform vec2 EventAxis;
// The one horizon haze (YgannSkyDome.haze).
uniform vec3 Haze;
// Ring stamps (RippleSlots): x, z, birth (s, relative to RippleNow), packed strength + motion; w 0 = free slot.
uniform vec4 Ripple0;
uniform vec4 Ripple1;
uniform vec4 Ripple2;
uniform vec4 Ripple3;
uniform vec4 Ripple4;
uniform vec4 Ripple5;
uniform vec4 Ripple6;
uniform vec4 Ripple7;
uniform vec4 Ripple8;
uniform vec4 Ripple9;
uniform vec4 Ripple10;
uniform vec4 Ripple11;
uniform vec4 Ripple12;
uniform vec4 Ripple13;
uniform vec4 Ripple14;
uniform vec4 Ripple15;
uniform float RippleCount;
uniform float RippleNow;
// Push bases (PushSlots): x, z, vx, vz; each PushRadius component packs floor(8 R) + 0.999 fade.
uniform vec4 Push0;
uniform vec4 Push1;
uniform vec4 Push2;
uniform vec4 Push3;
uniform vec4 Push4;
uniform vec4 Push5;
uniform vec4 Push6;
uniform vec4 Push7;
uniform vec4 Push8;
uniform vec4 Push9;
uniform vec4 Push10;
uniform vec4 Push11;
uniform vec4 Push12;
uniform vec4 Push13;
uniform vec4 Push14;
uniform vec4 Push15;
uniform vec4 PushRadius0;
uniform vec4 PushRadius1;
uniform vec4 PushRadius2;
uniform vec4 PushRadius3;
uniform float PushCount;

// Tendril Rise: x, z, base half-width, rise foam of each body; TendrilFx = rings, bubbles, darkening, foam gain.
uniform vec4 Tendril0;
uniform vec4 Tendril1;
uniform vec4 Tendril2;
uniform vec4 TendrilFx;
// Lantern Rise light pools (YgannTearDraw.setPoolUniforms): x, z, radius + rise fraction, strength.
uniform vec4 Tear0;
uniform vec4 Tear1;
uniform vec4 Tear2;
uniform vec4 Tear3;
uniform vec4 Tear4;
uniform vec4 Tear5;
uniform vec4 Tear6;
uniform vec4 Tear7;
uniform vec4 Tear8;
uniform vec4 Tear9;
uniform vec4 Tear10;
uniform vec4 Tear11;
uniform vec4 Tear12;
uniform vec4 Tear13;
uniform vec4 Tear14;
uniform vec4 Tear15;
uniform float TearCount;
uniform float TearTime;

in vec4 vertexColor;
in vec2 texCoord0;

out vec4 fragColor;

const float TEX_SCALE = 12.0;
// Mean colour of writhing_mass_sea.png; the far tile fades toward it in place of mipmaps.
const vec3 TEX_MEAN = vec3(0.0, 0.0399, 0.0243);
// The tile's crests run at 138 deg in uv space, so its waves travel at 48 deg.
const float TILE_TRAVEL = 0.83775804;
const vec2 CREST = vec2(-0.743, 0.669);
const vec2 CREST_NORMAL = vec2(0.669, 0.743);

float seaHash01(int x, int z, int seed) {
    uint h = uint(x) * 374761393u + uint(z) * 668265263u + uint(seed) * 1013904223u;
    // Kotlin shr is arithmetic, so shift as int.
    h = (h ^ uint(int(h) >> 13)) * 1274126177u;
    h ^= uint(int(h) >> 16);
    return float(h & 0x7fffffffu) / 2147483647.0;
}

float valueNoise(vec2 p, int seed) {
    vec2 i = floor(p);
    vec2 f = p - i;
    vec2 u = f * f * (3.0 - 2.0 * f);
    int x = int(i.x);
    int z = int(i.y);
    float a = mix(seaHash01(x, z, seed), seaHash01(x + 1, z, seed), u.x);
    float b = mix(seaHash01(x, z + 1, seed), seaHash01(x + 1, z + 1, seed), u.x);
    return mix(a, b, u.y);
}

float swellRegion(vec2 w) {
    return smoothstep(0.3, 0.7, valueNoise(w / 1700.0 + SwellDrift, 11));
}

float farSwell(vec2 w) {
    vec2 p = w / 400.0;
    float sum = 0.5 * (valueNoise(p, 70) - 0.5);
    p = vec2(0.8 * p.x + 0.6 * p.y, -0.6 * p.x + 0.8 * p.y) * 2.0;
    sum += 0.29 * (valueNoise(p, 71) - 0.5);
    return sum * 21.0 * mix(0.4, 1.5, swellRegion(w));
}

float flowAngle(vec2 w) {
    return FlowWander + 5.0 * (valueNoise(w / 2600.0, 17) - 0.5);
}

// Turn toward the local current, then one of 4 states that each send the crest line to itself.
// p is in texture space; toTex maps world to texture (the base scale, or a crest stretch for a macro layer).
// The turn pivots on the hex centre in world space, so a slow change of current does not slide far tiles.
// Twin of seaTileTransform in YgannSeaField.kt.
vec2 tileCoord(vec2 p, vec2 cell, mat2 toTex, mat2 toWorld, int seed) {
    float cy = cell.y / 0.92376;
    vec2 centre = vec2(cell.x / 0.8 + 0.57735027 * cy, cy);
    float a = TILE_TRAVEL - flowAngle(toWorld * centre);
    float c = cos(a);
    float s = sin(a);
    vec2 d = toWorld * (p - centre);
    vec2 t = toTex * vec2(c * d.x - s * d.y, s * d.x + c * d.y);
    int cx = int(cell.x);
    int cz = int(cell.y);
    float state = floor(seaHash01(cx, cz, seed + 4) * 4.0);
    if (state == 1.0) t = vec2(-t.y, -t.x);
    else if (state == 2.0) t = vec2(t.y, t.x);
    else if (state == 3.0) t = -t;
    return t + floor(vec2(seaHash01(cx, cz, seed), seaHash01(cx, cz, seed + 1)) * 16.0) / 16.0 * 7.0;
}

// Hex tiling: blend 3 taps, one per hex corner of the skewed lattice. Hex cells are sized in texture space.
vec4 hexSample(vec2 uv, mat2 toTex, mat2 toWorld, int seed) {
    vec2 s = vec2(uv.x - 0.57735027 * uv.y, 1.15470054 * uv.y) * 0.8;
    vec2 b = floor(s);
    vec2 f = s - b;
    float z = 1.0 - f.x - f.y;
    vec3 w;
    vec2 v0;
    vec2 v1;
    vec2 v2;
    if (z > 0.0) {
        w = vec3(z, f.y, f.x);
        v0 = b; v1 = b + vec2(0.0, 1.0); v2 = b + vec2(1.0, 0.0);
    } else {
        w = vec3(-z, 1.0 - f.y, 1.0 - f.x);
        v0 = b + 1.0; v1 = b + vec2(1.0, 0.0); v2 = b + vec2(0.0, 1.0);
    }
    w = w * w * w;
    w /= w.x + w.y + w.z;
    return w.x * texture(Sampler0, tileCoord(uv, v0, toTex, toWorld, seed))
         + w.y * texture(Sampler0, tileCoord(uv, v1, toTex, toWorld, seed))
         + w.z * texture(Sampler0, tileCoord(uv, v2, toTex, toWorld, seed));
}

// Scale only in the crest/normal basis, so the stains stretch along the crests and do not turn them.
mat2 alongCrest(float acrossLen, float alongLen) {
    return outerProduct(CREST_NORMAL, CREST_NORMAL) / acrossLen + outerProduct(CREST, CREST) / alongLen;
}

// Each macro layer is hex tiled like the base, with its own seeds so its hexes do not line up with the base.
float macroLayer(vec2 w, float acrossLen, float alongLen, int seed) {
    mat2 toTex = alongCrest(acrossLen, alongLen);
    return hexSample(toTex * w, toTex, inverse(toTex), seed).g / 0.0399;
}

struct SeaEvent {
    vec2 warp;
    float hMul;
    float hAdd;
    float dark;
    float macroK;
};

float eventEnvelope(float a, float b, float c, float d) {
    return smoothstep(a, b, EventPhase) * (1.0 - smoothstep(c, d, EventPhase));
}

void passing(vec2 q, inout SeaEvent e) {
    float along = dot(q, EventAxis);
    float across = dot(q, vec2(-EventAxis.y, EventAxis.x));
    float s = mix(-1500.0, 1500.0, EventPhase) - along;
    if (s <= -200.0 || s >= 1350.0 || abs(across) >= 420.0) return;
    float sway = 40.0 + 95.0 * clamp(s / 1150.0, 0.0, 1.0);
    float y0 = sway * sin(s * 0.0055 - EventTime * 0.35) * smoothstep(0.0, 250.0, s);
    float taper = smoothstep(-40.0, 160.0, s) * (1.0 - smoothstep(517.5, 1150.0, s));
    float width = (70.0 + 80.0 * taper) * (0.85 + 0.3 * valueNoise(vec2(s, across) / 90.0, 98));
    float d = abs(across - y0);
    float env = eventEnvelope(0.0, 0.15, 0.85, 1.0);
    float mask = (1.0 - smoothstep(0.15 * width, width, d)) * taper * env;
    float push = sign(across - y0) * (1.0 - smoothstep(width, width * 2.6, d)) * taper * env * 38.0;
    e.hMul = 1.0 - 0.65 * mask;
    e.warp = vec2(-EventAxis.y, EventAxis.x) * push;
    e.dark = 0.48 * mask;
    e.macroK = 1.0 - 0.5 * mask;
}

float drum(vec2 w) {
    vec2 sv = w - (EventOrigin - EventAxis * 3500.0);
    float ds = length(sv);
    float add = 0.0;
    for (int i = 0; i < 3; i++) {
        float x = ds - (2400.0 + (EventTime - 9.0 * float(i)) * 34.0);
        if (abs(x) > 600.0) continue;
        float k = x / 170.0;
        add += exp(-k * k) * cos(x / 150.0 * 6.2831853) * (1.0 - 0.25 * float(i));
    }
    if (add == 0.0) return 0.0;
    float broken = 0.45 + 0.9 * valueNoise(vec2(atan(sv.y, sv.x) * 260.0, EventTime * 0.05), 111);
    return 9.0 * add * broken * eventEnvelope(0.0, 0.12, 0.8, 1.0);
}

vec4 tendrilBase(int i) {
    if (i == 0) return Tendril0;
    else if (i == 1) return Tendril1;
    return Tendril2;
}

void tendrilSea(vec2 w, inout SeaEvent e) {
    float light = 0.0;
    float dark = 0.45 * TendrilFx.z;
    for (int i = 0; i < 3; i++) {
        vec4 b = tendrilBase(i);
        float R = b.z;
        if (R <= 0.0) continue;
        vec2 d = w - b.xy;
        float r = length(d);
        if (r > 8.0 * R) continue;
        vec2 n = d / max(r, 1e-3);
        if (TendrilFx.x > 0.0) {
            float jn = valueNoise(n * 3.0 + float(i) * 9.0, 161);
            float ph = r / (0.6 * R) - EventTime * 0.5 + 0.35 * jn + float(i) * 1.7;
            float env = smoothstep(0.2 * R, 0.9 * R, r) * exp(-r / (2.4 * R));
            float c = cos(6.2831853 * ph) * env * TendrilFx.x;
            e.warp += n * c * 5.0;
            light += 0.45 * c;
            dark += 0.35 * TendrilFx.x * exp(-r * r / (R * R));
        }
        if (TendrilFx.y > 0.0 && r < 1.8 * R) {
            vec2 q = w / 6.0;
            vec2 cell = floor(q);
            int cx = int(cell.x);
            int cz = int(cell.y);
            float tt = EventTime * 1.3 + seaHash01(cx, cz, 171) * 9.0;
            float k = floor(tt);
            float age = tt - k;
            float on = step(0.55, seaHash01(cx + int(k) * 31, cz, 172));
            vec2 c0 = vec2(seaHash01(cx, cz + int(k) * 17, 173), seaHash01(cx + 7, cz + int(k) * 17, 174)) * 0.6 + 0.2;
            float rad = 0.12 + 0.3 * age;
            float pop = (1.0 - smoothstep(0.0, 0.08, abs(length(q - cell - c0) - rad))) * (1.0 - age);
            light += 1.4 * pop * on * TendrilFx.y * (1.0 - smoothstep(0.9 * R, 1.8 * R, r));
        }
        if (b.w > 0.0) {
            float x = (r - 1.1 * R) / (0.4 * R);
            float foam = exp(-x * x) * b.w * TendrilFx.w;
            float ch = valueNoise(w / 3.0 + EventTime * vec2(0.7, -0.5), 175);
            light += foam * (0.5 + 0.9 * ch);
            e.warp += n * foam * 4.0;
        }
    }
    e.dark = clamp(e.dark + dark - light, -1.5, 0.9);
}

// Twins: seaEventSample (YgannSeaEvents.kt) and events() in rendertype_ygann_sky.fsh; change all three together.
SeaEvent seaEvent(vec2 w) {
    SeaEvent e = SeaEvent(vec2(0.0), 1.0, 0.0, 0.0, 1.0);
    if (EventKind == 1.0) passing(w - EventOrigin, e);
    else if (EventKind == 7.0) e.hAdd = drum(w);
    else if (EventKind == 9.0) tendrilSea(w, e);
    return e;
}

vec4 ripple(int i) {
    if (i == 0) return Ripple0;
    else if (i == 1) return Ripple1;
    else if (i == 2) return Ripple2;
    else if (i == 3) return Ripple3;
    else if (i == 4) return Ripple4;
    else if (i == 5) return Ripple5;
    else if (i == 6) return Ripple6;
    else if (i == 7) return Ripple7;
    else if (i == 8) return Ripple8;
    else if (i == 9) return Ripple9;
    else if (i == 10) return Ripple10;
    else if (i == 11) return Ripple11;
    else if (i == 12) return Ripple12;
    else if (i == 13) return Ripple13;
    else if (i == 14) return Ripple14;
    return Ripple15;
}

vec4 push(int i) {
    if (i == 0) return Push0;
    else if (i == 1) return Push1;
    else if (i == 2) return Push2;
    else if (i == 3) return Push3;
    else if (i == 4) return Push4;
    else if (i == 5) return Push5;
    else if (i == 6) return Push6;
    else if (i == 7) return Push7;
    else if (i == 8) return Push8;
    else if (i == 9) return Push9;
    else if (i == 10) return Push10;
    else if (i == 11) return Push11;
    else if (i == 12) return Push12;
    else if (i == 13) return Push13;
    else if (i == 14) return Push14;
    return Push15;
}

float pushShape(int i) {
    vec4 v = i < 4 ? PushRadius0 : i < 8 ? PushRadius1 : i < 12 ? PushRadius2 : PushRadius3;
    return v[i & 3];
}

const vec2 KEY_XZ = vec2(0.737, 0.675);
// RippleNow restarts every 64 s (RIPPLE_BASE_STEP); noise moves on circles of period 16 s, so it never jumps.
const float NOISE_TURN = 6.2831853 / 16.0;

vec2 noiseOrbit(float radius, float phase) {
    float a = RippleNow * NOISE_TURN + phase;
    return radius * vec2(cos(a), sin(a));
}

// A short packet per stamp: 2-4 crests, wavelength grows with age, crests run forward through the packet.
// w = strength [0, 4) + 4 * code; code 0 = still source, else 1 + direction (64 steps) + 64 * stretch (16 steps).
void rippleField(vec2 w, vec2 flow, float waveShift, inout float h, inout vec2 g) {
    for (int i = 0; i < 16; i++) {
        if (float(i) >= RippleCount) break;
        vec4 st = ripple(i);
        float age = RippleNow - st.z;
        if (st.w <= 0.0 || age <= 0.0 || age >= 11.0) continue;
        float code = floor(st.w / 4.0);
        float s = st.w - 4.0 * code;
        float front = 2.0 + 3.6 * age;
        float lambda = 3.2 + age;
        vec2 d = w - st.xy - flow * (0.9 * age);
        vec2 v = vec2(1.0, 0.0);
        float squash = 1.0;
        if (code > 0.0) {
            code -= 1.0;
            float ang = mod(code, 64.0) * (6.2831853 / 64.0);
            float e = floor(code / 64.0) / 15.0 * 0.8;
            v = vec2(cos(ang), sin(ang));
            squash = 1.0 / (1.0 + 0.5 * e);
            d -= v * (0.5 * e * front);
            d += v * (dot(d, v) * (squash - 1.0));
        }
        float dist = length(d);
        float x0 = dist - front;
        // Past this window the shifted packet is under 1 % of its peak.
        if (x0 < -4.5 * lambda - 12.0 || x0 > 2.0 * lambda + 12.0) continue;
        vec2 n = d / max(dist, 1e-3);
        vec2 seed = fract(st.xy * vec2(0.1031, 0.0973)) * 64.0;
        float j1 = valueNoise(n * 2.3 + seed, 141);
        float j2 = valueNoise(n * 4.1 + seed.yx, 142);
        float x = x0 - (j1 - 0.5) * (1.4 + 0.2 * front) - waveShift;
        float sigma = x < 0.0 ? 1.15 * lambda : 0.55 * lambda;
        float env = exp(-0.5 * x * x / (sigma * sigma));
        float a = s * (0.45 + 1.1 * j2) * exp(-age / 3.8) * smoothstep(0.0, 0.35, age)
                * (1.0 - smoothstep(8.5, 11.0, age)) * inversesqrt(1.0 + front / 3.0) * smoothstep(0.5, 3.5, dist);
        float ph = 6.2831853 * (x / lambda - 0.6 * age);
        h += a * env * cos(ph);
        float dhdx = a * env * (-x / (sigma * sigma) * cos(ph) - 6.2831853 / lambda * sin(ph));
        // Chain rule through the stretch, back to world axes.
        vec2 gr = n * dhdx;
        g += gr + v * (dot(gr, v) * (squash - 1.0));
    }
}

// True when a live stamp can reach w: the rippleField window, widened by the drift, the stretch shift and 1 / squash.
bool rippleNear(vec2 w) {
    for (int i = 0; i < 16; i++) {
        if (float(i) >= RippleCount) break;
        vec4 st = ripple(i);
        float age = RippleNow - st.z;
        if (st.w <= 0.0 || age <= 0.0 || age >= 11.0) continue;
        float front = 2.0 + 3.6 * age;
        float reach = 1.4 * (front + 2.0 * (3.2 + age) + 12.0) + 0.9 * age + 0.4 * front;
        if (length(w - st.xy) <= reach) return true;
    }
    return false;
}

// Water heaps on the leading side; a short dip and churn on the trailing side. No wake line.
void pushField(vec2 w, inout float h, inout vec2 g) {
    for (int i = 0; i < 16; i++) {
        if (float(i) >= PushCount) break;
        float shape = pushShape(i);
        float R = floor(shape) / 8.0;
        float fade = fract(shape) / 0.999;
        vec4 p = push(i);
        vec2 d = w - p.xy;
        float r = length(d);
        float sp = length(p.zw);
        if (R <= 0.0 || r >= 3.2 * R || sp < 0.05) continue;
        vec2 v = p.zw / sp;
        vec2 n = d / max(r, 1e-3);
        float ca = dot(n, v);
        float sf = clamp(sp / 1.2, 0.0, 1.0) * fade * (1.0 - smoothstep(2.6 * R, 3.2 * R, r));
        float jn = valueNoise(vec2(ca, v.x * n.y - v.y * n.x) * 1.8 + noiseOrbit(2.3, 0.0), 151);
        float wh = 0.5 * R;
        float xh = (r - R * (1.1 + 0.45 * sf * max(ca, 0.0)) - 0.4 * R * (jn - 0.5)) / wh;
        float heap = 1.5 * sf * smoothstep(-0.3, 0.85, ca) * exp(-xh * xh);
        h += heap;
        g += n * (heap * -2.0 * xh / wh);
        float trail = sf * smoothstep(0.2, -0.75, ca);
        float xt = (r - 1.05 * R) / (0.4 * R);
        float dip = 0.6 * trail * exp(-xt * xt);
        h -= dip;
        g += n * (dip * 2.0 * xt / (0.4 * R));
        float xz = (r - 1.6 * R) / (0.9 * R);
        float zone = trail * exp(-xz * xz);
        if (zone > 0.01) {
            vec2 q = w * 0.55;
            float c1 = valueNoise(q + noiseOrbit(2.8, 1.0), 152);
            float c2 = valueNoise(q * 1.9 + noiseOrbit(4.1, 4.0), 153);
            h += 1.5 * zone * ((c1 - 0.5) + 0.6 * (c2 - 0.5));
            g += zone * vec2(c1 - c2, c1 + c2 - 1.0) * 2.4;
        }
    }
}

vec4 tearPool(int i) {
    if (i == 0) return Tear0;
    if (i == 1) return Tear1;
    if (i == 2) return Tear2;
    if (i == 3) return Tear3;
    if (i == 4) return Tear4;
    if (i == 5) return Tear5;
    if (i == 6) return Tear6;
    if (i == 7) return Tear7;
    if (i == 8) return Tear8;
    if (i == 9) return Tear9;
    if (i == 10) return Tear10;
    if (i == 11) return Tear11;
    if (i == 12) return Tear12;
    if (i == 13) return Tear13;
    if (i == 14) return Tear14;
    return Tear15;
}

// Light that low tears throw on the waves; a port of the preview pool (lantern.js style 6).
vec3 tearPools(vec2 w) {
    vec3 o = vec3(0.0);
    for (int i = 0; i < 16; i++) {
        if (float(i) >= TearCount) break;
        vec4 p = tearPool(i);
        float radius = floor(p.z);
        vec2 d = (w - p.xy) / radius;
        float r2 = dot(d, d);
        if (r2 >= 1.0) continue;
        float rise = fract(p.z);
        // Crepusculite pink, the twin of YgannTearDraw.setColour.
        vec3 c = mix(vec3(0.90, 0.555, 0.60), vec3(0.95, 0.69, 0.73), rise);
        float seed = fract(p.x * 0.137 + p.y * 0.311) * 7.3;
        float f = exp(-r2 / 0.25) * (1.0 - r2) * (0.72 + 0.28 * sin(sqrt(r2) * 16.0 - TearTime * 2.4 + seed * 6.0));
        o += p.w * c * f * 0.8;
    }
    return o;
}

struct Disturb {
    vec2 warp;
    float light;
};

// The slope bends the texture lookup, so the sea grain moves with the wave; the shade adds only crest light.
// A grid height would alias: the grid cells are ~9 blocks, about the ring size.
Disturb disturb(vec2 w, float gridShade) {
    float h = 0.0;
    vec2 g = vec2(0.0);
    if (RippleCount > 0.0 && rippleNear(w)) {
        float fa = flowAngle(w);
        float chop = valueNoise(w / 5.0 + noiseOrbit(1.5, 2.0), 143);
        rippleField(w, vec2(cos(fa), sin(fa)), 6.0 * (gridShade - 0.5) + 1.2 * (chop - 0.5), h, g);
    }
    if (PushCount > 0.0) pushField(w, h, g);
    h = clamp(h, -1.5, 1.5);
    g /= max(1.0, length(g) / 1.4);
    return Disturb(-2.6 * g, 1.0 + 0.55 * dot(g, KEY_XZ) + 0.18 * h);
}

vec4 seaTexture(vec2 uv, float r, float macroK) {
    vec4 c = hexSample(uv, mat2(1.0 / TEX_SCALE), mat2(TEX_SCALE), 41);
    c.rgb = mix(c.rgb, TEX_MEAN, smoothstep(140.0, 420.0, r) * 0.85);
    vec2 w = uv * TEX_SCALE;
    float m2 = macroLayer(w, 50.832, 152.496, 141);
    float m3 = macroLayer(w, 133.08, 332.7, 241);
    c.rgb *= mix(1.0, clamp(0.35 + 0.45 * m2 + 0.45 * m3, 0.25, 1.8), macroK);
    return c;
}

void main() {
    vec2 w = texCoord0 * TEX_SCALE;
    float r = length(w - CamXZ);
    SeaEvent e = seaEvent(w);
    Disturb dz = Disturb(vec2(0.0), 1.0);
    if (Layer < 0.5 && (RippleCount > 0.0 || PushCount > 0.0)) dz = disturb(w, vertexColor.r);
    vec4 tex = seaTexture(texCoord0 + (e.warp * 0.5 + dz.warp) / TEX_SCALE, r, e.macroK);
    vec4 colour;
    if (Layer > 0.5) {
        // Per fragment: the backdrop rings are ~80 blocks apart at the grid rim, too coarse for a 200 block swell.
        float fs = (farSwell(w + e.warp) * e.hMul + e.hAdd) * smoothstep(0.3, 4.0, degrees(atan(Depth, r)));
        float shade = clamp(0.5 + 0.62 * fs / 15.0, 0.12, 1.0);
        // The vertex alpha is the horizon feather by depression angle; the rim melts into the sky haze.
        float a = vertexColor.a;
        colour = vec4(mix(shade * tex.rgb, Haze, 1.0 - a), a * tex.a);
    } else {
        colour = tex * vertexColor;
    }
    colour.rgb *= dz.light;
    colour.rgb *= 1.0 - e.dark;
    if (TearCount > 0.0) {
        // Added light, so divide out the layer alpha; the grid covers the backdrop near the eye.
        float cover = Layer > 0.5 ? 1.0 - 0.8 * (1.0 - smoothstep(528.0, 576.0, r)) : 1.0;
        colour.rgb += tearPools(w) * cover / max(colour.a, 0.1);
    }
    if (colour.a < 0.1) {
        discard;
    }
    fragColor = colour * ColorModulator;
}
