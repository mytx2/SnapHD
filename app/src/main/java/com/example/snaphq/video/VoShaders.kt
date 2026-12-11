package com.example.snaphq.video

/**
 * GLSL ES 3.00 sources for the SnapHQ linear-light pipeline (v2: MCTF + saliency + 4:2:0 pre-comp).
 *
 * Every string below is strictly ASCII. All shaders are fragment shaders that run on a
 * single full-screen triangle generated from gl_VertexID (FULLSCREEN_TRI_VERTEX_SHADER), so
 * no vertex buffer / VAO is required (GLES 3.0 allows drawing with VAO 0 and no attributes).
 *
 * NEW      : FLOW_LK_FRAGMENT_SHADER, SALIENCY_FRAGMENT_SHADER, BG_SMOOTH_FRAGMENT_SHADER,
 *            CHROMA_PRECOMP_FRAGMENT_SHADER
 * REWRITTEN: PYR_RECON_BAND_FRAGMENT_SHADER, CLARITY_GRADE_FRAGMENT_SHADER,
 *            TEMPORAL_SSIM_FRAGMENT_SHADER
 * SUPPORT  : PYR_REDUCE_FRAGMENT_SHADER, PYR_LAPLACIAN_FRAGMENT_SHADER (simple, included so the
 *            graph is self-contained; keep your own versions if they are equivalent)
 * UNCHANGED: PRE_SDR_FRAGMENT_SHADER, WIENER_7TAP_SHADER, BLIT_OETF_DITHER_SHADER
 *
 * Texture convention: every intermediate is RGBA16F, linear BT.709 (linear sRGB primaries),
 * LINEAR filtering, CLAMP_TO_EDGE. Flow textures store (u, v, confidence, residual) where
 * (u, v) is in TEXELS OF THE FLOW LEVEL and means: cur(x) ~= ref(x - (u, v)).
 */
internal object VoShaders {

    const val GLSL_HEADER =
        "#version 300 es\n" +
        "precision highp float;\n" +
        "precision highp int;\n" +
        "precision highp sampler2D;\n"

    const val FULLSCREEN_TRI_VERTEX_SHADER = """#version 300 es
out vec2 vUv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    vUv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

    /** Shared colour / perceptual helpers. Prepended to every fragment shader below. */
    const val GLSL_COMMON = """
const vec3 LUMA709 = vec3(0.2126, 0.7152, 0.0722);

float lum709(vec3 c) { return dot(c, LUMA709); }

// Cheap display-referred code value (gamma ~2.2) used for JND math.
float codeOf(float y) { return pow(max(y, 1.0e-4), 0.45454545); }

// Perceptual luma used by flow / saliency / SSIM (sqrt of linear luma).
float percep(vec3 c) { return sqrt(max(dot(c, LUMA709), 0.0)); }

// Chou-Li spatial JND for background luminance given as an 8-bit code value (0..255).
float chouLiJnd255(float v255) {
    return (v255 <= 127.0)
        ? (17.0 * (1.0 - sqrt(max(v255, 0.0) / 127.0)) + 3.0)
        : ((3.0 / 128.0) * (v255 - 127.0) + 3.0);
}

vec3 linToOklab(vec3 c) {
    float l = 0.4122214708 * c.r + 0.5363325363 * c.g + 0.0514459929 * c.b;
    float m = 0.2119034982 * c.r + 0.6806995451 * c.g + 0.1073969566 * c.b;
    float s = 0.0883024619 * c.r + 0.2817188376 * c.g + 0.6299787005 * c.b;
    float l_ = pow(max(l, 0.0), 1.0 / 3.0);
    float m_ = pow(max(m, 0.0), 1.0 / 3.0);
    float s_ = pow(max(s, 0.0), 1.0 / 3.0);
    return vec3(
        0.2104542553 * l_ + 0.7936177850 * m_ - 0.0040720468 * s_,
        1.9779984951 * l_ - 2.4285922050 * m_ + 0.4505937099 * s_,
        0.0259040371 * l_ + 0.7827717662 * m_ - 0.8086757660 * s_);
}

vec3 oklabToLin(vec3 lab) {
    float l_ = lab.x + 0.3963377774 * lab.y + 0.2158037573 * lab.z;
    float m_ = lab.x - 0.1055613458 * lab.y - 0.0638541728 * lab.z;
    float s_ = lab.x - 0.0894841775 * lab.y - 1.2914855480 * lab.z;
    float l = l_ * l_ * l_;
    float m = m_ * m_ * m_;
    float s = s_ * s_ * s_;
    return vec3(
         4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
        -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
        -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s);
}

// OKLab skin-chrominance probability P_skin(a, b, L): Gaussian in (hue, chroma) times an L window.
float skinProb(vec3 lin) {
    vec3 lab = linToOklab(max(lin, vec3(0.0)));
    float C = length(lab.yz);
    float h = atan(lab.z, lab.y + 1.0e-6);
    float dh = h - 0.80;
    dh -= 6.2831853 * floor((dh + 3.1415927) / 6.2831853);
    float zh = dh / 0.30;
    float zc = (C - 0.085) / 0.040;
    float pL = smoothstep(0.20, 0.40, lab.x) * (1.0 - smoothstep(0.90, 0.98, lab.x));
    return exp(-0.5 * (zh * zh + zc * zc)) * pL;
}

vec3 oetf709(vec3 x) {
    x = max(x, vec3(0.0));
    return mix(1.099 * pow(x, vec3(0.45)) - 0.099, 4.5 * x, lessThan(x, vec3(0.018)));
}

vec3 eotf709(vec3 v) {
    v = max(v, vec3(0.0));
    return mix(pow((v + 0.099) / 1.099, vec3(1.0 / 0.45)), v / 4.5, lessThan(v, vec3(0.081)));
}
"""

    // ---------------------------------------------------------------------------------------
    // Support passes: Gaussian reduce + Laplacian band
    // ---------------------------------------------------------------------------------------

    const val PYR_REDUCE_FRAGMENT_SHADER = GLSL_HEADER + """
uniform sampler2D uSrc;
uniform vec2 uSrcTexel;
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 c = 0.5 * textureLod(uSrc, vUv, 0.0).rgb;
    c += 0.125 * textureLod(uSrc, vUv + vec2(-1.0, -1.0) * uSrcTexel, 0.0).rgb;
    c += 0.125 * textureLod(uSrc, vUv + vec2( 1.0, -1.0) * uSrcTexel, 0.0).rgb;
    c += 0.125 * textureLod(uSrc, vUv + vec2(-1.0,  1.0) * uSrcTexel, 0.0).rgb;
    c += 0.125 * textureLod(uSrc, vUv + vec2( 1.0,  1.0) * uSrcTexel, 0.0).rgb;
    fragColor = vec4(c, 1.0);
}
"""

    const val PYR_LAPLACIAN_FRAGMENT_SHADER = GLSL_HEADER + """
