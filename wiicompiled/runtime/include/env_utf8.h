#pragma once
// An environment variable's value in UTF-8, the encoding every path in the runtime and in Brawl Online's core is in.
//
// std::getenv gives the ANSI code page's bytes on Windows. The launcher's paths (BRAWL_ONLINE_CORE, the netplay
// Dolphin's User folder, and the others) go through the player's Windows user folder, so for a user whose name has a
// letter outside ASCII they came in as bytes that are no UTF-8: the game switch's path conversion threw "locale not
// supported" at the first menu, every start (Brawl Online bug report #641: C:\Users\<A with dots>GARE).

#include <cstdlib>
#include <string>

namespace EnvUtf8 {

// Empty when the variable is not set.
inline std::string Get(const char* name) {
#ifdef _WIN32
    std::wstring wideName;
    for (const char* c = name; *c != '\0'; ++c) wideName.push_back(static_cast<wchar_t>(static_cast<unsigned char>(*c)));
    const wchar_t* value = _wgetenv(wideName.c_str());
    if (value == nullptr) return {};
    std::string out;
    for (const wchar_t* p = value; *p != L'\0'; ++p) {
        char32_t cp = static_cast<char16_t>(*p);
        if (cp >= 0xD800 && cp <= 0xDBFF && p[1] >= 0xDC00 && p[1] <= 0xDFFF) {
            cp = 0x10000 + ((cp - 0xD800) << 10) + (static_cast<char16_t>(p[1]) - 0xDC00);
            ++p;
        } else if (cp >= 0xD800 && cp <= 0xDFFF) {
            cp = 0xFFFD;  // a lone surrogate
        }
        if (cp < 0x80) {
            out.push_back(static_cast<char>(cp));
        } else if (cp < 0x800) {
            out.push_back(static_cast<char>(0xC0 | (cp >> 6)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back(static_cast<char>(0xE0 | (cp >> 12)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        } else {
            out.push_back(static_cast<char>(0xF0 | (cp >> 18)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back(static_cast<char>(0x80 | (cp & 0x3F)));
        }
    }
    return out;
#else
    const char* value = std::getenv(name);
    return value != nullptr ? std::string(value) : std::string();
#endif
}

}  // namespace EnvUtf8
