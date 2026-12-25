// SPDX-License-Identifier: MIT
//
// Brawl Online for Android: block-compressed textures (BC1, BC2, BC3, BC7, as PC texture packs have them) to RGBA8 on
// the CPU, for a GPU that can't read them, as many phones' can't.
//
// After bcdec by Sergii Kudlai (https://github.com/iOrange/bcdec), MIT License / public domain, by way of bcdec_rs by
// ScanMountGoat (MIT License).

#pragma once

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace BlockDecode
{
enum class Format
{
  BC1,
  BC2,
  BC3,
  BC7,
};

inline constexpr size_t BytesPerBlock(Format format)
{
  return format == Format::BC1 ? 8 : 16;
}

namespace detail
{
// A block's 16 texels, 4 bytes each.
using Texels = uint8_t[64];

inline uint64_t Read64(const uint8_t* in)
{
  uint64_t v = 0;
  for (int i = 0; i < 8; ++i)
    v |= uint64_t(in[i]) << (8 * i);
  return v;
}

inline void ColorBlock(const uint8_t* in, Texels& out, bool only_opaque)
{
  const uint32_t c0 = in[0] | in[1] << 8;
  const uint32_t c1 = in[2] | in[3] << 8;
  const uint32_t r0 = c0 >> 11, g0 = c0 >> 5 & 0x3f, b0 = c0 & 0x1f;
  const uint32_t r1 = c1 >> 11, g1 = c1 >> 5 & 0x3f, b1 = c1 & 0x1f;
  uint8_t colors[4][4];
  const auto set = [&colors](int i, uint32_t r, uint32_t g, uint32_t b, uint8_t a) {
    colors[i][0] = uint8_t(r);
    colors[i][1] = uint8_t(g);
    colors[i][2] = uint8_t(b);
    colors[i][3] = a;
  };
  set(0, (r0 * 527 + 23) >> 6, (g0 * 259 + 33) >> 6, (b0 * 527 + 23) >> 6, 255);
  set(1, (r1 * 527 + 23) >> 6, (g1 * 259 + 33) >> 6, (b1 * 527 + 23) >> 6, 255);
  if (c0 > c1 || only_opaque)
  {
    set(2, ((2 * r0 + r1) * 351 + 61) >> 7, ((2 * g0 + g1) * 2763 + 1039) >> 11,
        ((2 * b0 + b1) * 351 + 61) >> 7, 255);
    set(3, ((r0 + 2 * r1) * 351 + 61) >> 7, ((g0 + 2 * g1) * 2763 + 1039) >> 11,
        ((b0 + 2 * b1) * 351 + 61) >> 7, 255);
  }
  else
  {
    set(2, ((r0 + r1) * 1053 + 125) >> 8, ((g0 + g1) * 4145 + 1019) >> 11,
        ((b0 + b1) * 1053 + 125) >> 8, 255);
    set(3, 0, 0, 0, 0);
  }
  uint32_t indices = uint32_t(Read64(in) >> 32);
  for (int i = 0; i < 16; ++i, indices >>= 2)
    std::memcpy(out + 4 * i, colors[indices & 3], 4);
}

inline void SharpAlpha(const uint8_t* in, Texels& out)
{
  for (int i = 0; i < 16; ++i)
    out[4 * i + 3] = uint8_t((in[i / 2] >> (4 * (i & 1)) & 15) * 17);
}

inline void SmoothAlpha(const uint8_t* in, Texels& out)
{
  uint32_t alpha[8] = {in[0], in[1]};
  if (alpha[0] > alpha[1])
  {
    for (uint32_t i = 1; i < 7; ++i)
      alpha[i + 1] = ((7 - i) * alpha[0] + i * alpha[1] + 1) / 7;
  }
  else
  {
    for (uint32_t i = 1; i < 5; ++i)
      alpha[i + 1] = ((5 - i) * alpha[0] + i * alpha[1] + 1) / 5;
    alpha[6] = 0;
    alpha[7] = 255;
  }
  uint64_t indices = Read64(in) >> 16;
  for (int i = 0; i < 16; ++i, indices >>= 3)
    out[4 * i + 3] = uint8_t(alpha[indices & 7]);
}

struct Bits
{
  uint64_t low;
  uint64_t high;

  // `count`: 0 to 8.
  uint32_t Read(uint32_t count)
  {
    if (count == 0)
      return 0;
    const uint32_t bits = uint32_t(low & ((1u << count) - 1));
    low = low >> count | high << (64 - count);
    high >>= count;
    return bits;
  }
};

// The shapes a block of two and of three subsets can have. 4 bits a texel, the first lowest: its subset (0-2), and 4
// for the texel whose index has a bit less.
inline constexpr uint64_t SHAPES[2][64] = {
    {
     0x5100110011001104ull, 0x5000100010001004ull, 0x5110111011101114ull, 0x5110110011001004ull,
     0x5100100010000004ull, 0x5111111011101104ull, 0x5111111011001004ull, 0x5110110010000004ull,
     0x5100100000000004ull, 0x5111111111101104ull, 0x5111111010000004ull, 0x5110100000000004ull,
     0x5111111111101004ull, 0x5111111100000004ull, 0x5111111111110004ull, 0x5111000000000004ull,
     0x5111011100010004ull, 0x0000000010001514ull, 0x0111000500000004ull, 0x0000100011001514ull,
     0x0000000010001504ull, 0x0111001500010004ull, 0x0011000500000004ull, 0x5000110011001114ull,
     0x0000100010001504ull, 0x0011000500010004ull, 0x0110011001100514ull, 0x0011011001101504ull,
     0x0001011511101004ull, 0x0000111511110004ull, 0x0111000110001514ull, 0x0011100110011504ull,
     0x5010101010101014ull, 0x5111000011110004ull, 0x0101101005011014ull, 0x0011001511001104ull,
     0x0011110000111504ull, 0x0101010510101014ull, 0x5001011010010114ull, 0x5010010101011014ull,
     0x0111001111001514ull, 0x0001001511001004ull, 0x0011001001001504ull, 0x0011101111011504ull,
     0x0110100110010514ull, 0x5100001100111104ull, 0x5001100101100114ull, 0x0000011005100004ull,
     0x0000001005110014ull, 0x0000010011100504ull, 0x0100111005000004ull, 0x0010011500100004ull,
     0x5100100100110114ull, 0x5001001101101104ull, 0x0011100111000514ull, 0x0110001110011504ull,
     0x5001001100110114ull, 0x5001110011000114ull, 0x5000000101111114ull, 0x5110011100011004ull,
     0x5100110011110004ull, 0x0000111111001504ull, 0x0111011101000504ull, 0x5110111000100014ull,
    },
    {
     0x6222122011005104ull, 0x1222112611005004ull, 0x5122112610020004ull, 0x5110110022006224ull,
     0x6211221500000004ull, 0x6200220011005104ull, 0x5111111122006204ull, 0x5122112611001104ull,
     0x6222111500000004ull, 0x6222111511110004ull, 0x6222222215110004ull, 0x6100210025002104ull,
     0x6110211025102114ull, 0x6210221022502214ull, 0x6221221121105104ull, 0x0222002610025104ull,
     0x6211211011005004ull, 0x0022100611005114ull, 0x6211221522110004ull, 0x5111220022006204ull,
     0x6220222011105114ull, 0x1222122610005004ull, 0x6210221015000004ull, 0x0122052600110004ull,
     0x0000110022506214ull, 0x6222221521002104ull, 0x0110122516210114ull, 0x1221162105100004ull,
     0x6200201520112204ull, 0x6222200201500114ull, 0x5100261022101104ull, 0x5222112600020004ull,
     0x6221221520000004ull, 0x5100210022006224ull, 0x6220220021005104ull, 0x0210061002500214ull,
     0x0000262215110004ull, 0x0210250610210214ull, 0x0210106521020214ull, 0x5100261100221104ull,
     0x5100002226111104ull, 0x6222222210105014ull, 0x5212121600000004ull, 0x6211220022512204ull,
     0x5100220011006204ull, 0x5221022016210224ull, 0x5010222226221014ull, 0x5212121612120004ull,
     0x6222101010105014ull, 0x5110222011106224ull, 0x6111200021512004ull, 0x6112211221520004ull,
     0x6220111011502224ull, 0x6000211521112004ull, 0x6222011001500114ull, 0x6112251200000004ull,
     0x6222222201500114ull, 0x6200150011002204ull, 0x6200221522112204ull, 0x6152000000000004ull,
     0x5000200010006004ull, 0x6225222022212224ull, 0x6222222222225014ull, 0x0222102611025114ull,
    }};

inline constexpr uint8_t WEIGHTS2[] = {0, 21, 43, 64};
inline constexpr uint8_t WEIGHTS3[] = {0, 9, 18, 27, 37, 46, 55, 64};
inline constexpr uint8_t WEIGHTS4[] = {0, 4, 9, 13, 17, 21, 26, 30, 34, 38, 43, 47, 51, 55, 60, 64};

inline const uint8_t* Weights(uint32_t bits)
{
  return bits == 2 ? WEIGHTS2 : bits == 3 ? WEIGHTS3 : WEIGHTS4;
}

struct Mode
{
  uint8_t subsets, shape_bits, rotation_bits, selection_bits, color_bits, alpha_bits, own_pbits,
      shared_pbits, index_bits, index2_bits;
};

inline constexpr Mode MODES[8] = {
    {3, 4, 0, 0, 4, 0, 1, 0, 3, 0}, {2, 6, 0, 0, 6, 0, 0, 1, 3, 0}, {3, 6, 0, 0, 5, 0, 0, 0, 2, 0},
    {2, 6, 0, 0, 7, 0, 1, 0, 2, 0}, {1, 0, 2, 1, 5, 6, 0, 0, 2, 3}, {1, 0, 2, 0, 7, 8, 0, 0, 2, 2},
    {1, 0, 0, 0, 7, 7, 1, 0, 4, 0}, {2, 6, 0, 0, 5, 5, 1, 0, 2, 0}};

inline void BC7Block(const uint8_t* in, Texels& out)
{
  Bits bits{Read64(in), Read64(in + 8)};
  int number = 0;
  while (number < 8 && bits.Read(1) == 0)
    ++number;
  if (number == 8)
  {
    std::memset(out, 0, sizeof(Texels));
    return;
  }
  const Mode& mode = MODES[number];
  const uint32_t shape = bits.Read(mode.shape_bits);
  const uint32_t rotation = bits.Read(mode.rotation_bits);
  const uint32_t selection = bits.Read(mode.selection_bits);

  uint32_t ends[6][4];
  const int count = mode.subsets * 2;
  for (int c = 0; c < 4; ++c)
  {
    for (int e = 0; e < count; ++e)
      ends[e][c] = bits.Read(c < 3 ? mode.color_bits : mode.alpha_bits);
  }
  const uint32_t pbits = mode.own_pbits | mode.shared_pbits;
  if (pbits != 0)
  {
    uint32_t p[6];
    for (int e = 0; e < count; ++e)
      p[e] = mode.shared_pbits != 0 && (e & 1) != 0 ? p[e - 1] : bits.Read(1);
    for (int e = 0; e < count; ++e)
    {
      for (int c = 0; c < 4; ++c)
        ends[e][c] = ends[e][c] << 1 | p[e];
    }
  }
  for (int e = 0; e < count; ++e)
  {
    for (int c = 0; c < 4; ++c)
    {
      const uint32_t have = (c < 3 ? mode.color_bits : mode.alpha_bits) + pbits;
      const uint32_t v = ends[e][c] << (8 - have);
      ends[e][c] = v | v >> have;
    }
    if (mode.alpha_bits == 0)
      ends[e][3] = 255;
  }

  // (One subset: the first texel's index has the bit less.)
  const uint64_t subsets = mode.subsets == 1 ? 4 : SHAPES[mode.subsets - 2][shape];
  uint8_t first[16], second[16];
  for (int i = 0; i < 16; ++i)
    first[i] = uint8_t(bits.Read(mode.index_bits - uint32_t(subsets >> (4 * i + 2) & 1)));
  for (int i = 0; i < 16; ++i)
    second[i] = mode.index2_bits != 0 ? uint8_t(bits.Read(mode.index2_bits - (i == 0 ? 1 : 0))) : first[i];

  const uint8_t* const weights = Weights(mode.index_bits);
  const uint8_t* const weights2 = mode.index2_bits != 0 ? Weights(mode.index2_bits) : weights;
  for (int i = 0; i < 16; ++i)
  {
    const uint32_t* const a = ends[2 * (subsets >> (4 * i) & 3)];
    const uint32_t* const b = a + 4;
    uint32_t color = weights[first[i]], alpha = weights2[second[i]];
    if (selection != 0)
      std::swap(color, alpha);
    uint8_t* const texel = out + 4 * i;
    for (int c = 0; c < 4; ++c)
    {
      const uint32_t w = c < 3 ? color : alpha;
      texel[c] = uint8_t((a[c] * (64 - w) + b[c] * w + 32) >> 6);
    }
    if (rotation != 0)
      std::swap(texel[3], texel[rotation - 1]);
  }
}
}  // namespace detail

// `width` x `height` texels of `in`, whose rows are `blocks_per_row` blocks long, as RGBA8 in `out` (width * height * 4
// bytes). False, and `out` as it was, when `in_size` is too small.
inline bool Decode(Format format, const uint8_t* in, size_t in_size, size_t blocks_per_row,
                   uint32_t width, uint32_t height, uint8_t* out)
{
  const size_t across = (size_t(width) + 3) / 4, down = (size_t(height) + 3) / 4;
  const size_t block_size = BytesPerBlock(format);
  if (across == 0 || down == 0 || blocks_per_row < across ||
      in_size < ((down - 1) * blocks_per_row + across) * block_size)
  {
    return false;
  }
  for (size_t y = 0; y < down; ++y)
  {
    for (size_t x = 0; x < across; ++x)
    {
      const uint8_t* const block = in + (y * blocks_per_row + x) * block_size;
      detail::Texels texels;
      switch (format)
      {
      case Format::BC1:
        detail::ColorBlock(block, texels, false);
        break;
      case Format::BC2:
        detail::ColorBlock(block + 8, texels, true);
        detail::SharpAlpha(block, texels);
        break;
      case Format::BC3:
        detail::ColorBlock(block + 8, texels, true);
        detail::SmoothAlpha(block, texels);
        break;
      case Format::BC7:
        detail::BC7Block(block, texels);
        break;
      }
      const size_t w = std::min<size_t>(4, width - 4 * x), h = std::min<size_t>(4, height - 4 * y);
      for (size_t row = 0; row < h; ++row)
        std::memcpy(out + ((4 * y + row) * width + 4 * x) * 4, texels + 16 * row, 4 * w);
    }
  }
  return true;
}

// RGBA8 takes 4 to 8 times what a compressed texture does: a decoded one larger than this is halved until it isn't.
inline constexpr uint32_t LARGEST = 1024;

// Half as wide and high: each texel the average of four (colors by their alpha). Sizes that are even, or 1.
inline std::vector<uint8_t> Halved(const uint8_t* in, uint32_t width, uint32_t height)
{
  const uint32_t w = std::max(width / 2, 1u), h = std::max(height / 2, 1u);
  std::vector<uint8_t> out(size_t(w) * h * 4);
  for (uint32_t y = 0; y < h; ++y)
  {
    for (uint32_t x = 0; x < w; ++x)
    {
      uint32_t sum[3] = {}, alpha = 0;
      for (uint32_t i = 0; i < 4; ++i)
      {
        const uint32_t from_x = std::min(2 * x + (i & 1), width - 1);
        const uint32_t from_y = std::min(2 * y + (i >> 1), height - 1);
        const uint8_t* const texel = in + (size_t(from_y) * width + from_x) * 4;
        // (+1: texels that are all see-through keep their color.)
        for (int c = 0; c < 3; ++c)
          sum[c] += texel[c] * (texel[3] * 255u + 1);
        alpha += texel[3];
      }
      uint8_t* const texel = out.data() + (size_t(y) * w + x) * 4;
      const uint32_t weight = alpha * 255 + 4;
      for (int c = 0; c < 3; ++c)
        texel[c] = uint8_t((sum[c] + weight / 2) / weight);
      texel[3] = uint8_t((alpha + 2) / 4);
    }
  }
  return out;
}
}  // namespace BlockDecode
