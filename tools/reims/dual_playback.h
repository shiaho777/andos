static BOOL playDualFrames(io_connect_t fb, int32_t w, int32_t h, AvcStream *streams,
                           id<MTLCommandQueue> queue, id<MTLComputePipelineState> pipeline, id<MTLBuffer> output)
{
    const struct HkPanelRect full = {0, 0, w, h};
    const struct HkPanelRect center = {w / 4, h / 4, w - 2 * (w / 4), h - 2 * (h / 4)};
    const struct HkPanelRect clipped = {-w / 4, h - h / 4, w / 2, h / 2};
    const struct HkPanelRect corner = {w - w / 2, 0, w / 2, h / 3};
    const struct {
        int frame[2];
        struct HkPanelRect inset;
    } steps[] = {
        {{0, 0}, center}, {{0, 1}, center}, {{1, 1}, center}, {{1, 1}, clipped},
        {{2, 1}, clipped}, {{2, 2}, full}, {{3, 2}, full}, {{3, 2}, corner},
        {{3, -1}, {}}, {{4, -1}, {}}, {{5, -1}, {}}
    };
    for (unsigned step = 0; step < sizeof(steps) / sizeof(steps[0]); ++step) {
        struct HkPanelSwap swap = {};
        for (unsigned i = 0; i < 2; ++i) {
            AvcStream *stream = streams + i;
            int index = steps[step].frame[i];
            BOOL changed = !step || index != steps[step - 1].frame[i];
            if (index < 0) {
                if (changed) {
                    if (!nextAvcFrame(stream, stream->count, queue, pipeline, output)) return NO;
                    [stream->decoder close];
                    swap.cleared |= 1 << i;
                }
                continue;
            }
            if (changed) {
                if (!nextAvcFrame(stream, index, queue, pipeline, output)) return NO;
            } else if (!i || !memcmp(&steps[step].inset, &steps[step - 1].inset, sizeof(center))) {
                continue;
            }
            swap.surface[i] = IOSurfaceGetID(stream->texture.iosurface);
            swap.enabled[i] = 1;
            swap.source[i] = (struct HkPanelRect){0, 0, AvcWidth, AvcHeight};
            swap.destination[i] = i ? steps[step].inset : full;
            swap.set |= 1 << i;
        }
        if (!submitPanel(fb, &swap)) return NO;
        printf("reims: dual step=%u swap=%u set=%u cleared=%u\n", step, swap.id, swap.set, swap.cleared);
        usleep(500000);
    }
    return nextAvcFrame(streams, streams->count, queue, pipeline, output);
}

static BOOL checkDualPlayback(id<MTLCommandQueue> queue, id<MTLLibrary> library)
{
    id<MTLFunction> function = [library newFunctionWithName:@"hakios_avc"];
    id<MTLComputePipelineState> pipeline = [queue.device newComputePipelineStateWithFunction:function error:NULL];
    id<MTLBuffer> output = [queue.device newBufferWithLength:AvcWidth * AvcHeight * 4 * sizeof(float)
                                                    options:MTLResourceStorageModeShared];
    if (!pipeline || !output.contents) return NO;
    int32_t w, h;
    io_connect_t fb = openPanel(&w, &h);
    if (!fb) return NO;
    Class<HKAVCDecoding> type = NSClassFromString(@"HKAVCDecoder");
    AvcStream streams[] = {
        {nil, nil, nil, 0, AvcFrames, 10000, 40000, 0},
        {nil, nil, nil, 0, 3, 20000, 50000, 2}
    };
    BOOL ok = YES;
    for (unsigned i = 0; i < 2 && ok; ++i) {
        IOSurfaceRef surface = newAvcSurface();
        if (!surface) {
            ok = NO;
            break;
        }
        if (i) IOSurfaceSetValue(surface, CFSTR("IOSurfaceYCbCrMatrix"), CFSTR("ITU_R_709_2"));
        streams[i].decoder = [type decoderWithWidth:AvcWidth height:AvcHeight];
        streams[i].texture = avcTexture(queue, surface);
        ok = streams[i].decoder && streams[i].texture && avcPlanes(surface, 0, YES);
        CFRelease(surface);
    }
    if (ok) ok = playDualFrames(fb, w, h, streams, queue, pipeline, output);
    for (unsigned i = 0; i < 2; ++i) [streams[i].decoder close];
    IOServiceClose(fb);
    return ok;
}