uniform sampler2D uFine;     // G_k
uniform sampler2D uCoarse;   // G_{k+1}, hardware bilinear upsample
in vec2 vUv;
out vec4 fragColor;
void main() {
    vec3 f = textureLod(uFine, vUv, 0.0).rgb;
    vec3 c = textureLod(uCoarse, vUv, 0.0).rgb;
    fragColor = vec4(f - c, 1.0);
}
"""

    // ---------------------------------------------------------------------------------------
    // 1. Coarse-to-fine Lucas-Kanade optical flow with Tikhonov regularisation
    //
    //    [ Sxx+L  Sxy   ] [du]      [ Sxt ]
    //    [ Sxy    Syy+L ] [dv] = -  [ Syt ]       (window sums, robust Gaussian weights)
    //
    //    Run twice per level with swapped (uCur, uRef) for the forward and backward fields.
    //    Level 2 (G2): uHasCoarse = 0.  Level 1 (G1): uCoarseFlow = level-2 result.
    //    The solve is on the RESIDUAL against the propagated prior, so Tikhonov pulls toward the
    //    coarse estimate (not toward zero) -> no aperture drift on flat / 1-D structure.
    // ---------------------------------------------------------------------------------------
    const val FLOW_LK_FRAGMENT_SHADER = GLSL_HEADER + GLSL_COMMON + """
uniform sampler2D uCur;
uniform sampler2D uRef;
uniform sampler2D uCoarseFlow;
uniform float uHasCoarse;
uniform vec2 uTexel;          // 1 / size of this level
uniform vec2 uCoarseTexel;    // 1 / size of the coarser level
uniform float uLambda;        // Tikhonov weight (on window-normalised tensor)
uniform float uCharb;         // Charbonnier scale of the robust photometric weight
uniform float uMaxDisp;       // clamp on |u|,|v| in texels of this level
uniform float uConfTau;       // eigenvalue knee for the confidence output
uniform int uIters;           // warped Gauss-Newton iterations
in vec2 vUv;
out vec4 fragColor;

float pCur(vec2 uv) { return percep(textureLod(uCur, uv, 0.0).rgb); }
float pRef(vec2 uv) { return percep(textureLod(uRef, uv, 0.0).rgb); }

