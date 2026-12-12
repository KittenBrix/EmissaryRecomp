// gx_lighting.cpp - Lighting and Channel Control
#include "gx_internal.h"
#include "runtime_log.h"
bool SpmAuroraDlRecording();  // gx_init.cpp: material lists are recorded at map load

#include <cstdio>
#include <cstdlib>

namespace {

// GXLightObj is an opaque 64-byte guest object. The Revolution SDK leaves
// three words at the front unused, then stores the exact 13 XF light words
// loaded by GXLoadLightObjImm. Aurora's host-side GXLightObj implementation is
// compact (it starts at color), so a guest pointer must never be passed to the
// host implementation directly.
constexpr uint32_t kLightObjSize = 0x40;
constexpr uint32_t kColorOffset = 0x0c;
constexpr uint32_t kAttnAOffset = 0x10;
constexpr uint32_t kAttnKOffset = 0x1c;
constexpr uint32_t kPositionOffset = 0x28;
constexpr uint32_t kDirectionOffset = 0x34;

bool ValidateGuestLightObj(uint32_t addr, const char* operation) {
    if (addr != 0 && Memory::Contains(addr, kLightObjSize)) {
        return true;
    }
    RT_LOGF(RT_TAG_GX, "%s: invalid GXLightObj @0x%08X\n", operation, addr);
    std::fflush(stderr);
    return false;
}

// The object's 13 XF words from +0x0C (colour, cosine and distance attenuation, position, direction), host order.
constexpr uint32_t kLightWords = 13;

float LightWordFloat(const uint32_t* words, uint32_t offset) {
    float f;
    std::memcpy(&f, &words[(offset - kColorOffset) / 4], sizeof f);
    return f;
}

void InitializeHostLightFromWords(GXLightObj& host, const uint32_t* words) {
    GXInitLightColor(&host, DecodeGxColor(words[0]));
    GXInitLightAttn(
        &host,
        LightWordFloat(words, kAttnAOffset + 0),
        LightWordFloat(words, kAttnAOffset + 4),
        LightWordFloat(words, kAttnAOffset + 8),
        LightWordFloat(words, kAttnKOffset + 0),
        LightWordFloat(words, kAttnKOffset + 4),
        LightWordFloat(words, kAttnKOffset + 8));
    GXInitLightPos(
        &host,
        LightWordFloat(words, kPositionOffset + 0),
        LightWordFloat(words, kPositionOffset + 4),
        LightWordFloat(words, kPositionOffset + 8));

    // GXInitLightDir negates its arguments before storing them. The guest
    // object already contains those stored XF direction components.
    GXInitLightDir(
        &host,
        -LightWordFloat(words, kDirectionOffset + 0),
        -LightWordFloat(words, kDirectionOffset + 4),
        -LightWordFloat(words, kDirectionOffset + 8));
}

} // namespace

// ============================================================================
// Light Object Load
// ============================================================================

// The XF packet GXLoadLightObjImm writes for the guest object, built from its words: 0x10, the register word (light
// idx's 16 words at 0x600 + 0x10 * idx), three zero words, then the object's 13 words from +0x0C (colour, cosine and
// distance attenuation, position, direction) - big-endian, as in guest memory and the FIFO. The component path reads
// them into a host GXLightObj (the colour word split into bytes and packed back; the floats by their bits; the
// direction negated once here and once by GXInitLightDir) and writes them back in that order, so the bytes are the
// same; only for a light id of one bit (GXLoadLightObjImm's log2 of it is then that bit's index). Each load was 13
// guest reads, four Aurora setters and 17 FIFO writes (the count per frame is on the [vi] gx raw begins line).
static bool BuildLightPacket(const uint32_t* words, uint32_t lid, uint8_t (&packet)[69]) {
    if (lid == 0 || (lid & (lid - 1)) != 0) return false;
    const uint32_t reg = (0x600u + 0x10u * static_cast<uint32_t>(__builtin_ctz(lid))) | (0xFu << 16);
    packet[0] = 0x10;
    packet[1] = static_cast<uint8_t>(reg >> 24);
    packet[2] = static_cast<uint8_t>(reg >> 16);
    packet[3] = static_cast<uint8_t>(reg >> 8);
    packet[4] = static_cast<uint8_t>(reg);
    std::memset(packet + 5, 0, 12);
    for (uint32_t i = 0; i < kLightWords; ++i) {
        const uint32_t be = __builtin_bswap32(words[i]);
        std::memcpy(packet + 17 + 4 * i, &be, 4);
    }
    return true;
}

