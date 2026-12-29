package com.renderpulse.client.upscale;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL20;

/**
 * Self-contained GLSL 330 core shaders for 3D-only offscreen AMD FSR 1.0 upscaling:
 * - EASU (Edge-Adaptive Spatial Upsampling): 12-tap directional Lanczos2 + deringing clamp
 * - RCAS (Robust Contrast-Adaptive Sharpening): 5-tap local-contrast sharpening
 */
public final class WorldUpscalerShaders {

    private WorldUpscalerShaders() {}

    public static final String FULLSCREEN_VERT = """
            #version 330 core
            out vec2 vUv;
            void main() {
                float x = (gl_VertexID == 1) ? 3.0 : -1.0;
                float y = (gl_VertexID == 2) ? 3.0 : -1.0;
                vUv = vec2(x, y) * 0.5 + 0.5;
                gl_Position = vec4(x, y, 0.0, 1.0);
            }
            """;

    public static final String EASU_FRAG = """
            #version 330 core
            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D uSrcTex;
            uniform vec2 uSrcSize;
            uniform vec2 uDstSize;

            vec3 fetchSrc(ivec2 p, ivec2 maxCoord) {
                return texelFetch(uSrcTex, clamp(p, ivec2(0), maxCoord), 0).rgb;
            }

            float luma(vec3 c) {
                return 0.299 * c.r + 0.587 * c.g + 0.114 * c.b;
            }

            float lanczos2Weight(vec2 d, vec2 dir, vec2 stretch, float lob) {
                float x = dot(d, dir) * stretch.x;
                float y = dot(d, vec2(-dir.y, dir.x)) * stretch.y;
                float dist2 = min(x * x + y * y, 1.0 / lob);
                float a = (2.0 / 5.0) * dist2 - 1.0;
                float b = lob * dist2 - 1.0;
                a *= a;
                b *= b;
                a = (25.0 / 16.0) * a - (25.0 / 16.0 - 1.0);
                return a * b;
            }

            void main() {
                ivec2 srcMax = max(ivec2(uSrcSize) - ivec2(1), ivec2(0));
                vec2 srcPos = vUv * uSrcSize - vec2(0.5);
                ivec2 fp = ivec2(floor(srcPos));
                vec2 pp = srcPos - vec2(fp);

                // 12-tap cross neighborhood around central texels (f, g, j, k):
                //     b c
                //   e f g h
                //   i j k l
                //     n o
                vec3 b = fetchSrc(fp + ivec2(0, -1), srcMax);
                vec3 c = fetchSrc(fp + ivec2(1, -1), srcMax);
                vec3 e = fetchSrc(fp + ivec2(-1, 0), srcMax);
                vec3 f = fetchSrc(fp + ivec2(0,  0), srcMax);
                vec3 g = fetchSrc(fp + ivec2(1,  0), srcMax);
                vec3 h = fetchSrc(fp + ivec2(2,  0), srcMax);
                vec3 i = fetchSrc(fp + ivec2(-1, 1), srcMax);
                vec3 j = fetchSrc(fp + ivec2(0,  1), srcMax);
                vec3 k = fetchSrc(fp + ivec2(1,  1), srcMax);
                vec3 l = fetchSrc(fp + ivec2(2,  1), srcMax);
                vec3 n = fetchSrc(fp + ivec2(0,  2), srcMax);
                vec3 o = fetchSrc(fp + ivec2(1,  2), srcMax);

                float lB = luma(b), lC = luma(c);
                float lE = luma(e), lF = luma(f), lG = luma(g), lH = luma(h);
                float lI = luma(i), lJ = luma(j), lK = luma(k), lL = luma(l);
                float lN = luma(n), lO = luma(o);

                // Accumulate bilinearly weighted edge direction and local contrast feature
                vec2 wBil = vec2(1.0 - pp.x, pp.x);
                vec2 hBil = vec2(1.0 - pp.y, pp.y);
                float w00 = wBil.x * hBil.x;
                float w10 = wBil.y * hBil.x;
                float w01 = wBil.x * hBil.y;
                float w11 = wBil.y * hBil.y;

                vec2 gradF = vec2(lG - lE, lJ - lB);
                vec2 gradG = vec2(lH - lF, lK - lC);
                vec2 gradJ = vec2(lK - lI, lN - lF);
                vec2 gradK = vec2(lL - lJ, lO - lG);

                vec2 dir = gradF * w00 + gradG * w10 + gradJ * w01 + gradK * w11;
                float dirLen2 = dot(dir, dir);
                float dirR = sqrt(dirLen2);
                vec2 unitDir = (dirR < 1e-5) ? vec2(1.0, 0.0) : (dir / dirR);

                float lenX = abs(gradF.x) * w00 + abs(gradG.x) * w10 + abs(gradJ.x) * w01 + abs(gradK.x) * w11;
                float lenY = abs(gradF.y) * w00 + abs(gradG.y) * w10 + abs(gradJ.y) * w01 + abs(gradK.y) * w11;
                float maxGrad = max(lenX + lenY, 1e-4);
                float edgeStrength = clamp(dirR / maxGrad, 0.0, 1.0);
                edgeStrength *= edgeStrength;

                // Stretch filter ellipse perpendicular to detected edge and narrow negative lobe on sharp edges
                float stretchPerp = 1.0 / (1.0 + edgeStrength * 0.85);
                vec2 stretch = vec2(1.0 + edgeStrength * 0.35, stretchPerp);
                float lob = 0.5 - 0.25 * edgeStrength;

                vec3 sumC = vec3(0.0);
                float wSum = 0.0;

                float wb = lanczos2Weight(vec2( 0.0, -1.0) - pp, unitDir, stretch, lob); sumC += b * wb; wSum += wb;
                float wc = lanczos2Weight(vec2( 1.0, -1.0) - pp, unitDir, stretch, lob); sumC += c * wc; wSum += wc;
                float we = lanczos2Weight(vec2(-1.0,  0.0) - pp, unitDir, stretch, lob); sumC += e * we; wSum += we;
                float wf = lanczos2Weight(vec2( 0.0,  0.0) - pp, unitDir, stretch, lob); sumC += f * wf; wSum += wf;
                float wg = lanczos2Weight(vec2( 1.0,  0.0) - pp, unitDir, stretch, lob); sumC += g * wg; wSum += wg;
                float wh = lanczos2Weight(vec2( 2.0,  0.0) - pp, unitDir, stretch, lob); sumC += h * wh; wSum += wh;
                float wi = lanczos2Weight(vec2(-1.0,  1.0) - pp, unitDir, stretch, lob); sumC += i * wi; wSum += wi;
                float wj = lanczos2Weight(vec2( 0.0,  1.0) - pp, unitDir, stretch, lob); sumC += j * wj; wSum += wj;
                float wk = lanczos2Weight(vec2( 1.0,  1.0) - pp, unitDir, stretch, lob); sumC += k * wk; wSum += wk;
                float wl = lanczos2Weight(vec2( 2.0,  1.0) - pp, unitDir, stretch, lob); sumC += l * wl; wSum += wl;
                float wn = lanczos2Weight(vec2( 0.0,  2.0) - pp, unitDir, stretch, lob); sumC += n * wn; wSum += wn;
                float wo = lanczos2Weight(vec2( 1.0,  2.0) - pp, unitDir, stretch, lob); sumC += o * wo; wSum += wo;

                vec3 min4 = min(min(f, g), min(j, k));
                vec3 max4 = max(max(f, g), max(j, k));
                vec3 color = clamp(sumC / max(wSum, 1e-5), min4, max4);
                fragColor = vec4(clamp(color, 0.0, 1.0), 1.0);
            }
            """;