void main() {
    vec2 dx = vec2(uTexel.x, 0.0);
    vec2 dy = vec2(0.0, uTexel.y);

    // Loop-invariant current-frame terms for the 5x5 window.
    float cI[25];
    float cGx[25];
    float cGy[25];
    float gW[25];
    for (int j = 0; j < 5; ++j) {
        for (int i = 0; i < 5; ++i) {
            int k = j * 5 + i;
            vec2 o = vec2(float(i - 2), float(j - 2));
            vec2 p = vUv + o * uTexel;
            cI[k]  = pCur(p);
            cGx[k] = 0.5 * (pCur(p + dx) - pCur(p - dx));
            cGy[k] = 0.5 * (pCur(p + dy) - pCur(p - dy));
            gW[k]  = exp(-dot(o, o) / (2.0 * 1.5 * 1.5));
        }
    }

    // Prior from the coarser level (texels of the coarse level -> texels of this level).
    vec2 v = vec2(0.0);
    if (uHasCoarse > 0.5) {
        v = textureLod(uCoarseFlow, vUv, 0.0).xy * (uCoarseTexel / uTexel);
    }
    v = clamp(v, vec2(-uMaxDisp), vec2(uMaxDisp));

    float tA = 0.0;
    float tB = 0.0;
    float tC = 0.0;
    float invCharb2 = 1.0 / (uCharb * uCharb);

    for (int it = 0; it < uIters; ++it) {
        float sxx = 0.0; float sxy = 0.0; float syy = 0.0;
        float sxt = 0.0; float syt = 0.0; float sw = 0.0;
        for (int j = 0; j < 5; ++j) {
            for (int i = 0; i < 5; ++i) {
                int k = j * 5 + i;
                vec2 o = vec2(float(i - 2), float(j - 2));
                vec2 q = vUv + (o - v) * uTexel;                 // warped reference coordinate
                float r0  = pRef(q);
                float rgx = 0.5 * (pRef(q + dx) - pRef(q - dx));
                float rgy = 0.5 * (pRef(q + dy) - pRef(q - dy));
                float Ix = 0.5 * (cGx[k] + rgx);                 // symmetric gradient
                float Iy = 0.5 * (cGy[k] + rgy);
                float It = cI[k] - r0;
                float w = gW[k] * inversesqrt(1.0 + It * It * invCharb2);
                sxx += w * Ix * Ix;
                sxy += w * Ix * Iy;
                syy += w * Iy * Iy;
                sxt += w * Ix * It;
                syt += w * Iy * It;
                sw  += w;
            }
        }
        float inv = 1.0 / max(sw, 1.0e-6);
        sxx *= inv; sxy *= inv; syy *= inv; sxt *= inv; syt *= inv;
        tA = sxx; tB = sxy; tC = syy;
        float a = sxx + uLambda;
        float c = syy + uLambda;
        float det = a * c - sxy * sxy;                           // > 0 because lambda > 0
        vec2 d = vec2(-(c * sxt - sxy * syt), -(a * syt - sxy * sxt)) / det;
        d = clamp(d, vec2(-2.0), vec2(2.0));
        v = clamp(v + d, vec2(-uMaxDisp), vec2(uMaxDisp));
    }

    // Final photometric residual at the converged flow.
    float err = 0.0;
    float sw2 = 0.0;
    for (int j = 0; j < 5; ++j) {
        for (int i = 0; i < 5; ++i) {
            int k = j * 5 + i;
            vec2 o = vec2(float(i - 2), float(j - 2));
            err += gW[k] * abs(cI[k] - pRef(vUv + (o - v) * uTexel));
            sw2 += gW[k];
        }
    }
    err /= sw2;

    float tr = tA + tC;
    float disc = sqrt((tA - tC) * (tA - tC) + 4.0 * tB * tB);
    float lmin = 0.5 * (tr - disc);
    float conf = lmin / (lmin + uConfTau);
    fragColor = vec4(v, conf, err);
}
"""

    // ---------------------------------------------------------------------------------------
    // 2a. Perceptual saliency S(x,y) in [0,1] at G1 resolution
    //     output: R = S, G = clutter (isotropic high-entropy energy),
    //             BA = doubled-angle structure vector (length = coherence), used for the
    //             anisotropic background smoothing.
    //     Temporally stabilised by warping the previous map with the forward flow.
    // ---------------------------------------------------------------------------------------
    const val SALIENCY_FRAGMENT_SHADER = GLSL_HEADER + GLSL_COMMON + """
uniform sampler2D uG1;
uniform sampler2D uG2;
uniform sampler2D uFlowF1;
uniform sampler2D uSalHist;
uniform float uHasHist;
uniform vec2 uTexel1;
uniform vec2 uTexel2;
uniform vec2 uPriorCenter;     // GL uv (v up), e.g. (0.50, 0.58) = slightly above frame centre
uniform vec2 uPriorSigma;      // e.g. (0.32, 0.30)
uniform float uNoiseFloor;     // structure-tensor energy floor (sensor noise), e.g. 4.0e-4
uniform vec2 uEdgeRange;       // energy (lo, hi) for "coherent structure", e.g. (8e-4, 6e-3)
uniform vec2 uClutterRange;    // energy (lo, hi) for "isotropic clutter",  e.g. (1e-3, 6e-3)
uniform float uSalBlend;       // weight of the instantaneous map when history is trusted, 0.25
in vec2 vUv;
out vec4 fragColor;

