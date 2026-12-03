#ifdef GL_ES
precision mediump float;
#endif

#if defined(GL_ES) && defined(GL_FRAGMENT_PRECISION_HIGH)
#define DITHER_P highp
#else
#define DITHER_P
#endif

uniform sampler2D u_texture;       // colors on screen when the album changed
uniform sampler2D u_targetTexture; // new album colors
uniform float u_lerp;              // eased progress, 0..1

varying vec4 v_color;
varying vec2 v_texCoord;

// Interleaved gradient noise, +-0.5 LSB: hides 8-bit steps without visible grain.
float ditherNoise() {
    DITHER_P vec2 p = gl_FragCoord.xy;
    DITHER_P float n = fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
    return (n - 0.5) / 255.0;
}

void main() {
    vec3 from = texture2D(u_texture, v_texCoord).rgb;
    vec3 to = texture2D(u_targetTexture, v_texCoord).rgb;
    vec3 c = mix(from, to, u_lerp);
    gl_FragColor = vec4(c + ditherNoise(), 1.0);
}
