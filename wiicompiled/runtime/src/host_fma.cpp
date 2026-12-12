// fma and fmaf for the x86-64 engines built without the FMA instruction (engine_usa_v2.dll): every fused multiply-add
// of the translated code, the run-time compiler's helpers and the natives (std::fma, std::fmaf, the per-lane fmaf of the
// paired-single ops, __builtin_elementwise_fma) is a call to these two functions in such a build. The C library's
// (UCRT's ucrtbase.dll) use the instruction when the processor has it, but on a processor without it they compute the
// product and the sum with two roundings: about 1 result in 20 is 1 ulp off, so an older PC's game left a Dolphin's (or
// another EmissaryRecomp's) within seconds (Brawl Online bug report #617). Defined here, the engine's calls never reach
// the C library's, and the results are the instruction's on every processor: one rounding of the exact a*b+c in the
// current rounding mode, MXCSR.DAZ flushing subnormal inputs and MXCSR.FTZ subnormal results as the instruction does.
//
// Fast paths, all of them exact: a float product is exact in double, so fmaf is one double add rounded to odd (Boldo and
// Melquiond) and converted; a double product with at most 53 significant bits together is exact, so fma is x*y + z. The
// rest (a double product with more bits) adds the exact 106-bit product and z in 128-bit integers and rounds once.

#include <cstdint>
#include <cstring>

#if defined(__x86_64__) && !defined(__FMA__)
#include <xmmintrin.h>

namespace
{
constexpr uint32_t kMxcsrDaz = 1u << 6;
constexpr uint32_t kMxcsrFtz = 1u << 15;
constexpr uint32_t kMxcsrRoundShift = 13;  // RC: 0 nearest, 1 down, 2 up, 3 toward zero

inline uint64_t Bits(double d)
{
    uint64_t u;
    std::memcpy(&u, &d, sizeof(u));
    return u;
}

inline double FromBits(uint64_t u)
{
    double d;
    std::memcpy(&d, &u, sizeof(d));
    return d;
}

// A subnormal input as the instruction reads it under MXCSR.DAZ: a zero of its sign.
inline double FlushSubnormal(double d)
{
    const uint64_t u = Bits(d);
    return ((u >> 52) & 0x7FF) == 0 ? FromBits(u & (1ull << 63)) : d;
}

inline int Clz128(unsigned __int128 v)
{
    const uint64_t hi = static_cast<uint64_t>(v >> 64);
    return hi != 0 ? __builtin_clzll(hi) : 64 + __builtin_clzll(static_cast<uint64_t>(v));
}

// x*y + z for finite x and y, both nonzero, whose product is not exact in double: the exact sum in 128-bit integers,
// rounded once in MXCSR's rounding mode.
[[gnu::noinline]] double FmaExact(double x, double y, double z, uint32_t csr)
{
    const uint64_t ux = Bits(x), uy = Bits(y), uz = Bits(z);
    const auto significand = [](uint64_t u, int& e) {
        const int field = static_cast<int>((u >> 52) & 0x7FF);
        const uint64_t frac = u & ((1ull << 52) - 1);
        e = field == 0 ? -1074 : field - 1075;  // the value is significand * 2^e
        return field == 0 ? frac : frac | (1ull << 52);
    };
    int ex, ey, ez;
    const uint64_t mx = significand(ux, ex), my = significand(uy, ey), mz = significand(uz, ez);
    const bool productNegative = ((ux ^ uy) >> 63) != 0;
    const bool zNegative = (uz >> 63) != 0;

    // Both at the top of a 128-bit word, bit 124 (bits 125-127 free for the carry): the product has at most 106
    // significant bits and z 53, so the low 19 and 72 bits are zero.
    unsigned __int128 p = static_cast<unsigned __int128>(mx) * my;
    int shift = Clz128(p) - 3;
    p <<= shift;
    int ep = ex + ey - shift;

    unsigned __int128 q = 0;
    int eq = ep;
    if (mz != 0)
    {
        q = mz;
        shift = Clz128(q) - 3;
        q <<= shift;
        eq = ez - shift;
    }
    // The smaller one shifted to the larger one's exponent, the bits shifted out kept as a sticky lowest bit. A shift
    // of 2 or more leaves the sum's top bit at 123 or above, far above the sticky bit; a shift of 0 or 1 loses no bit.
    const auto align = [](unsigned __int128 v, int by) -> unsigned __int128 {
        if (by <= 0) return v;
        if (by >= 127) return v != 0 ? 1 : 0;
        const unsigned __int128 out = v & ((static_cast<unsigned __int128>(1) << by) - 1);
        return (v >> by) | (out != 0 ? 1 : 0);
    };
    int e;
    if (q == 0)
        e = ep;
    else if (ep >= eq)
    {
        q = align(q, ep - eq);
        e = ep;
    }
    else
    {
        p = align(p, eq - ep);
        e = eq;
    }

    unsigned __int128 r;
    bool negative;
    if (productNegative == zNegative)
    {
        r = p + q;
        negative = productNegative;
    }
    else if (p >= q)
    {
        r = p - q;
        negative = productNegative;
    }
    else
    {
        r = q - p;
        negative = zNegative;
    }
    const uint32_t mode = (csr >> kMxcsrRoundShift) & 3;
    if (r == 0)  // an exact zero sum of opposite signs: -0 when rounding down, +0 otherwise
        return mode == 1 ? -0.0 : 0.0;

    // r * 2^e rounded to 53 bits, or to the subnormals' fixed lowest bit 2^-1074. Under MXCSR.FTZ the instruction flushes
    // a result that is tiny after rounding to 53 bits (one that rounds up to the smallest normal number stays), so that
    // rounding is the 53-bit one too.
    const int top = 127 - Clz128(r);  // the value's leading bit is 2^(e + top)
    const bool flush = (csr & kMxcsrFtz) != 0;
    const uint64_t sign = negative ? 1ull << 63 : 0;
    const int drop = e + top >= -1022 || flush ? top - 52 : -1074 - e;  // low bits rounded away
    uint64_t m;
    if (drop <= 0)  // a cancellation left r short: exact (r has no sticky bit then)
        m = static_cast<uint64_t>(r) << -drop;
    else if (drop > 127)  // all of r below half the lowest subnormal: only the rounding mode decides
        m = (mode == 1 && negative) || (mode == 2 && !negative) ? 1 : 0;
    else
    {
        m = static_cast<uint64_t>(r >> drop);
        const unsigned __int128 rest = r & ((static_cast<unsigned __int128>(1) << drop) - 1);
        const unsigned __int128 half = static_cast<unsigned __int128>(1) << (drop - 1);
        bool up;
        switch (mode)
        {
        case 0: up = rest > half || (rest == half && (m & 1) != 0); break;
        case 1: up = negative && rest != 0; break;
        case 2: up = !negative && rest != 0; break;
        default: up = false; break;
        }
        if (up)
            ++m;
    }
    e += drop;
    if (m == (1ull << 53))  // rounded up to the next power of two
    {
        m >>= 1;
        ++e;
    }
    if (flush && e + 52 < -1022)
        return FromBits(sign);  // tiny after rounding: flushed
    // m * 2^e: a normal number when m has its bit 52, else a subnormal (e is then -1074).
    if (m < (1ull << 52))
        return FromBits(sign | m);
    const int biased = e + 52 + 1023;
    if (biased >= 2047)  // overflow: infinity, or the largest finite number when rounding toward zero or away from it
    {
        const bool toInfinity = mode == 0 || (mode == 1 && negative) || (mode == 2 && !negative);
        return FromBits(sign | (toInfinity ? 0x7FF0000000000000ull : 0x7FEFFFFFFFFFFFFFull));
    }
    return FromBits(sign | (static_cast<uint64_t>(biased) << 52) | (m & ((1ull << 52) - 1)));
}

// Significant bits of a normal double's significand (leading 1 to the last 1).
inline int SignificantBits(uint64_t u)
{
    return 53 - __builtin_ctzll((u & ((1ull << 52) - 1)) | (1ull << 52));
}
}  // namespace