void main() {
    // (a) OKLab skin probability: local (3x3 on G2) and wide (face-region proxy for eyes/lips/brows)
    float skinLocal = 0.0;
    float skinWide = 0.0;
    for (int j = -1; j <= 1; ++j) {
        for (int i = -1; i <= 1; ++i) {
            vec2 o = vec2(float(i), float(j));
            float wl = float((2 - abs(i)) * (2 - abs(j))) * 0.0625;
            skinLocal += wl * skinProb(textureLod(uG2, vUv + o * uTexel2, 0.0).rgb);
            skinWide  += (1.0 / 9.0) * skinProb(textureLod(uG2, vUv + o * 2.5 * uTexel2, 0.0).rgb);
        }
    }
    float skinReg = max(skinLocal, 0.85 * smoothstep(0.10, 0.50, skinWide));

    // (b) portrait-centre prior
    vec2 zp = (vUv - uPriorCenter) / uPriorSigma;
    float prior = exp(-0.5 * dot(zp, zp));

    // (c) structure tensor (3x3 Gaussian-weighted window of central differences) on G1
    float P[25];
    for (int j = 0; j < 5; ++j) {
        for (int i = 0; i < 5; ++i) {
            P[j * 5 + i] = percep(textureLod(uG1, vUv + vec2(float(i - 2), float(j - 2)) * uTexel1, 0.0).rgb);
        }
    }
    float jxx = 0.0; float jxy = 0.0; float jyy = 0.0;
    for (int j = 1; j <= 3; ++j) {
        for (int i = 1; i <= 3; ++i) {
            int k = j * 5 + i;
            float gx = 0.5 * (P[k + 1] - P[k - 1]);
            float gy = 0.5 * (P[k + 5] - P[k - 5]);
            float w = ((i == 2) ? 2.0 : 1.0) * ((j == 2) ? 2.0 : 1.0) * 0.0625;
            jxx += w * gx * gx;
            jxy += w * gx * gy;
            jyy += w * gy * gy;
        }
    }
    float e = jxx + jyy;
    float disc = sqrt((jxx - jyy) * (jxx - jyy) + 4.0 * jxy * jxy);
    float cohRaw = disc / (e + 1.0e-7);                       // (l1 - l2) / (l1 + l2)
    float act = e / (e + uNoiseFloor);                         // suppress sensor-noise-level energy
    float coh = cohRaw * act;
    float structure = coh * smoothstep(uEdgeRange.x, uEdgeRange.y, e);
    float clutter = (1.0 - cohRaw) * smoothstep(uClutterRange.x, uClutterRange.y, e);
    vec2 wv = vec2(jxx - jyy, 2.0 * jxy) / (e + 1.0e-7) * act; // |wv| = coherence

    float S = 0.55 * skinReg
            + 0.30 * structure * (0.35 + 0.65 * prior)
            + 0.20 * prior * prior
            - 0.30 * clutter * (1.0 - skinReg);
    S = clamp(S, 0.0, 1.0);

    vec4 inst = vec4(S, clutter, wv);

    if (uHasHist > 0.5) {
        vec4 fl = textureLod(uFlowF1, vUv, 0.0);               // same resolution as this target
        vec2 uvh = vUv - fl.xy * uTexel1;
        vec4 h = textureLod(uSalHist, uvh, 0.0);
        vec2 inb = step(vec2(0.0), uvh) * step(uvh, vec2(1.0));
        float ok = fl.z * (1.0 - smoothstep(0.02, 0.08, fl.w)) * inb.x * inb.y;
        inst = mix(h, inst, mix(1.0, uSalBlend, ok));
    }
    fragColor = inst;
}
"""

    // ---------------------------------------------------------------------------------------
    // 2b. Laplacian band reconstruction: Chou-Li dead-zone, flatness-gated inverse SAO,
    //     saliency-modulated gains  g = uGain * (1 + 0.35 S) * (1 + uMicro * (1 + 0.35 S) * bell)
    //     out = Up(R_{k+1}) + g * band
    // ---------------------------------------------------------------------------------------
    const val PYR_RECON_BAND_FRAGMENT_SHADER = GLSL_HEADER + GLSL_COMMON + """
uniform sampler2D uCoarse;     // reconstructed coarser level R_{k+1} (bilinear upsample)
uniform sampler2D uBand;       // Laplacian band L_k (signed, linear light)
uniform sampler2D uSal;        // saliency map (R = S)
uniform vec2 uTexel;           // texel of this level
uniform float uGain;
uniform float uMicroContrast;
uniform float uMaxGain;
uniform float uJndScale;
uniform float uSaoStrength;
uniform float uSalGainSlope;   // 0.35
in vec2 vUv;
out vec4 fragColor;

void main() {
    vec3 base = textureLod(uCoarse, vUv, 0.0).rgb;
    vec3 band = textureLod(uBand, vUv, 0.0).rgb;
    float Yb = max(lum709(base), 0.0);
    float Vb = codeOf(Yb);
    float t = chouLiJnd255(Vb * 255.0) / 255.0 * uJndScale;      // JND in code units
    float tLin = t * 2.2 * pow(max(Yb, 1.0e-4), 0.5455);         // same JND in linear units
    float Lb = lum709(band);
    float dV = codeOf(max(Yb + Lb, 0.0)) - Vb;
    float adV = abs(dV);

    // Chou-Li dead zone: sub-threshold coefficients are noise, fade them out.
    float dead = smoothstep(0.35 * t, 1.25 * t, adV);

    // Flatness-gated inverse SAO: in flat areas push local extrema outward (below 0.5 JND) so the
    // decoder-side SAO pull-in lands on the intended value.
    float lE = lum709(textureLod(uBand, vUv + vec2( uTexel.x, 0.0), 0.0).rgb);
    float lW = lum709(textureLod(uBand, vUv + vec2(-uTexel.x, 0.0), 0.0).rgb);
    float lN = lum709(textureLod(uBand, vUv + vec2(0.0,  uTexel.y), 0.0).rgb);
    float lS = lum709(textureLod(uBand, vUv + vec2(0.0, -uTexel.y), 0.0).rgb);
    float nb = 0.25 * (abs(Lb - lE) + abs(Lb - lW) + abs(Lb - lN) + abs(Lb - lS));
    float flatness = 1.0 - smoothstep(0.5 * tLin, 2.0 * tLin, nb);
    float ext = Lb - 0.25 * (lE + lW + lN + lS);
    float pre = clamp(uSaoStrength * flatness * ext, -0.5 * tLin, 0.5 * tLin);

    // Saliency-modulated gains.
    float S = textureLod(uSal, vUv, 0.0).r;
    float sg = 1.0 + uSalGainSlope * S;
    float bell = smoothstep(0.8 * t, 1.6 * t, adV) * (1.0 - smoothstep(3.0 * t, 8.0 * t, adV));
    float g = min(uGain * sg * (1.0 + uMicroContrast * sg * bell), uMaxGain);

    vec3 outc = base + band * (dead * g) + vec3(pre);
    fragColor = vec4(max(outc, vec3(0.0)), 1.0);
}
"""

    // ---------------------------------------------------------------------------------------
    // 2c. JND-bounded anisotropic smoothing of low-saliency, high-entropy background (S < 0.25).
    //     Kernel is elliptical: long along the local edge tangent, short across it (coherent
    //     edges are kept), isotropic where the tensor is incoherent (grain / foliage).
    //     A bilateral range term plus a hard per-pixel JND cap keep the change sub-visible.
    // ---------------------------------------------------------------------------------------
    const val BG_SMOOTH_FRAGMENT_SHADER = GLSL_HEADER + GLSL_COMMON + """
