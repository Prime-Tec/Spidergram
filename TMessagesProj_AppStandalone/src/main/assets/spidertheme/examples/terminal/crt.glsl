// Старый зелёный экран: сетка точек, бегущая полоса, вспышка от нового сообщения.

float hash(vec2 p) {
    p = fract(p * vec2(123.34, 456.21));
    p += dot(p, p + 45.32);
    return fract(p.x * p.y);
}

void mainImage(out vec4 fragColor, in vec2 fragCoord) {
    vec2 uv = fragCoord / iResolution.xy;

    // экран чуть выпуклый
    vec2 c = uv * 2.0 - 1.0;
    c *= 1.0 + 0.04 * dot(c, c);

    // столбцы знаков падают с разной скоростью; при прокрутке чата фон отстаёт от сообщений
    vec2 grid = vec2(fragCoord.x, fragCoord.y + iScroll * 0.15) / (iResolution.x / 42.0);
    float column = floor(grid.x);
    float speed = 1.0 + 3.0 * hash(vec2(column, 1.0));
    float row = floor(grid.y + iTime * speed);
    float lit = step(0.62, hash(vec2(column, row)));
    vec2 cell = fract(vec2(grid.x, grid.y + iTime * speed));
    float dot_ = smoothstep(0.42, 0.20, length(cell - 0.5));
    float fade = pow(0.5 + 0.5 * sin(row * 0.35 + column * 1.7), 3.0);
    float glyph = lit * dot_ * fade * 0.22;

    float band = exp(-pow((fract(uv.y + iTime * 0.07) - 0.5) * 9.0, 2.0)) * 0.10;
    float lines = 0.86 + 0.14 * sin(fragCoord.y * 3.14159);
    float vignette = smoothstep(1.75, 0.35, length(c));

    // iMessage.x: сколько секунд назад пришло сообщение, iMessage.y: ушло
    float flash = exp(-iMessage.x * 3.0) * 0.20 + exp(-iMessage.y * 4.0) * 0.12;

    vec3 base = vec3(0.012, 0.050, 0.028);
    vec3 phosphor = vec3(0.20, 1.00, 0.53);
    vec3 color = base + phosphor * (glyph + band + flash);
    fragColor = vec4(color * lines * vignette, 1.0);
}
