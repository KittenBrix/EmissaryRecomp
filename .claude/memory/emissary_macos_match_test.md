---
name: emissary-macos-match-test
description: Recipe to render a Brawl match on this Intel Mac from an EmissaryRecomp worktree build (pad script that reaches Battlefield)
metadata:
  type: reference
---

This Mac is Intel x86_64. tools/build.py has no osx-x64 .NET hash, so copy `~/Desktop/code/emissaryrecomp/build/macos/dotnet` into the new build dir first. Build with `--brawl-online=lock --brawl-online-dir ~/Desktop/code/emissaryrecomp/build/brawl-online`. The standalone build fails to link.

Each build resets `build/<dir>/native/UserData/Config.toml` dvd_root to the disc folder. Set it back to `/Users/brix/Desktop/Super Smash Bros. Brawl (USA) (Rev 2).iso`. Outlines are under `[video]`: `outlines`, `outline_3ds_profile`.

Pad script that reaches a match (about 9 min per run). Port 1 only counts as connected while a button is held, so the long Y hold keeps P1 joined on the character select:
`scStrap+300:A;scBoot+90:A;scBoot+180:A;scTitle+50:A;muMenuMain+60:A;muMenuMain+150:A;muMenuMain+260:A;scSelctCharacter+100:Y:3000;scSelctCharacter+200:A;scSelctCharacter+240:SRIGHT:30;scSelctCharacter+290:A;scSelctCharacter+330:SUP:50;scSelctCharacter+390:SLEFT:25;scSelctCharacter+430:A;scSelctCharacter+520:START:10;scSelctCharacter+600:START:10;scSelStage+110:A;scMelee+500:SHOT;scMelee+710:EXIT`

Run it with `BRAWL_QUICK_MATCH="0x01:0x00,0x02"` (Battlefield, Mario vs Link) and `MKW_EXIT_AFTER_SECONDS=580`. Shots save as `shot_<item>.bmp` in the working directory. One run of 4 froze on the stage-select fade, so rerun before blaming the code.

A scene-relative hold doesn't stop when the scene changes: `scSelctCharacter+100:Y:3000` held Y through the whole match, so the pause camera got X and Y (zoom in and out) together and ignored both. Keep that hold at `Y:520`.

Pause camera (GameCube layout, as its help panel shows): X zooms in, Y zooms out, B hides the help, and the stick rotates around the pausing fighter. A one-fighter match with no time limit needs a test-only hook. A copy, never committed, was at scratchpad `solo-match-test-hook.patch` (BRAWL_SOLO_MATCH=STAGE:CHAR); rewrite it if the scratchpad is gone. Working tail: `scMelee+300:START;scMelee+400:B;scMelee+430:X:90;scMelee+540:SHOT;scMelee+560:SLEFT:120;scMelee+700:SHOT;scMelee+720:SRIGHT:240;scMelee+980:SHOT;scMelee+1000:EXIT`. Use `scBoot*90:A` and `scTitle*60:A` on a fresh save.