uniform sampler2D uSrc;
uniform sampler2D uSal;
uniform vec2 uTexel;
uniform float uBgStrength;     // 0..1
uniform float uJndScale;       // 1.0 = exactly one Chou-Li JND
uniform float uMaskGain;       // texture-masking JND expansion in clutter, e.g. 0.75
in vec2 vUv;
out vec4 fragColor;

void main() {
    vec3 o = textureLod(uSrc, vUv, 0.0).rgb;
    vec4 sal = textureLod(uSal, vUv, 0.0);
    float S = sal.r;
    float bgW = 1.0 - smoothstep(0.10, 0.25, S);
    float clutterG = mix(0.35, 1.0, smoothstep(0.15, 0.55, sal.g));
    float amt = bgW * clutterG * uBgStrength;
    if (amt < 0.004) {
        fragColor = vec4(o, 1.0);
        return;
    }

    float wl = length(sal.ba);
    float coh = clamp(wl, 0.0, 1.0);
    vec2 tdir = vec2(1.0, 0.0);
    vec2 ndir = vec2(0.0, 1.0);
    if (wl > 1.0e-3) {
        float c2 = sal.b / wl;
        float s2 = sal.a / wl;
        vec2 g = vec2(sqrt(0.5 * (1.0 + c2)), sqrt(0.5 * (1.0 - c2)) * ((s2 >= 0.0) ? 1.0 : -1.0));
        ndir = g;                        // gradient direction (across the edge)
        tdir = vec2(-g.y, g.x);          // tangent (along the edge)
    }

    float sT = 2.5;
    float sN = mix(1.4, 0.3, coh);
    vec3 Vo = pow(max(o, vec3(0.0)), vec3(0.45454545));
    float Yo = codeOf(lum709(o));
    float jnd = chouLiJnd255(Yo * 255.0) / 255.0 * uJndScale * (1.0 + uMaskGain * sal.g);
    float rs = 2.0 * jnd;

    vec3 acc = o;
    float wsum = 1.0;
    for (int k = -3; k <= 3; ++k) {
        if (k == 0) { continue; }
        float ks = float(k);
        vec3 c = textureLod(uSrc, vUv + tdir * ks * uTexel, 0.0).rgb;
        vec3 dv = pow(max(c, vec3(0.0)), vec3(0.45454545)) - Vo;
        float dm = max(abs(dv.r), max(abs(dv.g), abs(dv.b)));
        float w = exp(-0.5 * ks * ks / (sT * sT)) * exp(-0.5 * dm * dm / (rs * rs));
        acc += w * c;
        wsum += w;
    }
    for (int j = -2; j <= 2; ++j) {
        if (j == 0) { continue; }
        float js = float(j);
        vec3 c = textureLod(uSrc, vUv + ndir * js * uTexel, 0.0).rgb;
        vec3 dv = pow(max(c, vec3(0.0)), vec3(0.45454545)) - Vo;
        float dm = max(abs(dv.r), max(abs(dv.g), abs(dv.b)));
        float w = exp(-0.5 * js * js / (sN * sN)) * exp(-0.5 * dm * dm / (rs * rs));
        acc += w * c;
        wsum += w;
    }
    vec3 sm = acc / wsum;

    // Hard JND cap on the applied change (any channel, display-referred).
    vec3 dS = pow(max(sm, vec3(0.0)), vec3(0.45454545)) - Vo;
    float dmax = max(abs(dS.r), max(abs(dS.g), abs(dS.b)));
    float ratio = dmax / max(jnd, 1.0e-5);
    float cap = (ratio > 1.0) ? (1.0 / ratio) : 1.0;
    fragColor = vec4(max(o + (sm - o) * (amt * cap), vec3(0.0)), 1.0);
}
"""

    // ---------------------------------------------------------------------------------------
    // 3a. Clarity grade (shadow recovery + gamut-aware OKLab HK vibrancy)
    // ---------------------------------------------------------------------------------------
    const val CLARITY_GRADE_FRAGMENT_SHADER = GLSL_HEADER + GLSL_COMMON + """
uniform sampler2D uSrc;
uniform float uShadowLift;     // e.g. 0.35
uniform float uShadowKnee;     // linear luma knee, e.g. 0.12
uniform float uVibrance;       // e.g. 0.18
uniform float uHkComp;         // Helmholtz-Kohlrausch lightness compensation, e.g. 0.20
uniform float uSkinProtect;    // 0..1, e.g. 0.5
in vec2 vUv;
out vec4 fragColor;

vec3 boostedAt(vec3 lab, float C, float boost, float hk, float s) {
    float scale = 1.0 + (boost - 1.0) * s;
    float Ls = lab.x - hk * C * (scale - 1.0);
    return oklabToLin(vec3(Ls, lab.yz * scale));
}

