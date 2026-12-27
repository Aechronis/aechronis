// Worn sleeves overlap the chestplate by 2 model pixels per side, with their front and back on the
// same plane, so opaque sleeves and chest fight over that strip whenever an arm moves. This moves
// the inner edge of each sleeve slightly deeper (depth only, never on screen) so the chest wins there.
// Only our 128x64 armor is affected; vanilla armor is 64x32.

// 0.9 model pixels in blocks. At 1.0 or more the player's skin shows through the sleeve.
const float AECHRONIS_SLEEVE_DEPTH = 0.9 * 0.9375 / 16.0;

vec4 aechronis_sleeve_depth(vec4 clip, vec3 viewPosition, mat4 projection, vec2 uv, ivec2 atlas) {
    // Inventory previews are orthographic: no camera ray to move along.
    if (atlas != ivec2(128, 64) || projection[3][3] != 0.0) return clip;

    // Sleeve UVs cover x 40-56, y 16-32 on the 64x32 layout; the inner edges are x 48 and x 52.
    vec2 texel = uv * vec2(64.0, 32.0);
    bool inner = texel.y > 15.9 && (abs(texel.x - 48.0) < 0.1 || abs(texel.x - 52.0) < 0.1);
    if (!inner) return clip;

    vec4 deeper = projection * vec4(viewPosition * (1.0 + AECHRONIS_SLEEVE_DEPTH / length(viewPosition)), 1.0);
    clip.z = deeper.z / deeper.w * clip.w;
    return clip;
}
