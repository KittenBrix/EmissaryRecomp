// __cvt_fp2unsigned (0x803F11F8, the Metrowerks runtime's double -> uint32 conversion: r3 = (u32)f1) with the FPRs it
// loads put back afterwards.
//
// The original loads its three constants with lfd f0/f3/f4 (0.0, 2^32, 2^31) and builds the converted word in f2 (fmr or
// fsub, fctiwz). On a Wii those double-precision writes set ps0 only: ps1 of f0, f2, f3 and f4 keeps what the caller
// had there. The translated code holds an FPR as one double, so after its writes ps1 reads as the constant too. Compiled
// callers never look (the registers are volatile), but REX's code does. Its HUD percent loop (sora_melee 0x80861E08)
// calls this helper and then the fighter's percent setter 0x809E2658, whose code patch (body 0x80560840) adds
// ps_merge11 f4 to the percent: 0.0 on a Wii, 2^31 here, so 0% drew as 994.7% and every other percent ended in 4.7
// (Brawl Online bug report #644). The native runs the translated body for everything it does (r3, r4, the CR fields,
// the stack word) and then puts f0, f2, f3 and f4 back as they were on entry: each keeps its ps1 as on a Wii. Their
// ps0 then holds the caller's value rather than the constant, which no code reads (a caller that uses one loads it
// first). r3 is the translated body's, so the result is the same on every machine.

#include "abi_bridge.h"
#include "ppc_runtime.h"

extern "C" void func_803F11F8_body(CpuContext* ctx);

MKW_NATIVE_BODY(0x803F11F8u, Native_cvt_fp2unsigned_KeepFprs);

extern "C" void Native_cvt_fp2unsigned_KeepFprs(CpuContext* ctx) {
    const PPC_FPR f0 = ctx->fpr[0], f2 = ctx->fpr[2], f3 = ctx->fpr[3], f4 = ctx->fpr[4];
    func_803F11F8_body(ctx);
    ctx->fpr[0] = f0;
    ctx->fpr[2] = f2;
    ctx->fpr[3] = f3;
    ctx->fpr[4] = f4;
}