bool inGamut(vec3 c, float hi) {
    return all(greaterThanEqual(c, vec3(-0.0005))) && all(lessThanEqual(c, vec3(hi + 0.0005)));
}

void main() {
    vec3 c = max(textureLod(uSrc, vUv, 0.0).rgb, vec3(0.0));

    // Multiplicative shadow recovery (preserves channel ratios, hence hue and chroma).
    float Y = lum709(c);
    float sh = 1.0 - smoothstep(0.0, uShadowKnee, Y);
    c *= 1.0 + uShadowLift * sh * sh;

    // OKLab vibrancy: lift low-chroma pixels, leave neutrals and already-saturated pixels alone.
    vec3 lab = linToOklab(c);
    float C = length(lab.yz);
    float low = 1.0 - smoothstep(0.03, 0.22, C);
    float live = smoothstep(0.004, 0.03, C);
    float skin = skinProb(c);
    float boost = 1.0 + uVibrance * low * live * (1.0 - uSkinProtect * skin);

    float hi = max(1.0, max(c.r, max(c.g, c.b)));
    vec3 full = boostedAt(lab, C, boost, uHkComp, 1.0);
    vec3 outc = full;
    if (!inGamut(full, hi)) {
        float lo = 0.0;
        float up = 1.0;
        for (int i = 0; i < 6; ++i) {
            float mid = 0.5 * (lo + up);
            if (inGamut(boostedAt(lab, C, boost, uHkComp, mid), hi)) { lo = mid; } else { up = mid; }
        }
        outc = boostedAt(lab, C, boost, uHkComp, lo);
    }
    fragColor = vec4(max(outc, vec3(0.0)), 1.0);
}
"""

    // ---------------------------------------------------------------------------------------
    // 1+3. Motion-compensated temporal filter (replaces the static co-located SSIM filter)
    //   * flow:  forward field F (cur -> prev) and backward field B (prev -> cur), G1 texels
    //   * FB check (Sundaram): |F(x) + B(x - F(x))|^2 < 0.01(|F|^2 + |B|^2) + 0.5
    //   * history sampled at x - F(x) with Catmull-Rom (9 taps via 4-bilinear trick)
    //   * warped 3x3 SSIM on perceptual luma, YCoCg variance clipping, motion-aware alpha floor
    // ---------------------------------------------------------------------------------------
    const val TEMPORAL_SSIM_FRAGMENT_SHADER = GLSL_HEADER + GLSL_COMMON + """
uniform sampler2D uCurrent;
uniform sampler2D uHistoryFrame;
uniform sampler2D uFlowF;
uniform sampler2D uFlowB;
uniform vec2 uTexel;             // working resolution texel
uniform vec2 uHistSize;          // working resolution in pixels
uniform vec2 uFlowTexel;         // 1 / flow texture size (G1)
uniform float uHasHistory;
uniform float uAlphaMin;         // strongest temporal weight on history, e.g. 0.12 (alpha on current)
uniform float uMotionAlphaSlope; // extra alpha at |flow| >= 4 G1 texels, e.g. 0.08
uniform vec2 uSsimRange;         // (SSIM at which history is fully trusted, fully rejected) = (0.92, 0.55)
uniform float uClipGamma;        // variance clip gamma with a trusted flow, e.g. 1.5
uniform float uClipFloor;        // absolute YCoCg box floor, e.g. 0.002
in vec2 vUv;
out vec4 fragColor;

vec3 toYCoCg(vec3 c) {
    return vec3(0.25 * c.r + 0.5 * c.g + 0.25 * c.b,
                0.5 * c.r - 0.5 * c.b,
               -0.25 * c.r + 0.5 * c.g - 0.25 * c.b);
}
vec3 fromYCoCg(vec3 y) { return vec3(y.x + y.y - y.z, y.x + y.z, y.x - y.y - y.z); }

vec4 sampleCatmullRom(sampler2D tex, vec2 uv, vec2 texSize) {
    vec2 samplePos = uv * texSize;
    vec2 texPos1 = floor(samplePos - 0.5) + 0.5;
    vec2 f = samplePos - texPos1;
    vec2 w0 = f * (-0.5 + f * (1.0 - 0.5 * f));
    vec2 w1 = 1.0 + f * f * (-2.5 + 1.5 * f);
    vec2 w2 = f * (0.5 + f * (2.0 - 1.5 * f));
    vec2 w3 = f * f * (-0.5 + 0.5 * f);
    vec2 w12 = w1 + w2;
    vec2 off12 = w2 / w12;
    vec2 p0 = (texPos1 - 1.0) / texSize;
    vec2 p3 = (texPos1 + 2.0) / texSize;
    vec2 p12 = (texPos1 + off12) / texSize;
    vec4 r = vec4(0.0);
    r += textureLod(tex, vec2(p0.x,  p0.y),  0.0) * (w0.x  * w0.y);
    r += textureLod(tex, vec2(p12.x, p0.y),  0.0) * (w12.x * w0.y);
    r += textureLod(tex, vec2(p3.x,  p0.y),  0.0) * (w3.x  * w0.y);
    r += textureLod(tex, vec2(p0.x,  p12.y), 0.0) * (w0.x  * w12.y);
    r += textureLod(tex, vec2(p12.x, p12.y), 0.0) * (w12.x * w12.y);
    r += textureLod(tex, vec2(p3.x,  p12.y), 0.0) * (w3.x  * w12.y);
    r += textureLod(tex, vec2(p0.x,  p3.y),  0.0) * (w0.x  * w3.y);
    r += textureLod(tex, vec2(p12.x, p3.y),  0.0) * (w12.x * w3.y);
    r += textureLod(tex, vec2(p3.x,  p3.y),  0.0) * (w3.x  * w3.y);
    return r;
}