extern "C" double fma(double x, double y, double z)
{
    const uint32_t csr = _mm_getcsr();
    if ((csr & kMxcsrDaz) != 0)
    {
        x = FlushSubnormal(x);
        y = FlushSubnormal(y);
        z = FlushSubnormal(z);
    }
    const uint64_t ux = Bits(x), uy = Bits(y), uz = Bits(z);
    const int fx = static_cast<int>((ux >> 52) & 0x7FF), fy = static_cast<int>((uy >> 52) & 0x7FF);
    const int fz = static_cast<int>((uz >> 52) & 0x7FF);
    // An exact product: one rounding at the add, the add's rounding mode, FTZ and NaN rules. That is a product with a
    // zero or non-finite factor (fma's own result then: an exact zero, an infinity, or a NaN), or two normal factors
    // whose significant bits fit 53 and whose product is a normal number.
    const bool xZero = (ux << 1) == 0, yZero = (uy << 1) == 0;
    if (xZero || yZero || fx == 0x7FF || fy == 0x7FF)
    {
        if (fz == 0x7FF && fx != 0x7FF && fy != 0x7FF)
            return z + z;  // a finite product and an infinite or NaN z: z (quieted)
        return x * y + z;
    }
    if (fz == 0x7FF)
        return z + z;  // finite factors: the product is finite in exact arithmetic, whatever x*y would round to
    if (fx != 0 && fy != 0)
    {
        const int exponent = fx + fy - 2046;  // the product's leading bit is 2^exponent or 2^(exponent + 1)
        if (exponent >= -1020 && exponent <= 1020 && SignificantBits(ux) + SignificantBits(uy) <= 53)
            return x * y + z;
    }
    return FmaExact(x, y, z, csr);
}

extern "C" float fmaf(float x, float y, float z)
{
    // The product of two floats is exact in double (48 bits, exponents far inside the range), and a cvtss2sd under
    // MXCSR.DAZ reads a subnormal float as zero, as the instruction does.
    const double p = static_cast<double>(x) * static_cast<double>(y);
    const double c = static_cast<double>(z);
    const double s = p + c;
    const uint32_t csr = _mm_getcsr();
    if (((csr >> kMxcsrRoundShift) & 3) != 0)
        return static_cast<float>(s);  // a directed rounding to double and then to float is that rounding of the exact sum
    // Round to nearest: the double sum rounded to odd (2Sum gives its exact error), then to float, rounds the exact sum
    // once (the double has more than 2 bits beyond the float's at every float exponent, subnormals included).
    uint64_t bits = Bits(s);
    if ((bits & 1) == 0 && ((bits >> 52) & 0x7FF) != 0x7FF)
    {
        const double cc = s - p;
        const double error = (p - (s - cc)) + (c - cc);
        if (error != 0.0)
        {
            // s is the even neighbor: step to the odd one on the exact sum's side
            bits += (error > 0.0) == (s > 0.0) ? 1 : -1;
            return static_cast<float>(FromBits(bits));
        }
    }
    return static_cast<float>(s);
}
#endif
