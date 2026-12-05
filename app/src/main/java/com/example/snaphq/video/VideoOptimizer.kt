private val COLOR_FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision highp float;

varying vec2 vTextureCoord;
uniform samplerExternalOES sTexture;
uniform int uColorMode;
uniform int uHdrType;
uniform vec2 uTexelSize;

const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);
const vec3 WARM_HIGHLIGHT = vec3(1.0, 0.96, 0.90);
const vec3 COOL_SHADOW = vec3(0.96, 0.98, 1.02);

const mat3 BT2020_TO_BT709 = mat3(
    1.660491, -0.124550, -0.018151,
   -0.587641,  1.132900, -0.100579,
   -0.072850, -0.008349,  1.118730
);

float lumaOf(vec3 c) {
    return dot(c, LUMA709);
}

float skinMask(vec3 c) {
    float y = lumaOf(c);
    float cb = (c.b - y) / 1.8556;
    float cr = (c.r - y) / 1.5748;
    float mCb = smoothstep(-0.22, -0.14, cb) * (1.0 - smoothstep(-0.02, 0.03, cb));
    float mCr = smoothstep(0.02, 0.06, cr) * (1.0 - smoothstep(0.16, 0.22, cr));
    float mY = smoothstep(0.10, 0.25, y) * (1.0 - smoothstep(0.90, 1.0, y));
    return mCb * mCr * mY;
}

vec3 smartVibrance(vec3 c, float amount) {
    float y = lumaOf(c);
    float mx = max(c.r, max(c.g, c.b));
    float mn = min(c.r, min(c.g, c.b));
    float sat = (mx - mn) / max(mx, 0.0001);
    float muted = 1.0 - sat;
    float protectSkin = 1.0 - 0.85 * skinMask(c);
    float gain = 1.0 + amount * muted * protectSkin;
    return clamp(vec3(y) + (c - vec3(y)) * gain, 0.0, 1.0);
}

vec3 filmicContrast(vec3 c, float contrast, float toe) {
    vec3 x = clamp(c, 0.0, 1.0);
    x = max(x - vec3(toe), vec3(0.0)) / max(1.0 - toe, 0.001);
    vec3 s = x * x * (3.0 - 2.0 * x);
    return clamp(mix(x, s, contrast), 0.0, 1.0);
}

vec3 softShoulder(vec3 c, float k) {
    return c * (1.0 + k) / (1.0 + k * c);
}

vec3 highlightShoulder(vec3 x) {
    const float knee = 0.80;
    const float xMax = 1.35;
    const float rng = xMax - knee;
    const float span = 1.0 - knee;
    const float coef = (rng - span) / (rng * rng);
    vec3 t = clamp(x - vec3(knee), 0.0, rng);
    return min(x, vec3(knee)) + t - coef * t * t;
}

vec3 lumaSharpen(vec3 centerColor, vec3 rawCenter, vec2 uv, float amount) {
    if (amount <= 0.001) return centerColor;
    vec2 dx = vec2(uTexelSize.x, 0.0);
    vec2 dy = vec2(0.0, uTexelSize.y);
    float cL = lumaOf(rawCenter);
    float nL = lumaOf(texture2D(sTexture, uv + dy).rgb);
    float sL = lumaOf(texture2D(sTexture, uv - dy).rgb);
    float eL = lumaOf(texture2D(sTexture, uv + dx).rgb);
    float wL = lumaOf(texture2D(sTexture, uv - dx).rgb);
    float blurL = (nL + sL + eL + wL) * 0.25;
    float detail = cL - blurL;
    float noiseGate = smoothstep(0.008, 0.030, abs(detail));
    float outL = lumaOf(centerColor);
    float shadowGuard = smoothstep(0.05, 0.20, outL);
    float highlightGuard = 1.0 - smoothstep(0.86, 0.98, outL);
    detail = clamp(detail, -0.075, 0.075) * noiseGate * shadowGuard * highlightGuard;
    return clamp(centerColor + vec3(detail * amount), 0.0, 1.0);
}

