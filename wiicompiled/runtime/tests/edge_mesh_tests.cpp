#include "gfx/edge_mesh.hpp"

#include <cstdio>
#include <stdexcept>

namespace {
using aurora::gfx::outline::EdgeMesh;
using aurora::gfx::outline::EdgeVertex;
void require(bool ok, const char* message) {
    if (!ok)
        throw std::runtime_error(message);
}
EdgeVertex vertex(float x, float y, uint32_t binding = 7) { return {{x, y, 0}, {.5f, -.25f, .8f}, binding}; }
void seam_test(bool separateBinding) {
    EdgeMesh mesh;
    const std::array<std::array<float, 2>, 4> corners{{{-1, -1}, {1, -1}, {1, 1}, {-1, 1}}};
    // Four separately indexed strips meet at a center with identical position and skinning.
    for (unsigned i = 0; i < 4; ++i) {
        const auto a = mesh.add_vertex(vertex(0, 0, separateBinding && i == 3 ? 8 : 7));
        const auto b = mesh.add_vertex(vertex(corners[i][0], corners[i][1]));
        const auto c = mesh.add_vertex(vertex(corners[(i + 1) % 4][0], corners[(i + 1) % 4][1]));
        mesh.add_triangle(a, b, c);
    }
    mesh.finish();
    const auto center = mesh.normal(vertex(0, 0));
    if (separateBinding)
        require(center == std::array<float, 3>{0, 0, 1}, "different skin bindings welded");
    else
        require(center == std::array<float, 3>{63.f / 127.f, -31.f / 127.f, 101.f / 127.f},
                "strip seams became mesh boundaries");
    require(mesh.normal(vertex(-1, -1)) == std::array<float, 3>{0, 0, 1}, "open boundary normal was not reconstructed");
    require(mesh.normal(vertex(-1, -1), false) == std::array<float, 3>{63.f / 127.f, -31.f / 127.f, 101.f / 127.f},
            "plain normal policy changed source normal");
}
void closed_hard_normal_seam_test() {
    EdgeMesh mesh;
    const std::array<std::array<float, 3>, 4> p{{{0, 0, 0}, {1, 0, 0}, {0, 1, 0}, {0, 0, 1}}};
    const std::array<std::array<unsigned, 3>, 4> faces{{{0, 2, 1}, {0, 1, 3}, {0, 3, 2}, {1, 2, 3}}};
    const std::array<std::array<float, 3>, 4> n{{{0, 0, -1}, {0, -1, 0}, {-1, 0, 0}, {.57735f, .57735f, .57735f}}};
    // Closed geometry with a hard lighting-normal split on every face. The
    // three copies of the origin must still extrude to the same hull vertex.
    for (unsigned f = 0; f < faces.size(); ++f) {
        std::array<uint32_t, 3> ids;
        for (unsigned i = 0; i < 3; ++i)
            ids[i] = mesh.add_vertex({p[faces[f][i]], n[f], 7});
        mesh.add_triangle(ids[0], ids[1], ids[2]);
    }
    mesh.finish();
    const auto first = mesh.normal({p[0], n[0], 7});
    require(first == mesh.normal({p[0], n[1], 7}) && first == mesh.normal({p[0], n[2], 7}),
            "closed lighting-normal seam ripped the extruded outline surface");
    require(first[0] < 0 && first[1] < 0 && first[2] < 0, "closed seam lost its outward direction");
    require(mesh.normal({p[0], n[0], 7}, false) == n[0], "plain normal policy changed source normal");
}
} // namespace
int main() {
    try {
        seam_test(false);
        seam_test(true);
        closed_hard_normal_seam_test();
        EdgeMesh mesh;
        auto v = vertex(-0.f, 0.f);
        const auto i = mesh.add_vertex(v);
        mesh.add_triangle(i, i, i);
        mesh.finish();
        require(mesh.normal(v) == std::array<float, 3>{63.f / 127.f, -31.f / 127.f, 101.f / 127.f},
                "degenerate triangle changed normal");
        std::puts("Edge topology preserves strip seams and skin bindings; signed-byte conversion truncates");
    } catch (const std::exception& e) {
        std::fprintf(stderr, "%s\n", e.what());
        return 1;
    }
}
