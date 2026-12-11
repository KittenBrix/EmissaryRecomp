// src/host_fma.cpp's fma and fmaf (this test is built without FMA, so they are the ones called) against the FMA
// instruction, bit for bit (a NaN result: NaN from both), in the four rounding modes, with and without MXCSR.FTZ/DAZ:
// random bits, game-like values, subnormals, huge values, specials, few-bit significands (fma's exact-product path),
// cancellations, sums near the rounding point and float ties. Exit 77 (skipped) on a processor without FMA.
// mkw_host_fma_tests [cases per mode]: 200000 by default; 30000000 per mode passed when it was written.
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <immintrin.h>

extern "C" double fma(double, double, double);
extern "C" float fmaf(float, float, float);

static uint64_t s = 0x9E3779B97F4A7C15ull;
static uint64_t rnd() { s ^= s << 13; s ^= s >> 7; s ^= s << 17; return s; }
static double D(uint64_t b) { double d; memcpy(&d, &b, 8); return d; }
static float F(uint32_t b) { float f; memcpy(&f, &b, 4); return f; }
static uint64_t BD(double d) { uint64_t b; memcpy(&b, &d, 8); return b; }
static uint32_t BF(float f) { uint32_t b; memcpy(&b, &f, 4); return b; }

__attribute__((target("fma"), noinline)) static float hwf(float a, float b, float c) { return _mm_cvtss_f32(_mm_fmadd_ss(_mm_set_ss(a), _mm_set_ss(b), _mm_set_ss(c))); }
__attribute__((target("fma"), noinline)) static double hwd(double a, double b, double c) { return _mm_cvtsd_f64(_mm_fmadd_sd(_mm_set_sd(a), _mm_set_sd(b), _mm_set_sd(c))); }

static double genD(int kind) {
    uint64_t sg = (rnd() & 1) << 63;
    switch (kind) {
    case 0: return D(rnd());                                                      // any bits
    case 1: return D(sg | ((uint64_t)(1013 + rnd() % 20) << 52) | (rnd() >> 12)); // game-like
    case 2: return D(sg | ((uint64_t)(1013 + rnd() % 20) << 52) | ((rnd() >> 12) & ~((1ull << 29) - 1))); // single-valued
    case 3: return D(sg | (rnd() >> 12));                                         // subnormal
    case 4: return D(sg | ((uint64_t)(rnd() % 60) << 52) | (rnd() >> 12));         // tiny normal
    case 5: return D(sg | ((uint64_t)(2000 + rnd() % 47) << 52) | (rnd() >> 12));  // huge
    case 6: { const uint64_t sp[] = {0, 0x7FF0000000000000ull, 0x7FF8000000000000ull, 0x7FF4000000000001ull, 0x0010000000000000ull, 0x7FEFFFFFFFFFFFFFull, 1, 0x3FF0000000000000ull}; return D(sg | sp[rnd() % 8]); }
    default: return D(sg | ((uint64_t)(1013 + rnd() % 20) << 52) | ((rnd() >> 12) & ~((1ull << (rnd() % 52)) - 1))); // few bits
    }
}
static float genF(int kind) {
    uint32_t sg = (uint32_t)(rnd() & 1) << 31;
    switch (kind) {
    case 0: return F((uint32_t)rnd());
    case 1: return F(sg | ((uint32_t)(117 + rnd() % 20) << 23) | ((uint32_t)rnd() & 0x7FFFFF));
    case 2: return F(sg | ((uint32_t)rnd() & 0x7FFFFF));                          // subnormal
    case 3: return F(sg | ((uint32_t)(rnd() % 30) << 23) | ((uint32_t)rnd() & 0x7FFFFF)); // tiny
    case 4: return F(sg | ((uint32_t)(220 + rnd() % 35) << 23) | ((uint32_t)rnd() & 0x7FFFFF)); // huge
    case 5: { const uint32_t sp[] = {0, 0x7F800000u, 0x7FC00000u, 0x7FA00001u, 0x00800000u, 0x7F7FFFFFu, 1, 0x3F800000u}; return F(sg | sp[rnd() % 8]); }
    default: return F(sg | ((uint32_t)(117 + rnd() % 20) << 23) | ((uint32_t)rnd() & 0x7FFFFF & ~((1u << (rnd() % 23)) - 1)));
    }
}

int main(int argc, char** argv) {
    if (!__builtin_cpu_supports("fma")) {
        printf("SKIP: this processor has no FMA instruction to compare with\n");
        return 77;
    }
    const long n = argc > 1 ? atol(argv[1]) : 200000;
    long bad = 0, total = 0;
    for (uint32_t mode = 0; mode < 4; ++mode)
        for (uint32_t flush = 0; flush < 2; ++flush) {
            const uint32_t csr = 0x1F80 | (mode << 13) | (flush ? 0x8040 : 0);
            long badd = 0, badf = 0;
            for (long i = 0; i < n; ++i) {
                double x = genD(rnd() % 8), y = genD(rnd() % 8), z;
                switch (rnd() % 4) {
                case 0: z = genD(rnd() % 8); break;
                case 1: { _mm_setcsr(0x1F80); double p = x * y; z = -p * (1 + (double)(rnd() % 5) * 0x1p-52); break; } // cancellation
                case 2: { _mm_setcsr(0x1F80); double p = x * y; z = std::ldexp(genD(1), std::ilogb(p) - 53 - (int)(rnd() % 60)); break; } // z near the rounding point
                default: { _mm_setcsr(0x1F80); double p = x * y; z = -p; break; }
                }
                float a = genF(rnd() % 7), b = genF(rnd() % 7), c;
                switch (rnd() % 4) {
                case 0: c = genF(rnd() % 7); break;
                case 1: { _mm_setcsr(0x1F80); double p = (double)a * b; c = (float)(-p); break; }
                case 2: { _mm_setcsr(0x1F80); double p = (double)a * b; c = (float)(-p + p * 0x1p-25 * ((rnd() & 1) ? 1 : -1)); break; } // ties
                default: { _mm_setcsr(0x1F80); double p = (double)a * b; c = (float)std::ldexp((double)genF(1), std::ilogb(p) - 24 - (int)(rnd() % 30)); break; }
                }
                _mm_setcsr(csr);
                volatile double vx = x, vy = y, vz = z;
                const double r1 = fma(vx, vy, vz), r2 = hwd(vx, vy, vz);
                volatile float va = a, vb = b, vc = c;
                const float q1 = fmaf(va, vb, vc), q2 = hwf(va, vb, vc);
                _mm_setcsr(0x1F80);
                if (!(std::isnan(r1) && std::isnan(r2)) && BD(r1) != BD(r2)) {
                    if (badd++ < 4) printf("  fma mode %u flush %u: %a*%a+%a: mine %a hw %a\n", mode, flush, x, y, z, r1, r2);
                }
                if (!(std::isnan(q1) && std::isnan(q2)) && BF(q1) != BF(q2)) {
                    if (badf++ < 4) printf("  fmaf mode %u flush %u: %a*%a+%a: mine %a hw %a\n", mode, flush, (double)a, (double)b, (double)c, (double)q1, (double)q2);
                }
            }
            printf("mode %u flush %u: fma %ld wrong, fmaf %ld wrong of %ld\n", mode, flush, badd, badf, n);
            bad += badd + badf;
            total += 2 * n;
        }
    printf("%s: %ld of %ld wrong\n", bad ? "FAIL" : "PASS", bad, total);
    return bad != 0;
}
