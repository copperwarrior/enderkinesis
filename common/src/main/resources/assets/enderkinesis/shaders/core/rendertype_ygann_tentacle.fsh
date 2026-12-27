#version 150

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;

in vec4 vertexColor;
in vec2 texCoord0;
in vec2 waterHaze;

out vec4 fragColor;

// The one horizon haze (YgannSkyDome.haze).
uniform vec3 Haze;
// 1 for the additive glow pass: a mix toward the haze there would add light, so the glow fades out.
uniform float Glow;
// Far tentacles send a height far over this, so only near ones get the collar.
const float COLLAR_REACH = 50.0;

void main() {
    vec4 color = texture(Sampler0, texCoord0) * vertexColor;
    // Not the vanilla 0.1 cut: the water line fades the alpha to 3 %, and that must not pop.
    if (color.a < 0.004) {
        discard;
    }
    float above = waterHaze.x;
    if (above < COLLAR_REACH) {
        float band = 1.0 - smoothstep(0.0, 1.6, abs(above - 0.8));
        color.rgb = color.rgb * (1.0 + 1.4 * band) + band * vec3(0.006, 0.03, 0.026);
    }
    if (Glow > 0.5) color.rgb *= 1.0 - waterHaze.y;
    else color.rgb = mix(color.rgb, Haze, waterHaze.y);
    fragColor = color * ColorModulator;
}