void main() {
    vec3 cur = textureLod(uCurrent, vUv, 0.0).rgb;
    if (uHasHistory < 0.5) {
        fragColor = vec4(cur, 1.0);
        return;
    }

    // --- motion vector and forward/backward consistency -----------------------------------
    vec2 f = textureLod(uFlowF, vUv, 0.0).xy;                 // G1 texels
    vec2 duv = f * uFlowTexel;
    vec2 uvPrev = vUv - duv;
    vec2 b = textureLod(uFlowB, uvPrev, 0.0).xy;
    vec2 s = f + b;                                            // ~0 when consistent
    float thr = 0.01 * (dot(f, f) + dot(b, b)) + 0.5;
    float fbOk = 1.0 - smoothstep(0.6, 1.6, dot(s, s) / thr);
    vec2 inb = step(vec2(0.0), uvPrev) * step(uvPrev, vec2(1.0));
    float inBounds = inb.x * inb.y;

    // --- warped 3x3 SSIM on perceptual luma ------------------------------------------------
    float mx = 0.0; float my = 0.0; float sxx = 0.0; float syy = 0.0; float sxy = 0.0;
    for (int j = -1; j <= 1; ++j) {
        for (int i = -1; i <= 1; ++i) {
            vec2 o = vec2(float(i), float(j)) * uTexel;
            float x = percep(textureLod(uCurrent, vUv + o, 0.0).rgb);
            float y = percep(textureLod(uHistoryFrame, uvPrev + o, 0.0).rgb);
            mx += x; my += y; sxx += x * x; syy += y * y; sxy += x * y;
        }
    }
    float n = 1.0 / 9.0;
    mx *= n; my *= n;
    float vx = max(sxx * n - mx * mx, 0.0);
    float vy = max(syy * n - my * my, 0.0);
    float cv = sxy * n - mx * my;
    const float C1 = 1.0e-4;
    const float C2 = 9.0e-4;
    float ssim = ((2.0 * mx * my + C1) * (2.0 * cv + C2)) / ((mx * mx + my * my + C1) * (vx + vy + C2));

    // --- blend weight ------------------------------------------------------------------------
    float ssimW = 1.0 - smoothstep(uSsimRange.y, uSsimRange.x, ssim);   // 0 = trust history
    float motion = clamp(length(f) * 0.25, 0.0, 1.0);
    float aMin = uAlphaMin + uMotionAlphaSlope * motion;
    float aSsim = mix(aMin, 1.0, ssimW);
    float trust = fbOk * inBounds;
    float alpha = mix(1.0, aSsim, trust);

    // --- history sample (bicubic) + YCoCg variance clipping ------------------------------------
    vec3 hist = max(sampleCatmullRom(uHistoryFrame, uvPrev, uHistSize).rgb, vec3(0.0));

    vec3 m1 = vec3(0.0);
    vec3 m2 = vec3(0.0);
    for (int j = -1; j <= 1; ++j) {
        for (int i = -1; i <= 1; ++i) {
            vec3 c = toYCoCg(textureLod(uCurrent, vUv + vec2(float(i), float(j)) * uTexel, 0.0).rgb);
            m1 += c; m2 += c * c;
        }
    }
    vec3 mu = m1 * n;
    vec3 sigma = sqrt(max(m2 * n - mu * mu, vec3(0.0)));
    float gamma = mix(0.9, uClipGamma, trust);
    vec3 box = gamma * sigma + vec3(uClipFloor);
    vec3 h = toYCoCg(hist);
    vec3 dv = h - mu;
    vec3 ratio = abs(dv) / box;
    float mr = max(ratio.x, max(ratio.y, ratio.z));
    if (mr > 1.0) { h = mu + dv / mr; }

    vec3 outc = mix(fromYCoCg(h), cur, alpha);
    fragColor = vec4(max(outc, vec3(0.0)), 1.0);
}
"""

    // ---------------------------------------------------------------------------------------
    // 3b. 4:2:0 chroma pre-compensation (runs after the temporal pass, before the blit)
    //
    //   Works in the domain where the encoder subsamples: gamma-coded BT.709 Y'CbCr.
    //   R(C) = exact model of  [2x2 chroma decimation -> bilinear chroma upsampling]  (parity aware,
    //   centre-sited or left-sited horizontally). One back-projection step
    //        C' = C + k * (C - R(C))
    //   is the first Landweber iterate of the inverse of that low-pass. It is:
    //     - guided by the Y' gradient magnitude (stronger on luma-coincident colour borders),
    //     - dead-zoned (does not amplify chroma noise),
    //     - clamped to [min, max] of the 3x3 chroma neighbourhood (+ small overshoot allowance),
    //     - constant-luma (Y' untouched) and gamut-limited in closed form.
    // ---------------------------------------------------------------------------------------
    const val CHROMA_PRECOMP_FRAGMENT_SHADER = GLSL_HEADER + GLSL_COMMON + """
