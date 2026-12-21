# FetchContent PATCH_COMMAND for imgui v1.92.2b (run in its source directory): the SDL_GPU backend's
# ImGui_ImplSDLGPU3_DestroyDeviceObjects() releases the texture transfer buffer and sets it to null but keeps
# TexTransferBufferSize, so after aurora recreates the device objects (a display scale change: the window moved
# to a monitor of another DPI, or Windows reporting scale 0) the next texture upload (the font atlas, made again)
# found the size big enough, mapped the null buffer and memcpy'd into address 0: aurora's render thread crashed
# (seen in Brawl Online's room tests, 0xc0000005 in ucrtbase memcpy under ImGui_ImplSDLGPU3_UpdateTexture).
# The size goes with the buffer now, and an upload whose buffer cannot be mapped waits for the next frame.
# Also run at every configure (extern/CMakeLists.txt): a build folder kept from before a change here (CI caches
# one) has imgui's source already fetched and patched, and FetchContent does not patch it again. So each change
# is made only where it is not made yet.
set(file backends/imgui_impl_sdlgpu3.cpp)
file(READ "${file}" text)
string(FIND "${text}" "aurora: the size goes with the buffer" done_transfer)
if (done_transfer EQUAL -1)

set(release "if (bd->TexTransferBuffer)  { SDL_ReleaseGPUTransferBuffer(v->Device, bd->TexTransferBuffer); bd->TexTransferBuffer = nullptr; }")
string(FIND "${text}" "${release}" at)
if (at EQUAL -1)
  message(FATAL_ERROR "imgui-sdlgpu3-transfer-buffer.cmake: DestroyDeviceObjects' release not found in ${file}")
endif ()
string(REPLACE "${release}" "${release}\n    bd->TexTransferBufferSize = 0; // aurora: the size goes with the buffer" text "${text}")

set(map "void* texture_ptr = SDL_MapGPUTransferBuffer(v->Device, bd->TexTransferBuffer, true);")
string(FIND "${text}" "${map}" at)
if (at EQUAL -1)
  message(FATAL_ERROR "imgui-sdlgpu3-transfer-buffer.cmake: UpdateTexture's map not found in ${file}")
endif ()
string(REPLACE "${map}" "${map}\n            if (texture_ptr == nullptr) return; // aurora: nothing mapped: upload next frame" text "${text}")

file(WRITE "${file}" "${text}")
endif ()

# The backend's Metal shaders: imgui_impl_sdlgpu3_shaders.h picks the macOS metallib under `#if TARGET_OS_MAC`,
# which is 1 on every Apple platform, iOS included, so iOS got the macOS pair and never the iOS one after
# `#elif TARGET_OS_IPHONE`. iOS 26 loads the macOS library; iOS 17 refuses it ("This library format is not
# supported on this platform"), both shaders came back null and the game crashed at its first ImGui frame
# (Brawl Online bug reports #911 and #926: iPad 9th generation, A13, iPadOS 17.6.1). TARGET_OS_OSX is macOS only.
set(file backends/imgui_impl_sdlgpu3_shaders.h)
file(READ "${file}" text)
string(FIND "${text}" "aurora: TARGET_OS_MAC is 1 on iOS too" done_shaders)
if (done_shaders EQUAL -1)
  set(mac "#if TARGET_OS_MAC\n")
  string(FIND "${text}" "${mac}" at)
  if (at EQUAL -1)
    message(FATAL_ERROR "imgui-sdlgpu3-transfer-buffer.cmake: the macOS metallib's #if TARGET_OS_MAC not found in ${file}")
  endif ()
  string(REPLACE "${mac}" "#if TARGET_OS_OSX // aurora: TARGET_OS_MAC is 1 on iOS too\n" text "${text}")
  file(WRITE "${file}" "${text}")
endif ()
