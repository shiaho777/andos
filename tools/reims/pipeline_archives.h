#pragma once

struct HKPipelineArchive {
    __unsafe_unretained NSString *framework;
    __unsafe_unretained NSString *package;
    NSUInteger descriptorSize;
    __unsafe_unretained NSString *descriptorHash;
    NSUInteger functionSize;
    __unsafe_unretained NSString *functionHash;
};

static const HKPipelineArchive hkPipelineArchives[] = {
    {@"PencilKit", @"PencilKit_iOS.pipelinelib",
     21472, @"e16bbeaacd6826083090b8dc4c03ab58e499730ed19435ac9ce0e952b727bd0d",
     279352, @"5a35c629ddd8f26fb00d0855d1b314de18e697fd67b5c414eb339cf1ab114101"},
    {@"QuartzCore", @"default.pipelinelib",
     1593060, @"a6a43ffb97c3461389c71437d5dd16e42fa2ac3f3ed826340c3802407bda27bb",
     3584636, @"1cb383a63bce78f486ceb41c4b91d93c58e570a27efd0a14863caa5e69fcbe91"},
    {@"ActivityRingsUI", @"ARUIPrecompiledPipeline.pipelinelib",
     1704, @"8881a99ae48f0a54dfd697f7076f39da2595007b8104053750709529ebc364e5",
     0, nil},
    {@"LocalAuthenticationPrivateUI", @"LAUICubicBSplineRenderer.pipelinelib",
     1912, @"d5ee376ea4950bff1509fac13d7c19376d278c956251f886689cb33ffeef60e0",
     0, nil},
    {@"NanoTimeKit", @"NTKPipelineStateCompanion.pipelinelib",
     2956, @"52b48d8607035a6f2445e6aa07ae1bd3b580123ea3275dee5d05357fc2dbcdb2",
     54072, @"6ce109ec19064d0cedcc859c537b42eecb1abd50277054b736bb4526843b369b"},
    {@"PassKitUIFoundation", @"AppleBalance-CardView.pipelinelib",
     368, @"716c99f1283e5f256251dcecbaebb752d001ebc9ea36de5459b56e045158c7be",
     0, nil},
    {@"PassKitUIFoundation", @"Cash-CardView.pipelinelib",
     360, @"2a3968e96d802060e3b003d03777adda959e8b15c7507730c665577fb25135f8",
     0, nil},
    {@"PassKitUIFoundation", @"CategoryVisualizationCardView.pipelinelib",
     688, @"e99544ad5ebcdd9584a5dada5ec46d82664301adf7c034741ceeb1a53621eb89",
     5988, @"3ef47d53d6f7933b32eb2d50b9fecac087d9717ddb1ecda262bd4e6e40e27897"},
    {@"PassKitUIFoundation", @"HomeKey-CardView.pipelinelib",
     364, @"6f032ffc0bba7f6ab8a8ddb4313c1c72e1521a32ff75f2a9a1bd33842d959f41",
     0, nil},
    {@"PassKitUIFoundation", @"PayLater-CardView.pipelinelib",
     788, @"8a852e21061f186fc3bbf4c1ff68b339d846ea7e2259a259b8228d4024fa798b",
     0, nil},
    {@"RenderBox", @"default.pipelinelib",
     5348, @"5de1f34e0ab919b376c1d82e9fb67b3f72d7d0b2a9ee548b067705356a918dd0",
     158384, @"6d84b728fbe095778b66e4f46ee77c3c0943dc54fcd1142e32521d7b98d3438f"},
    {@"SiriUICore", @"SUICPipelineState.pipelinelib",
     2456, @"ea988cb71adc6210e83a37fb5fbde85392c4d08cf9afc9b3f56de3cfa4d70e0c",
     15064, @"cb20e9b5ce2b065df647433288645dd9dbf8f09ae990dacf503a486af3ceb634"},
    {@"TextInputUI", @"TextInputUI_iOS.pipelinelib",
     332, @"469035e1ddeca1510d3c8e65a1b5d2d903ad494f906c49e689891146ea9fce05",
     0, nil},
    {@"VectorKit", @"iphoneos.pipelinelib",
     502020, @"69fb5a4e86e111a64fb01c57534619db54968c140599a0cb42d5e02a3ec608b7",
     0, nil},
};