uniform sampler2D uSrc;
uniform float uK;              // back-projection gain, e.g. 0.9
uniform float uKMin;           // fraction of uK applied away from luma edges, e.g. 0.5
uniform vec2 uDeadzone;        // |detail| (Cb/Cr units) fade-in range, e.g. (0.003, 0.012)
uniform float uOvershoot;      // allowed overshoot as a fraction of the local range, e.g. 0.08
uniform vec2 uLumaEdge;        // Y' gradient range for the guide, e.g. (0.02, 0.10)
uniform int uLeftSited;        // 1 = horizontally co-sited chroma (H.264 default), 0 = centred
uniform int uFlipY;            // 1 = encoder row index = H - 1 - gl row
in vec2 vUv;
out vec4 fragColor;

vec3 toYcc(vec3 g) {
    float y = dot(g, LUMA709);
    return vec3(y, (g.b - y) / 1.8556, (g.r - y) / 1.5748);
}

// Round-trip weights for a pixel with the given parity at encoder offsets -2..+2.
float tapW(int par, bool left, int idx) {
    float w[5];
    if (left) {
        if (par == 0) { w = float[5](0.0, 0.25, 0.5, 0.25, 0.0); }
        else          { w = float[5](0.125, 0.25, 0.25, 0.25, 0.125); }
    } else {
        if (par == 0) { w = float[5](0.125, 0.125, 0.375, 0.375, 0.0); }
        else          { w = float[5](0.0, 0.375, 0.375, 0.125, 0.125); }
    }
    return w[idx];
}

void main() {
    ivec2 sz = textureSize(uSrc, 0);
    ivec2 ip = ivec2(gl_FragCoord.xy);
    int ey = (uFlipY == 1) ? (sz.y - 1 - ip.y) : ip.y;         // encoder-space row
    int sgnY = (uFlipY == 1) ? -1 : 1;

    float wx[5];
    float wy[5];
    for (int i = 0; i < 5; ++i) {
        wx[i] = tapW(ip.x & 1, uLeftSited == 1, i);
        wy[i] = tapW(ey & 1, false, i);
    }

    vec3 c0 = textureLod(uSrc, (vec2(ip) + 0.5) / vec2(sz), 0.0).rgb;
    vec3 yccC = toYcc(oetf709(clamp(c0, vec3(0.0), vec3(1.0))));

    vec2 rt = vec2(0.0);
    vec2 cmin = vec2(1.0e9);
    vec2 cmax = vec2(-1.0e9);
    float yR = yccC.x; float yL = yccC.x; float yU = yccC.x; float yD = yccC.x;

    for (int j = 0; j < 5; ++j) {
        for (int i = 0; i < 5; ++i) {
            int oi = i - 2;
            int oj = j - 2;
            float w = wx[i] * wy[j];
            bool inner = (abs(oi) <= 1) && (abs(oj) <= 1);
            if (w <= 0.0 && !inner) { continue; }
            ivec2 q = clamp(ip + ivec2(oi, oj * sgnY), ivec2(0), sz - ivec2(1));
            vec3 g = oetf709(clamp(texelFetch(uSrc, q, 0).rgb, vec3(0.0), vec3(1.0)));
            vec3 yc = toYcc(g);
            rt += w * yc.yz;
            if (inner) {
                cmin = min(cmin, yc.yz);
                cmax = max(cmax, yc.yz);
                if (oj == 0 && oi == 1)  { yR = yc.x; }
                if (oj == 0 && oi == -1) { yL = yc.x; }
                if (oj == 1 && oi == 0)  { yD = yc.x; }
                if (oj == -1 && oi == 0) { yU = yc.x; }
            }
        }
    }

    vec2 detail = yccC.yz - rt;
    detail *= smoothstep(uDeadzone.x, uDeadzone.y, length(detail));
    float gY = 0.5 * length(vec2(yR - yL, yD - yU));
    float edge = smoothstep(uLumaEdge.x, uLumaEdge.y, gY);
    float k = uK * mix(uKMin, 1.0, edge);

    vec2 tgt = yccC.yz + k * detail;
    vec2 span = cmax - cmin;
    tgt = clamp(tgt, cmin - uOvershoot * span, cmax + uOvershoot * span);

    // Closed-form gamut limit at constant Y': channel offsets are linear in the chroma scale s.
    float Y = yccC.x;
    float dR = 1.5748 * tgt.y;
    float dB = 1.8556 * tgt.x;
    float dG = -(0.2126 * dR + 0.0722 * dB) / 0.7152;
    vec3 d = vec3(dR, dG, dB);
    vec3 smax = vec3(1.0);
    for (int ch = 0; ch < 3; ++ch) {
        float dc = d[ch];
        if (dc > 1.0e-6)       { smax[ch] = (1.0 - Y) / dc; }
        else if (dc < -1.0e-6) { smax[ch] = (0.0 - Y) / dc; }
    }
    float sLim = clamp(min(smax.x, min(smax.y, smax.z)), 0.0, 1.0);
    vec3 gNew = vec3(Y) + d * sLim;
    vec3 gOld = vec3(Y) + vec3(1.5748 * yccC.z,
                               -(0.2126 * 1.5748 * yccC.z + 0.0722 * 1.8556 * yccC.y) / 0.7152,
                               1.8556 * yccC.y);

    // Apply as a delta so pixels that are not modified (and HDR-ish overshoot > 1) pass through.
    vec3 outLin = c0 + (eotf709(gNew) - eotf709(gOld));
    fragColor = vec4(max(outLin, vec3(0.0)), 1.0);
}
"""
}
