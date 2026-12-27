#version 150

uniform sampler2D DepthSampler;
uniform float Flash;
uniform vec3 FlashColor;
// Share of the flash on terrain; the sky (cleared depth) takes it all.
uniform float GroundShare;

in vec2 texCoord;
out vec4 fragColor;

void main() {
    float sky = texture(DepthSampler, texCoord).r >= 1.0 ? 1.0 : 0.0;
    float light = mix(GroundShare, 0.6 + 0.4 * texCoord.y, sky);
    fragColor = vec4(FlashColor, Flash * light);
}
