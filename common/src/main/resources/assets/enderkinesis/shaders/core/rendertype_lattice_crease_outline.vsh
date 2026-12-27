#version 150

in vec3 Position;

// The hull mask bounds in NDC: min x, min y, max x, max y.
uniform vec4 Bounds;

void main() {
    gl_Position = vec4(mix(Bounds.xy, Bounds.zw, Position.xy), 0.0, 1.0);
}