    public static final String RCAS_FRAG = """
            #version 330 core
            in vec2 vUv;
            out vec4 fragColor;

            uniform sampler2D uSrcTex;
            uniform ivec2 uTexSize;
            uniform float uSharpness;

            float luma(vec3 c) {
                return 0.299 * c.r + 0.587 * c.g + 0.114 * c.b;
            }

            void main() {
                ivec2 maxCoord = max(uTexSize - ivec2(1), ivec2(0));
                ivec2 sp = clamp(ivec2(gl_FragCoord.xy), ivec2(0), maxCoord);

                vec3 b = texelFetch(uSrcTex, clamp(sp + ivec2( 0, -1), ivec2(0), maxCoord), 0).rgb;
                vec3 d = texelFetch(uSrcTex, clamp(sp + ivec2(-1,  0), ivec2(0), maxCoord), 0).rgb;
                vec3 e = texelFetch(uSrcTex, sp, 0).rgb;
                vec3 f = texelFetch(uSrcTex, clamp(sp + ivec2( 1,  0), ivec2(0), maxCoord), 0).rgb;
                vec3 h = texelFetch(uSrcTex, clamp(sp + ivec2( 0,  1), ivec2(0), maxCoord), 0).rgb;

                float bL = luma(b), dL = luma(d), eL = luma(e), fL = luma(f), hL = luma(h);

                // Subtle noise suppression (suppresses high-frequency dithering/grain)
                float nz = 0.25 * (bL + dL + fL + hL) - eL;
                float rangeL = max(max(max(bL, dL), max(fL, hL)), eL) - min(min(min(bL, dL), min(fL, hL)), eL);
                float nzWeight = 1.0 - clamp(abs(nz) / max(rangeL, 1e-4), 0.0, 1.0);

                vec3 mn4 = min(min(b, d), min(f, h));
                vec3 mx4 = max(max(b, d), max(f, h));

                vec3 mn = min(mn4, e);
                vec3 mx = max(mx4, e);

                // Compute conservative negative lobe weight capped so (1 - 4 * lobe) >= 0.25
                vec3 hitMin = min(mn4, e) / max(4.0 * mx4, vec3(1e-4));
                vec3 hitMax = (vec3(1.0) - max(mx4, e)) / min(4.0 * mn4 - vec3(4.0), vec3(-1e-4));
                vec3 lobe3 = max(-hitMin, hitMax);
                float peak = max(max(lobe3.r, lobe3.g), lobe3.b);
                float limit = 0.1875 * clamp(uSharpness, 0.0, 1.0) * (0.5 + 0.5 * nzWeight);
                float lobe = clamp(-peak, 0.0, limit);

                float denom = max(1.0 - 4.0 * lobe, 0.25);
                vec3 res = (e - lobe * (b + d + f + h)) / denom;
                res = clamp(res, mn, mx);
                fragColor = vec4(clamp(res, 0.0, 1.0), 1.0);
            }
            """;

    public static int compileProgram(String vertSrc, String fragSrc) {
        int vs = 0;
        int fs = 0;
        int prog = 0;
        try {
            vs = compileShader(GL20.GL_VERTEX_SHADER, vertSrc);
            fs = compileShader(GL20.GL_FRAGMENT_SHADER, fragSrc);
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vs);
            GL20.glAttachShader(prog, fs);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                String log = GL20.glGetProgramInfoLog(prog);
                throw new IllegalStateException("WorldUpscaler shader link failed: " + log);
            }
            int linkedProgram = prog;
            prog = 0;
            return linkedProgram;
        } finally {
            if (vs != 0) GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
            if (prog != 0) GL20.glDeleteProgram(prog);
        }
    }

    private static int compileShader(int type, String src) {
        int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(sh);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException("WorldUpscaler shader compile failed: " + log);
        }
        return sh;
    }
}
