# DIAG (iOS only, temporary; extern/CMakeLists.txt): logs each ImGui texture the SDL_GPU backend makes and releases
# (the font atlas: its ImGui id, size and GPU handle), for an iPad 9 that shows the atlas where Emissary's menu images
# draw (lib/imgui.cpp's DIAG lines log the handle each draw binds). Run in imgui's source directory; each change is
# made only where it is not made yet. Remove with lib/imgui.cpp's DIAG code (a kept build folder then needs imgui
# fetched again: delete its _deps/imgui-src).
set(file backends/imgui_impl_sdlgpu3.cpp)
file(READ "${file}" text)
string(FIND "${text}" "aurora DIAG" done)
if (NOT done EQUAL -1)
  return()
endif ()

set(include "#include \"imgui_impl_sdlgpu3_shaders.h\"\n")
set(destroy "        SDL_ReleaseGPUTexture(bd->InitInfo.Device, raw_tex);\n")
set(create "        tex->SetTexID((ImTextureID)(intptr_t)raw_tex);\n")
foreach (anchor include destroy create)
  string(FIND "${text}" "${${anchor}}" at)
  if (at EQUAL -1)
    message(FATAL_ERROR "imgui-sdlgpu3-diag.cmake: ${anchor} not found in ${file}")
  endif ()
endforeach ()
string(REPLACE "${include}" "${include}#include <SDL3/SDL_log.h> // aurora DIAG\n" text "${text}")
string(REPLACE "${destroy}" "    {\n        SDL_LogWarn(SDL_LOG_CATEGORY_APPLICATION, \"DIAG atlas uid %d %dx%d destroyed: handle %p\", tex->UniqueID, tex->Width, tex->Height, (void*)raw_tex);\n${destroy}    }\n" text "${text}")
string(REPLACE "${create}" "${create}        SDL_LogWarn(SDL_LOG_CATEGORY_APPLICATION, \"DIAG atlas uid %d %dx%d created: handle %p\", tex->UniqueID, tex->Width, tex->Height, (void*)raw_tex);\n" text "${text}")
file(WRITE "${file}" "${text}")
