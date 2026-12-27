#version 150

uniform sampler2D BlurSampler;
// (0, 0) on the composite pass, which only samples the blurred layer.
uniform vec2 Direction;
// Source texels at the outer tap.
uniform float Radius;
// Composite alpha; the blur passes write alpha 1.
uniform float Strength;
// Edge darkening of the composite, in time with the throb.
uniform float Darken;

in vec2 texCoord;
out vec4 fragColor;

const int TAPS = 4;
// exp(-k * k / 8): a Gaussian with sigma = 2 taps.
const float WEIGHTS[5] = float[](1.0, 0.8825, 0.6065, 0.3247, 0.1353);

void main() {
    if (Direction == vec2(0.0)) {
        float edge = smoothstep(0.35, 0.75, length(texCoord - 0.5));
        float alpha = max(Strength, Darken * edge);
        vec3 colour = texture(BlurSampler, texCoord).rgb * (1.0 - Darken * edge / max(alpha, 1e-4));
        fragColor = vec4(max(colour, 0.0), alpha);
        return;
    }
    vec2 tapStep = Direction * (Radius / float(TAPS)) / vec2(textureSize(BlurSampler, 0));
    vec3 sum = texture(BlurSampler, texCoord).rgb * WEIGHTS[0];
    float weightSum = WEIGHTS[0];
    for (int k = 1; k <= TAPS; k++) {
        vec2 offset = tapStep * float(k);
        sum += (texture(BlurSampler, texCoord + offset).rgb + texture(BlurSampler, texCoord - offset).rgb) * WEIGHTS[k];
        weightSum += 2.0 * WEIGHTS[k];
    }
    fragColor = vec4(sum / weightSum, 1.0);
}