// The load from the object's words (host order), wherever they were read: the guest object now (GXLoadLightObjImm),
// or a native draw's recording of it, replayed on the draw worker (g3d_native.cpp Replay). The replay must not read the
// guest object: by then the game thread has moved on, and nw4r rewrites its light objects in place (G3DState's, the
// view-space positions and directions of the next model's lights) - Green Hill Zone's grass then took another model's
// light, and flickered dark (Brawl Online bug reports #609 and #615).
extern "C" void GX_HLE_LoadLightObjWords(const uint32_t* words, uint32_t lid) {
    uint8_t packet[69];
    const int mode = GxRawPacketMode();
    const bool built = mode != 0 && BuildLightPacket(words, lid, packet);
    if (built && mode == 1) {
        GxAuroraFifoWrite(packet, sizeof packet);  // this thread's FIFO (the draw worker's: its job's)
        if (!t_gxDrawWorker) ++g_gxLightPackets;
        return;
    }
    GXLightObj host{};
    InitializeHostLightFromWords(host, words);
    GXLoadLightObjImm(&host, static_cast<GXLightID>(lid));
    namespace d = aurora::gx::fifo::detail;
    if (built && !d::sInDisplayList) {  // GX_RAW_BEGIN=2: the packet against the bytes just written
        GxNoteLightPacketCheck(d::sBufferSize >= sizeof packet &&
                               std::memcmp(d::sBufferData + d::sBufferSize - sizeof packet, packet, sizeof packet) == 0);
    }
}

// Recorded with the object's words (g3dn::kRecLoadLightObj), not only its address: a deferred draw's replay loads what
// the object held when the draw was recorded.
extern "C" void GX__LoadLightObjImm_HLE(uint32_t la, uint32_t lid) {
    const bool readable = la != 0 && Memory::Contains(la, kLightObjSize);
    uint32_t g3dRecPayload[2 + kLightWords] = {la, lid};
    if (readable) g3dn::RecGuestWords(g3dRecPayload + 2, la + kColorOffset, kLightWords);
    g3dn::HleRec g3dRec(g3dn::kRecLoadLightObj, g3dRecPayload, sizeof(g3dRecPayload));
    if (g3dRec.skip) return;
    if (!ValidateGuestLightObj(la, "GXLoadLightObjImm")) return;
    GX_HLE_LoadLightObjWords(g3dRecPayload + 2, lid);
}
PPC_NATIVE_OVERRIDE_VOID(801F2418, GX__LoadLightObjImm_HLE, (uint32_t la, uint32_t lid), (la, lid));

// ============================================================================
// Channel Control
// ============================================================================

extern "C" void GX__SetChanAmbColor_HLE(uint32_t c, uint32_t cp) {
    EnsureAuroraFrameActive();
    GXColor color = DecodeGxColor(Memory::Read32(cp));
    GXSetChanAmbColor((GXChannelID)c, color);
}
PPC_NATIVE_OVERRIDE_VOID(801f2494, GX__SetChanAmbColor_HLE, (uint32_t c, uint32_t cp), (c, cp));

extern "C" void GX__SetChanMatColor_HLE(uint32_t c, uint32_t cp) {
    EnsureAuroraFrameActive();
    GXColor color = DecodeGxColor(Memory::Read32(cp));
    GXSetChanMatColor((GXChannelID)c, color);
}
PPC_NATIVE_OVERRIDE_VOID(801F256C, GX__SetChanMatColor_HLE, (uint32_t c, uint32_t cp), (c, cp));

extern "C" void GX__SetNumChans_HLE(uint32_t n) { GXSetNumChans((u8)n); }
PPC_NATIVE_OVERRIDE_VOID(801f2644, GX__SetNumChans_HLE, (uint32_t n), (n));

extern "C" void GX__SetChanCtrl_HLE(uint32_t ch, uint32_t en, uint32_t as, uint32_t ms, uint32_t lm, uint32_t df, uint32_t af) {
    GXSetChanCtrl((GXChannelID)ch, en!=0, (GXColorSrc)as, (GXColorSrc)ms, lm, (GXDiffuseFn)df, (GXAttnFn)af);
}
PPC_NATIVE_OVERRIDE_VOID(801F2668, GX__SetChanCtrl_HLE, (uint32_t ch, uint32_t en, uint32_t as, uint32_t ms, uint32_t lm, uint32_t df, uint32_t af), (ch, en, as, ms, lm, df, af));