float pqEotf(float v) {
    const float m1 = 0.1593017578125;
    const float m2 = 78.84375;
    const float c1 = 0.8359375;
    const float c2 = 18.8515625;
    const float c3 = 18.6875;
    float p = pow(clamp(v, 0.0, 1.0), 1.0 / m2);
    float n = max(p - c1, 0.0);
    float d = max(c2 - c3 * p, 0.000001);
    return 10000.0 * pow(n / d, 1.0 / m1);
}

float hlgEotf(float v) {
    const float a = 0.17883277;
    const float b = 0.28466892;
    const float c = 0.55991073;
    float x = clamp(v, 0.0, 1.0);
    return x <= 0.5 ? (x * x) / 3.0 : (exp((x - c) / a) + b) / 12.0;
}

vec3 rec709Oetf(vec3 x) {
    x = max(x, vec3(0.0));
    vec3 low = 4.5 * x;
    vec3 high = 1.099 * pow(x, vec3(0.45)) - 0.099;
    return mix(low, high, step(vec3(0.018), x));
}

vec3 toneMap(vec3 linearNits) {
    vec3 x = max(linearNits, vec3(0.0)) / 100.0;
    float Y = dot(x, vec3(0.2627, 0.6780, 0.0593));
    float mappedY = Y * (1.0 + Y / 16.0) / (1.0 + Y);
    float scale = mappedY / max(Y, 0.00001);
    return x * scale;
}

vec3 hdrToSdr(vec3 encoded, int hdrType) {
    vec3 linear2020 = (hdrType == 1)
        ? vec3(pqEotf(encoded.r), pqEotf(encoded.g), pqEotf(encoded.b))
        : vec3(hlgEotf(encoded.r), hlgEotf(encoded.g), hlgEotf(encoded.b)) * 1000.0;
    vec3 linear709 = max(BT2020_TO_BT709 * linear2020, vec3(0.0));
    vec3 mapped = toneMap(linear709);
    return clamp(rec709Oetf(mapped), 0.0, 1.0);
}

// القيم الجديدة الواضحة من جيمناي
vec3 presetVivid(vec3 c) {
    c = filmicContrast(c, 0.34, 0.022);
    c = smartVibrance(c, 0.42);
    return clamp(c, 0.0, 1.0);
}

vec3 presetCinemaWarm(vec3 c) {
    c = filmicContrast(c, 0.38, 0.025);
    float y = lumaOf(c);
    float shadowW = 1.0 - smoothstep(0.05, 0.40, y);
    float highlightW = smoothstep(0.35, 0.90, y);
    c = mix(c, c * vec3(0.92, 0.96, 1.05), 0.45 * shadowW);
    c = mix(c, c * vec3(1.06, 0.97, 0.84), 0.45 * highlightW);
    c = softShoulder(c, 0.14);
    return smartVibrance(c, 0.22);
}

vec3 presetLogRec709(vec3 c) {
    vec3 x = max((c - vec3(0.098)) / 0.81, vec3(0.0));
    vec3 lin = (pow(vec3(15.5), x) - vec3(1.0)) / 7.2;
    lin = max(BT2020_TO_BT709 * lin, vec3(0.0));
    lin = highlightShoulder(lin);
    vec3 v = rec709Oetf(lin);
    v = filmicContrast(v, 0.14, 0.012);
    return smartVibrance(v, 0.18);
}

void main() {
    vec3 encoded = texture2D(sTexture, vTextureCoord).rgb;
    vec3 c;
    float sharpAmount = 0.0;

    if (uColorMode == 3) {
        c = presetLogRec709(encoded);
        sharpAmount = 0.40;
    } else {
        c = (uHdrType > 0) ? hdrToSdr(encoded, uHdrType) : encoded;
        if (uColorMode == 1) {
            c = presetVivid(c);
            sharpAmount = 0.45;
        } else if (uColorMode == 2) {
            c = presetCinemaWarm(c);
            sharpAmount = 0.30;
        }
    }

    c = lumaSharpen(c, encoded, vTextureCoord, sharpAmount);
    gl_FragColor = vec4(clamp(c, 0.0, 1.0), 1.0);
}
""".trimIndent()
