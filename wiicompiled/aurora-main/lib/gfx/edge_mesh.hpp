#pragma once

#include <absl/container/flat_hash_map.h>
#include <algorithm>
#include <array>
#include <bit>
#include <cmath>
#include <cstdint>
#include <vector>

namespace aurora::gfx::outline {
struct EdgeVertex {
  std::array<float, 3> position;
  std::array<float, 3> normal;
  uint32_t binding;
};

// Positions weld only within the same skin binding. UV and lighting-normal seams are not mesh boundaries.
class EdgeMesh {
  using Key = std::array<uint32_t, 4>;
  struct Node {
    std::array<double, 3> sum{};
    bool boundary = false;
    bool seam = false;
    std::array<float, 3> normal{};
    std::vector<std::array<float, 3>> sourceNormals;
  };
  absl::flat_hash_map<Key, uint32_t> welded_;
  absl::flat_hash_map<uint64_t, uint32_t> edges_;
  std::vector<EdgeVertex> vertices_;
  std::vector<uint32_t> nodes_;
  std::vector<Node> normals_;

  static Key key(const EdgeVertex& v) {
    return {std::bit_cast<uint32_t>(v.position[0] == 0.f ? 0.f : v.position[0]),
            std::bit_cast<uint32_t>(v.position[1] == 0.f ? 0.f : v.position[1]),
            std::bit_cast<uint32_t>(v.position[2] == 0.f ? 0.f : v.position[2]), v.binding};
  }
  static std::array<float, 3> quantize(const std::array<double, 3>& n) {
    std::array<float, 3> out;
    for (unsigned i = 0; i < 3; ++i)
      out[i] = static_cast<float>(std::trunc(std::clamp(n[i], -1.0, 1.0) * 127.0)) / 127.f;
    return out;
  }

public:
  size_t memory_bytes() const {
    return welded_.capacity() * (sizeof(Key) + sizeof(uint32_t) + 1) + normals_.capacity() * sizeof(Node) + 64;
  }
  uint32_t add_vertex(const EdgeVertex& v) {
    const auto [it, inserted] = welded_.try_emplace(key(v), static_cast<uint32_t>(normals_.size()));
    if (inserted)
      normals_.emplace_back();
    auto& sourceNormals = normals_[it->second].sourceNormals;
    const auto normal = quantize({v.normal[0], v.normal[1], v.normal[2]});
    // Lighting-normal splits must not split the inflated position. Count each
    // distinct direction once, independently of display-list duplication.
    if (std::find(sourceNormals.begin(), sourceNormals.end(), normal) == sourceNormals.end())
      sourceNormals.push_back(normal);
    nodes_.push_back(it->second);
    vertices_.push_back(v);
    return static_cast<uint32_t>(vertices_.size() - 1);
  }
  void add_triangle(uint32_t a, uint32_t b, uint32_t c) {
    const std::array<uint32_t, 3> ids{nodes_[a], nodes_[b], nodes_[c]};
    if (ids[0] == ids[1] || ids[1] == ids[2] || ids[2] == ids[0])
      return;
    const auto& p = vertices_[a].position;
    const auto& q = vertices_[b].position;
    const auto& r = vertices_[c].position;
    const std::array<double, 3> u{double(q[0]) - p[0], double(q[1]) - p[1], double(q[2]) - p[2]};
    const std::array<double, 3> v{double(r[0]) - p[0], double(r[1]) - p[1], double(r[2]) - p[2]};
    std::array<double, 3> n{u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0]};
    const double length = std::sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]);
    if (length <= 1e-12)
      return;
    for (unsigned j = 0; j < 3; ++j) {
      for (unsigned k = 0; k < 3; ++k)
        normals_[ids[j]].sum[k] += n[k] / length;
      const uint32_t x = std::min(ids[j], ids[(j + 1) % 3]);
      const uint32_t y = std::max(ids[j], ids[(j + 1) % 3]);
      ++edges_[(uint64_t{x} << 32) | y];
    }
  }
  void finish() {
    for (const auto& [edge, count] : edges_)
      if (count == 1) {
        normals_[edge >> 32].boundary = true;
        normals_[uint32_t(edge)].boundary = true;
      }
    for (auto& node : normals_) {
      const auto& n = node.sum;
      const double length = std::sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2]);
      if (node.boundary && length > 1e-12)
        node.normal = quantize({n[0] / length, n[1] / length, n[2] / length});
      else
        node.boundary = false;
      if (!node.boundary && node.sourceNormals.size() > 1) {
        std::array<double, 3> sourceSum{};
        for (const auto& source : node.sourceNormals)
          for (unsigned k = 0; k < 3; ++k)
            sourceSum[k] += source[k];
        const double sourceLength =
            std::sqrt(sourceSum[0] * sourceSum[0] + sourceSum[1] * sourceSum[1] + sourceSum[2] * sourceSum[2]);
        if (sourceLength > 1e-12) {
          node.normal =
              quantize({sourceSum[0] / sourceLength, sourceSum[1] / sourceLength, sourceSum[2] / sourceLength});
          node.seam = true;
        }
      }
      std::vector<std::array<float, 3>>{}.swap(node.sourceNormals);
    }
    std::vector<EdgeVertex>{}.swap(vertices_);
    std::vector<uint32_t>{}.swap(nodes_);
    edges_ = {};
  }
  std::array<float, 3> normal(const EdgeVertex& v, bool reconstruct = true) const {
    if (reconstruct)
      if (const auto it = welded_.find(key(v)); it != welded_.end()) {
        const auto& node = normals_[it->second];
        if (node.boundary || node.seam)
          return node.normal;
      }
    std::array<float, 3> out;
    for (unsigned i = 0; i < 3; ++i)
      out[i] = std::trunc(std::clamp(v.normal[i], -1.f, 1.f) * 127.f) / 127.f;
    return out;
  }
};
} // namespace aurora::gfx::outline
