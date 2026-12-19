#pragma once

#include <cstdio>
#include <filesystem>
#include <string>
#include <string_view>

/**
 * Narrow path strings crossing the aurora boundary are UTF-8. path::string() and the
 * char path constructor go through the ANSI codepage on Windows, so they must not be
 * used for anything the host handed us or hands back to SDL or ImGui.
 */
inline std::string fs_path_to_string(const std::filesystem::path& path) {
  const auto u8str = path.u8string();
  return { reinterpret_cast<const char*>(u8str.c_str()), u8str.size() };
}

inline std::filesystem::path fs_path_from_string(std::string_view utf8) {
  return std::filesystem::path(std::u8string(utf8.begin(), utf8.end()));
}

/**
 * std::fopen of a UTF-8 path. std::fopen itself reads the ANSI codepage on Windows: the pipeline
 * and shader caches under a Windows user folder named with a letter outside ASCII were never
 * opened, so every start built every pipeline again (Brawl Online bug report #641).
 * Null when the path is no UTF-8.
 */
inline std::FILE* fs_fopen(std::string_view utf8, const char* mode) {
#ifdef _WIN32
  std::filesystem::path path;
  try {
    path = fs_path_from_string(utf8);
  } catch (const std::exception&) {
    return nullptr;
  }
  std::wstring wideMode;
  for (const char* m = mode; *m != '\0'; ++m) {
    wideMode.push_back(static_cast<wchar_t>(static_cast<unsigned char>(*m)));
  }
  return _wfopen(path.c_str(), wideMode.c_str());
#else
  return std::fopen(std::string(utf8).c_str(), mode);
#endif
}
