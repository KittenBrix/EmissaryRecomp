// DolphinBridge-Bridging-Header.h - exposes Dolphin's iOS config bridge (brawlonline.net/dolphin/Source/iOS/
// bridge/DolphinBridge.h, built as libdolphinbridge.dylib) to this app's Swift code. See DolphinBridgeTest.swift
// for the smoke test that calls it.
#import "DolphinBridge.h"
// EmissaryBridge.h - the engine's own entry point (EmissaryBridge/libEmissaryRecomp.a), see its README.
#import "EmissaryBridge.h"
